package com.tazai.app.core

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tazai.app.MainActivity
import com.tazai.app.R
import com.tazai.app.data.Api
import com.tazai.app.data.Tts
import com.tazai.app.data.shouldAutoVoice
import kotlinx.coroutines.runBlocking

/**
 * 后台主动联系（0.4.0 定时唤醒，取代 0.1.18 常驻前台服务）：
 * - 日常不再常驻「在后台守着」通知；改用 AlarmManager 约每 30 分钟
 *   唤醒一次，拉起本地服务检查 TA 是否要主动联系，有消息才发通知。
 * - 不申请精确闹钟权限（setAndAllowWhileIdle 为非精确唤醒，系统可
 *   适当合并推迟）；荣耀等机型杀后台严时仍可能延迟甚至漏掉，
 *   界面文案如实说明，不保证必达。电池白名单/自启动引导保留。
 * - 开关可关：关后取消唤醒，主动消息等打开应用时再检查。
 * - 通知权限正规申请（先说明再弹系统框），被拒明说并给直达入口。
 */
object KeepAlive {
    private const val PREFS = "keep_alive"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_NOTIF_ASKED = "notification_asked"
    const val CHANNEL_ID = "proactive_messages"
    const val WAKE_INTERVAL_MS = 30 * 60 * 1000L
    private const val WAKE_REQUEST_CODE = 4001

    /** 定时唤醒默认开（主动联系需要），用户可在「我」页关。 */
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) schedule(context) else cancel(context)
    }

    /** 安排下一次唤醒（链式：每次醒来检查完再排下一次）。 */
    fun schedule(context: Context) {
        if (!isEnabled(context)) return
        stopLegacyService(context)
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return
        val triggerAt = SystemClock.elapsedRealtime() + WAKE_INTERVAL_MS
        runCatching {
            alarm.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, wakeIntent(context),
            )
        }.onFailure {
            runCatching {
                alarm.setInexactRepeating(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt,
                    WAKE_INTERVAL_MS, wakeIntent(context),
                )
            }
        }
    }

    fun cancel(context: Context) {
        val alarm = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        runCatching { alarm?.cancel(wakeIntent(context)) }
        stopLegacyService(context)
    }

    private fun wakeIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, WAKE_REQUEST_CODE,
            Intent(context, KeepAliveWakeReceiver::class.java)
                .setAction("com.tazai.app.WAKE_PROACTIVE"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /** 升级善后：停掉旧版常驻前台服务（类已删，按组件名停）。 */
    private fun stopLegacyService(context: Context) {
        runCatching {
            context.stopService(
                Intent().setComponent(
                    ComponentName(context, "com.tazai.app.core.KeepAliveService"),
                ),
            )
        }
    }

    /** Android 13+ 才需要运行时通知权限；以下版本装上即有。 */
    fun notificationPermissionNeeded(sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        sdkInt >= 33

    fun hasNotificationPermission(context: Context): Boolean =
        !notificationPermissionNeeded() ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED

    fun notificationAsked(context: Context): Boolean =
        prefs(context).getBoolean(KEY_NOTIF_ASKED, false)

    fun markNotificationAsked(context: Context) {
        prefs(context).edit().putBoolean(KEY_NOTIF_ASKED, true).apply()
    }

    /** 直达本应用的系统通知设置页。 */
    fun openNotificationSettings(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:${context.packageName}"))
        }
        startSafely(context, intent)
    }

    /** 直达本应用的系统设置详情页（权限总入口）。 */
    fun openAppSettings(context: Context) {
        startSafely(
            context,
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:${context.packageName}")),
        )
    }

    /** 是否已进电池优化白名单（忽略电池优化）。 */
    fun isBatteryWhitelisted(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * 电池白名单直达申请：系统弹窗一键允许；个别机型不认这个
     * Intent 时退到电池优化列表页，再不行退应用详情页。
     */
    fun requestBatteryWhitelist(context: Context) {
        if (isBatteryWhitelisted(context)) return
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:${context.packageName}"))
        if (!startSafely(context, direct)) {
            if (!startSafely(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) {
                openAppSettings(context)
            }
        }
    }

    /**
     * 品牌后台/自启动管理入口：按厂商试已知组件，全部失败退
     * 应用详情页；界面上同时给出该品牌的文字路径（brandGuide）。
     */
    fun openBrandBackgroundSettings(context: Context) {
        val candidates = brandComponentCandidates(Build.MANUFACTURER.orEmpty())
        for ((pkg, cls) in candidates) {
            val intent = Intent().setComponent(ComponentName(pkg, cls))
            if (startSafely(context, intent)) return
        }
        openAppSettings(context)
    }

    private fun startSafely(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, "TA 主动联系", NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "TA 主动找你时才提醒；平时没有常驻通知"
            },
        )
    }

    /** TA 主动联系才发的通知（不是常驻通知）。 */
    internal fun notifyProactive(
        context: Context,
        characterId: Long,
        characterName: String,
        preview: String,
    ) {
        if (!hasNotificationPermission(context)) return
        ensureChannel(context)
        val open = PendingIntent.getActivity(
            context, (characterId % 100000).toInt(),
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_keepalive)
            .setContentTitle(characterName)
            .setContentText(preview.take(80))
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview.take(200)))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .build()
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(2000 + (characterId % 1000).toInt(), notification) }
    }
}

