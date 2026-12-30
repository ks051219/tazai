package com.tazai.app.data

import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份可选口令加密（D批）：纯逻辑，不依赖 Android API，可单测。
 *
 * 加密后的文件仍是 JSON 信封，明文备份原样装进密文里，导入解密后
 * 走原有导入路径；旧明文备份（无 encrypted 字段或为 false）照常导入。
 * 信封字段：app / backup_version / encrypted / encryption_version /
 * algorithm / kdf / iterations / salt / iv / ciphertext，另原样带出
 * export_scope / exported_at（只有范围和时间，不含任何角色内容）。
 *
 * 算法：AES-256-GCM（128 位认证标签）+ PBKDF2WithHmacSHA256
 * （210000 次迭代、16 字节随机盐、12 字节随机 IV）。信封头字段
 * 作为 GCM 附加认证数据（AAD）绑定，改任何头字段都会解密失败。
 * 模型密钥本来就不进备份（后端保证），这里加密的是聊天/记忆等内容。
 */
object BackupCrypto {

    const val ENCRYPTION_VERSION = 1
    const val ALGORITHM = "AES-256-GCM"
    const val KDF = "PBKDF2WithHmacSHA256"
    const val ITERATIONS = 210_000

    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128

    // 导入时接受的迭代次数范围：太低不安全、太高会被恶意文件拖死。
    private const val MIN_ACCEPTED_ITERATIONS = 100_000
    private const val MAX_ACCEPTED_ITERATIONS = 2_000_000

    /** 口令不对或文件被改动/损坏。GCM 无法区分两者，文案如实说明。 */
    class WrongPasswordException :
        IllegalArgumentException("口令不对，或文件已损坏。没有导入任何数据，请确认口令后再试。")

    /** 这份文件是加密备份信封（旧明文备份返回 false）。 */
    fun isEncryptedBackup(file: JSONObject): Boolean =
        file.optBoolean("encrypted", false)

    /**
     * 把明文备份加密成信封。口令为空直接报错（不加密请走明文导出）。
     * 调用方负责用完清掉口令数组。
     */
    fun encryptBackup(plain: JSONObject, password: CharArray): JSONObject {
        require(password.isNotEmpty()) { "口令不能为空。" }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val envelope = JSONObject()
            .put("app", "tazai")
            .put("backup_version", plain.optInt("backup_version", 1))
            .put("encrypted", true)
            .put("encryption_version", ENCRYPTION_VERSION)
            .put("algorithm", ALGORITHM)
            .put("kdf", KDF)
            .put("iterations", ITERATIONS)
            .put("salt", encode(salt))
            .put("iv", encode(iv))
        // 范围/时间不含内容，原样带出方便辨认是哪种导出。
        plain.optString("export_scope").takeIf { it.isNotBlank() }
            ?.let { envelope.put("export_scope", it) }
        plain.optString("exported_at").takeIf { it.isNotBlank() }
            ?.let { envelope.put("exported_at", it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            deriveKey(password, salt, ITERATIONS),
            GCMParameterSpec(GCM_TAG_BITS, iv),
        )
        cipher.updateAAD(aad(envelope))
        val ciphertext = cipher.doFinal(plain.toString().toByteArray(Charsets.UTF_8))
        return envelope.put("ciphertext", encode(ciphertext))
    }

    /**
     * 解密信封，返回原来的明文备份对象。
     * 错口令/篡改抛 [WrongPasswordException]；信封字段不支持或缺失
     * 抛中文 IllegalArgumentException。失败时不产生任何部分结果，
     * 调用方在拿到返回值之前绝不能开始导入。
     */
    fun decryptBackup(envelope: JSONObject, password: CharArray): JSONObject {
        if (!isEncryptedBackup(envelope)) {
            throw IllegalArgumentException("这不是加密备份文件。")
        }
        if (password.isEmpty()) throw WrongPasswordException()
        if (envelope.optString("app") != "tazai") {
            throw IllegalArgumentException("这不是《朝守暮候》的备份文件，没法导入。")
        }
        if (envelope.optInt("backup_version", -1) != 1) {
            throw IllegalArgumentException("备份版本不支持，请用当前版本重新导出。")
        }
        if (envelope.optInt("encryption_version", -1) != ENCRYPTION_VERSION ||
            envelope.optString("algorithm") != ALGORITHM ||
            envelope.optString("kdf") != KDF
        ) {
            throw IllegalArgumentException("这份加密备份的加密方式不支持，请用当前版本重新导出。")
        }
        val iterations = envelope.optInt("iterations", -1)
        if (iterations !in MIN_ACCEPTED_ITERATIONS..MAX_ACCEPTED_ITERATIONS) {
            throw IllegalArgumentException("这份加密备份文件已损坏，没法导入。")
        }
        val salt = decodeField(envelope, "salt")
        val iv = decodeField(envelope, "iv")
        val ciphertext = decodeField(envelope, "ciphertext")
        if (salt.size !in 8..64 || iv.size !in 8..32 || ciphertext.isEmpty()) {
            throw IllegalArgumentException("这份加密备份文件已损坏，没法导入。")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            deriveKey(password, salt, iterations),
            GCMParameterSpec(GCM_TAG_BITS, iv),
        )
        cipher.updateAAD(aad(envelope))
        val plainBytes = try {
            cipher.doFinal(ciphertext)
        } catch (_: AEADBadTagException) {
            throw WrongPasswordException()
        }
        return runCatching { JSONObject(String(plainBytes, Charsets.UTF_8)) }
            .getOrElse {
                throw IllegalArgumentException("解密后的备份读不出来，文件可能已损坏。")
            }
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        // PBEKeySpec 会复制口令；用完清掉它的副本，调用方的数组由调用方清。
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        try {
            val keyBytes = SecretKeyFactory.getInstance(KDF).generateSecret(spec).encoded
            return SecretKeySpec(keyBytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    /** 头字段拼成 AAD：任何头字段被改，GCM 校验都会失败。 */
    private fun aad(envelope: JSONObject): ByteArray = listOf(
        envelope.optString("app"),
        envelope.optInt("backup_version", -1).toString(),
        envelope.optInt("encryption_version", -1).toString(),
        envelope.optString("algorithm"),
        envelope.optString("kdf"),
        envelope.optInt("iterations", -1).toString(),
        envelope.optString("salt"),
        envelope.optString("iv"),
        envelope.optString("export_scope"),
        envelope.optString("exported_at"),
    ).joinToString("|").toByteArray(Charsets.UTF_8)

    private fun encode(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    private fun decodeField(envelope: JSONObject, field: String): ByteArray {
        val text = envelope.optString(field)
        if (text.isBlank()) {
            throw IllegalArgumentException("这份加密备份文件已损坏，没法导入。")
        }
        return runCatching { Base64.getDecoder().decode(text) }.getOrElse {
            throw IllegalArgumentException("这份加密备份文件已损坏，没法导入。")
        }
    }
}
