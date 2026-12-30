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
    private const val KEY_BACKGROUNDED_AT = "backgrounded_at_ms"
    private const val KEY_SESSION_UNLOCKED = "session_unlocked"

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
            .putBoolean(KEY_SESSION_UNLOCKED, true)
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
            .putBoolean(KEY_SESSION_UNLOCKED, false)
            .remove(KEY_BACKGROUNDED_AT)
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

    /**
     * 自动锁定宽限（0.1.17）：切后台时刻与「本轮已解锁」都落盘，
     * 进程在后台被系统杀掉、冷启动回来也按真实后台时长判断，
     * 不再一律锁屏。commit 同步写，切后台后立刻被杀也不丢。
     */
    fun markBackgrounded(context: Context, nowMs: Long = System.currentTimeMillis()) {
        prefs(context).edit().putLong(KEY_BACKGROUNDED_AT, nowMs).commit()
    }

    fun markUnlocked(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_SESSION_UNLOCKED, true)
            .remove(KEY_BACKGROUNDED_AT)
            .commit()
    }

    fun markLocked(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_SESSION_UNLOCKED, false)
            .remove(KEY_BACKGROUNDED_AT)
            .commit()
    }

    /** 冷启动/回前台是否要锁：见 shouldLockOnReturn 口径。 */
    fun shouldLockNow(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val p = prefs(context)
        return shouldLockOnReturn(
            hasPin = hasPin(context),
            sessionUnlocked = p.getBoolean(KEY_SESSION_UNLOCKED, false),
            backgroundedAtMs = p.getLong(KEY_BACKGROUNDED_AT, 0L),
            nowMs = nowMs,
            graceMinutes = autoLockMinutes(context),
        )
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

/**
 * 回前台/冷启动是否锁定（纯函数，可单测）：
 * - 没设 PIN 不锁；宽限 0 分钟（立即）必锁；
 * - 本轮没解锁过（冷启动首开/上次已锁）必锁；
 * - 没记录切后台时刻（强行停止、清数据后等）必锁，安全优先；
 * - 后台时长未满宽限不锁，满了才锁；时钟倒退按必锁处理。
 */
fun shouldLockOnReturn(
    hasPin: Boolean,
    sessionUnlocked: Boolean,
    backgroundedAtMs: Long,
    nowMs: Long,
    graceMinutes: Int,
): Boolean {
    if (!hasPin) return false
    if (graceMinutes <= 0) return true
    if (!sessionUnlocked) return true
    if (backgroundedAtMs <= 0L) return true
    val elapsed = nowMs - backgroundedAtMs
    if (elapsed < 0L) return true
    return elapsed >= graceMinutes * 60_000L
}