/** 品牌后台管理组件候选（纯函数，可单测）；未知品牌返回空表走应用详情。 */
fun brandComponentCandidates(manufacturer: String): List<Pair<String, String>> =
    when (manufacturer.trim().lowercase()) {
        // 荣耀/华为：手机管家「应用启动管理」
        "honor", "huawei" -> listOf(
            "com.hihonor.systemmanager" to
                "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager" to
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.hihonor.systemmanager" to
                "com.hihonor.systemmanager.appcontrol.activity.StartupAppControlActivity",
            "com.huawei.systemmanager" to
                "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
        )
        "xiaomi", "redmi", "poco" -> listOf(
            "com.miui.securitycenter" to
                "com.miui.permcenter.autostart.AutoStartManagementActivity",
        )
        "oppo", "realme", "oneplus" -> listOf(
            "com.coloros.safecenter" to
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.oppo.safe" to
                "com.oppo.safe.permission.startup.StartupAppListActivity",
        )
        "vivo", "iqoo" -> listOf(
            "com.vivo.permissionmanager" to
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.iqoo.secure" to
                "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
        )
        "samsung" -> listOf(
            "com.samsung.android.lool" to
                "com.samsung.android.sm.battery.ui.BatteryActivity",
        )
        else -> emptyList()
    }

/** 品牌文字路径（纯函数，可单测）：直达入口打不开时照着点也能找到。 */
fun brandGuide(manufacturer: String): String = when (manufacturer.trim().lowercase()) {
    "honor", "huawei" ->
        "荣耀/华为：设置 → 应用 → 应用启动管理 → 朝守暮候，关掉「自动管理」，打开「允许自启动/关联启动/后台活动」"
    "xiaomi", "redmi", "poco" ->
        "小米/红米：设置 → 应用设置 → 授权管理 → 自启动管理 → 朝守暮候，打开自启动；再到省电策略选「无限制」"
    "oppo", "realme", "oneplus" ->
        "OPPO/一加/realme：设置 → 应用 → 自启动管理打开朝守暮候；电池里把耗电管理设为「允许后台运行」"
    "vivo", "iqoo" ->
        "vivo/iQOO：设置 → 应用与权限 → 权限管理 → 自启动打开朝守暮候；电池里允许后台高耗电"
    "samsung" ->
        "三星：设置 → 应用程序 → 朝守暮候 → 电池，选「不受限制」"
    else ->
        "在系统设置的应用管理里找到朝守暮候，打开自启动/后台运行，并把电池策略设为不限制"
}

/**
 * 定时唤醒接收器：拉起本地服务，逐个角色问后端要不要主动联系；
 * 发了就发通知（偶尔/多语音档顺手把语音合成缓存好，进聊天点开就能听）。
 * 检查完排下一次唤醒。失败静默（下次再试），不打扰用户。
 */
class KeepAliveWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (!KeepAlive.isEnabled(context)) return
        val pending = goAsync()
        Thread {
            try {
                checkProactive(context.applicationContext)
            } catch (_: Exception) {
                // 后台检查失败静默，下次唤醒再试。
            } finally {
                KeepAlive.schedule(context.applicationContext)
                pending.finish()
            }
        }.start()
    }

    private fun checkProactive(context: Context) {
        if (LocalServer.ensureStarted(context) != 0) return
        runBlocking {
            val settings = runCatching { Api.settings() }.getOrNull()
            val characters = runCatching { Api.characters() }.getOrDefault(emptyList())
            for (c in characters) {
                val result = runCatching { Api.proactive(c.id, force = false) }
                    .getOrNull() ?: continue
                if (!result.sent) continue
                val msg = result.message
                KeepAlive.notifyProactive(
                    context, c.id, c.name,
                    msg?.content?.ifBlank { "TA 主动找你了" } ?: "TA 主动找你了",
                )
                // 偶尔/多语音：主动消息自动带语音（先合成缓存，点开即播）。
                if (settings != null && settings.ttsApiKeySet && msg != null &&
                    shouldAutoVoice(settings.ttsFrequency, proactive = true, messageId = msg.id)
                ) {
                    runCatching {
                        Tts.ensureAudio(context, settings, c.id, c.voiceId, msg.content)
                        Tts.markVoiced(context, msg.id)
                    }
                }
            }
        }
    }
}

/** 开机恢复：定时唤醒开着时重新排上（闹钟重启后会丢）。 */
class KeepAliveBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (KeepAlive.isEnabled(context)) KeepAlive.schedule(context)
    }
}
