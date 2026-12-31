package com.tazai.app.core

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.tazai.app.MainActivity
import com.tazai.app.R

/**
 * 后台保活与权限（0.1.18）：
 * - 前台服务常驻一条低打扰通知，说明用途（TA 主动联系/本地服务），
 *   进程不被系统轻易回收；用户可在「我」页关掉。
 * - 通知权限正规申请（先说明再弹系统框），被拒明说原因并给
 *   直达系统设置的入口，绝不静默跳过。
 * - 电池白名单：先走系统「忽略电池优化」直达申请，失败再按品牌
 *   （荣耀/华为/小米/OPPO/vivo 等）给自启动/后台管理入口与路径说明。
 * 应用锁宽限（AppLock.markBackgrounded/shouldLockNow）不受本件影响：
 * 服务只保进程，Activity 切后台的计时照旧。
 */
object KeepAlive {
    private const val PREFS = "keep_alive"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_NOTIF_ASKED = "notification_asked"
    const val CHANNEL_ID = "keep_alive"
    const val NOTIFICATION_ID = 1001
    const val BOOT_NOTIFICATION_ID = 1002

    /** 保活默认开（主动联系需要进程在），用户可在「我」页关。 */
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) start(context) else stop(context)
    }

    fun start(context: Context) {
        val intent = Intent(context, KeepAliveService::class.java)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    fun stop(context: Context) {
        runCatching { context.stopService(Intent(context, KeepAliveService::class.java)) }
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
                CHANNEL_ID, "后台守护", NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "让 TA 能在后台主动联系你；不响铃、不震动"
                setShowBadge(false)
            },
        )
    }

    internal fun buildNotification(context: Context): Notification {
        ensureChannel(context)
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_keepalive)
            .setContentTitle("朝守暮候在后台守着")
            .setContentText("TA 主动联系你时才提醒；点开回到应用，可在「我」页关闭守护")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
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
 * 前台保活服务：只挂一条低打扰通知保住进程（本地服务与主动
 * 联系都在本进程里）。不持唤醒锁、不轮询，克制耗电。
 */
class KeepAliveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!KeepAlive.isEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = KeepAlive.buildNotification(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                KeepAlive.NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(KeepAlive.NOTIFICATION_ID, notification)
        }
        return START_STICKY
    }

    // 从最近任务划掉不停止守护（这正是保活的意义）；关掉走「我」页开关。
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
    }
}

/**
 * 开机恢复：保活开着时尝试拉起前台服务；系统不允许后台拉起时
 * 发一条通知请用户点开应用恢复守护，不静默失效。
 */
class KeepAliveBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!KeepAlive.isEnabled(context)) return
        runCatching {
            val service = Intent(context, KeepAliveService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(service)
            } else {
                context.startService(service)
            }
        }.onFailure {
            if (!KeepAlive.hasNotificationPermission(context)) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.notify(
                KeepAlive.BOOT_NOTIFICATION_ID,
                KeepAlive.buildNotification(context),
            )
        }
    }
}
