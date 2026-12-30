package com.tazai.app.core

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 应用锁：PIN 只存盐 + SHA-256 摘要，绝不存明文。
 * 存 SharedPreferences（本机私有），与后端数据无关，备份不带走它。
 */
object AppLock {
    private const val PREFS = "app_lock"
    private const val KEY_SALT = "pin_salt"
    private const val KEY_HASH = "pin_hash"
    private const val KEY_BIOMETRIC = "biometric_enabled"
    private const val KEY_AUTO_LOCK_MINUTES = "auto_lock_minutes"

    /** PIN 规则：4–6 位纯数字。 */
    fun isValidPin(pin: String): Boolean =
        pin.length in 4..6 && pin.all { it.isDigit() }

    fun hasPin(context: Context): Boolean =
        prefs(context).getString(KEY_HASH, null) != null

    fun setPin(context: Context, pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }.toHex()
        prefs(context).edit()
            .putString(KEY_SALT, salt)
            .putString(KEY_HASH, hashPin(salt, pin))
            .apply()
    }

    fun verifyPin(context: Context, pin: String): Boolean {
        val p = prefs(context)
        val salt = p.getString(KEY_SALT, null) ?: return false
        val expected = p.getString(KEY_HASH, null) ?: return false
        return MessageDigest.isEqual(
            hashPin(salt, pin).toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8),
        )
    }

    /** 关闭应用锁：PIN 与指纹开关一起清掉。 */
    fun clearPin(context: Context) {
        prefs(context).edit()
            .remove(KEY_SALT)
            .remove(KEY_HASH)
            .putBoolean(KEY_BIOMETRIC, false)
            .apply()
    }

    fun isBiometricEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BIOMETRIC, false)

    /** 自动锁定（0.1.14）：离开应用多久后回来要重新解锁，0=立即，默认 5 分钟。 */
    fun autoLockMinutes(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_LOCK_MINUTES, 5).coerceIn(0, 60)

    fun setAutoLockMinutes(context: Context, minutes: Int) {
        prefs(context).edit()
            .putInt(KEY_AUTO_LOCK_MINUTES, minutes.coerceIn(0, 60)).apply()
    }

    fun setBiometricEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BIOMETRIC, enabled).apply()
    }

    internal fun hashPin(salt: String, pin: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$salt:$pin".toByteArray(Charsets.UTF_8))
            .toHex()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }
}
