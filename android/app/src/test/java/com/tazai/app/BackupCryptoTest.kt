package com.tazai.app

import com.tazai.app.data.BackupCrypto
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** D批备份口令加密：往返、错口令、篡改、明文识别。 */
class BackupCryptoTest {

    private fun plainBackup(): JSONObject = JSONObject()
        .put("app", "tazai")
        .put("backup_version", 1)
        .put("export_scope", "character")
        .put("exported_at", "2026-12-29T00:00:00Z")
        .put(
            "characters",
            JSONArray().put(
                JSONObject()
                    .put("id", 7)
                    .put("name", "江裕")
                    .put("summary", "中文内容也要原样回来 🌸"),
            ),
        )

    @Test
    fun roundTripRestoresPlainBackup() {
        val plain = plainBackup()
        val envelope = BackupCrypto.encryptBackup(plain, "口令abc123".toCharArray())
        // 信封字段齐全，密文里看不到明文内容。
        assertEquals("tazai", envelope.getString("app"))
        assertEquals(1, envelope.getInt("backup_version"))
        assertTrue(envelope.getBoolean("encrypted"))
        assertEquals(1, envelope.getInt("encryption_version"))
        assertEquals("AES-256-GCM", envelope.getString("algorithm"))
        assertEquals("PBKDF2WithHmacSHA256", envelope.getString("kdf"))
        assertTrue(envelope.getInt("iterations") >= 210_000)
        assertTrue(envelope.getString("salt").isNotBlank())
        assertTrue(envelope.getString("iv").isNotBlank())
        assertTrue(envelope.getString("ciphertext").isNotBlank())
        assertFalse(envelope.toString().contains("江裕"))
        assertTrue(BackupCrypto.isEncryptedBackup(envelope))

        val restored = BackupCrypto.decryptBackup(envelope, "口令abc123".toCharArray())
        assertEquals(plain.toString(), restored.toString())
    }

    @Test
    fun samePasswordEncryptsDifferentlyEachTime() {
        val a = BackupCrypto.encryptBackup(plainBackup(), "same-pass".toCharArray())
        val b = BackupCrypto.encryptBackup(plainBackup(), "same-pass".toCharArray())
        // 随机盐/IV：两次信封不重样。
        assertNotEquals(a.getString("salt"), b.getString("salt"))
        assertNotEquals(a.getString("iv"), b.getString("iv"))
        assertNotEquals(a.getString("ciphertext"), b.getString("ciphertext"))
    }

    @Test
    fun wrongPasswordFailsClearly() {
        val envelope = BackupCrypto.encryptBackup(plainBackup(), "right-pass".toCharArray())
        try {
            BackupCrypto.decryptBackup(envelope, "wrong-pass".toCharArray())
            fail("错口令应该解密失败")
        } catch (e: BackupCrypto.WrongPasswordException) {
            assertTrue(e.message!!.contains("口令不对"))
            assertTrue(e.message!!.contains("没有导入任何数据"))
        }
    }

    @Test
    fun tamperedEnvelopeFails() {
        val envelope = BackupCrypto.encryptBackup(plainBackup(), "right-pass".toCharArray())
        // 改密文一个字符。
        val cipher = envelope.getString("ciphertext")
        val flipped = (if (cipher.first() == 'A') 'B' else 'A') + cipher.drop(1)
        assertDecryptFails(JSONObject(envelope.toString()).put("ciphertext", flipped))
        // 改迭代次数（AAD 绑定头字段）。
        assertDecryptFails(
            JSONObject(envelope.toString())
                .put("iterations", envelope.getInt("iterations") + 1),
        )
        // 换盐。
        val other = BackupCrypto.encryptBackup(plainBackup(), "right-pass".toCharArray())
        assertDecryptFails(
            JSONObject(envelope.toString()).put("salt", other.getString("salt")),
        )
        // 不支持的加密方式明确报错，不当错口令糊弄。
        try {
            BackupCrypto.decryptBackup(
                JSONObject(envelope.toString()).put("algorithm", "AES-128-CBC"),
                "right-pass".toCharArray(),
            )
            fail("不支持的算法应该报错")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("不支持"))
        }
    }

    private fun assertDecryptFails(envelope: JSONObject) {
        try {
            BackupCrypto.decryptBackup(envelope, "right-pass".toCharArray())
            fail("被篡改的信封应该解密失败")
        } catch (_: BackupCrypto.WrongPasswordException) {
            // 预期：明确报错且不产生结果。
        }
    }

    @Test
    fun plaintextBackupIsNotEncrypted() {
        // 旧明文备份（无 encrypted 字段 / 为 false）照常识别为明文。
        assertFalse(BackupCrypto.isEncryptedBackup(plainBackup()))
        assertFalse(
            BackupCrypto.isEncryptedBackup(
                JSONObject(plainBackup().toString()).put("encrypted", false),
            ),
        )
        // 明文不能走解密路径。
        try {
            BackupCrypto.decryptBackup(plainBackup(), "any-pass".toCharArray())
            fail("明文备份不该进解密")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("不是加密备份"))
        }
    }

    @Test
    fun emptyPasswordRejected() {
        try {
            BackupCrypto.encryptBackup(plainBackup(), CharArray(0))
            fail("空口令不该加密")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("口令不能为空"))
        }
    }
}
