package com.tazai.app.ui

import android.Manifest
import android.app.Activity
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.tazai.app.core.KeepAlive
import com.tazai.app.core.brandGuide

/**
 * 通知权限正规申请 + 定时唤醒排程（0.4.0），挂在 App 根部：
 * 进主界面后先说明用途再弹系统权限框，绝不静默跳过；
 * 被拒当场明说影响并给直达系统设置的入口，之后不再自动弹
 * （「我」页守护卡里可随时再开）。开关开着时排上定时唤醒，
 * 日常没有常驻通知，TA 主动联系时才提醒。
 */
@Composable
fun KeepAliveHost(enabled: Boolean, showMessage: (String) -> Unit) {
    val context = LocalContext.current
    var explain by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        KeepAlive.markNotificationAsked(context)
        if (granted) {
            showMessage(t("通知开好了，TA 主动找你时能提醒到你。"))
        } else {
            denied = true
        }
    }
    LaunchedEffect(enabled) {
        if (!enabled) return@LaunchedEffect
        if (KeepAlive.isEnabled(context)) KeepAlive.schedule(context)
        if (KeepAlive.notificationPermissionNeeded() &&
            !KeepAlive.hasNotificationPermission(context) &&
            !KeepAlive.notificationAsked(context)
        ) {
            explain = true
        }
    }
    if (explain) {
        ThemedDialog(
            title = t("让 TA 能提醒到你"),
            onDismiss = {
                KeepAlive.markNotificationAsked(context)
                explain = false
            },
            content = {
                Text(
                    t("TA 主动联系你时，要靠通知提醒。") +
                        t("不开的话，消息只能等你打开应用才看得到。") +
                        t("平时没有常驻通知，只有 TA 找你时才提醒，也可以在「我」页关掉。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
            },
            buttons = {
                DialogButtons(
                    confirmLabel = t("去开启"),
                    dismissLabel = t("以后再说"),
                    onDismiss = {
                        KeepAlive.markNotificationAsked(context)
                        explain = false
                    },
                    onConfirm = {
                        explain = false
                        launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    },
                )
            },
        )
    }
    if (denied) {
        ThemedDialog(
            title = t("通知没开"),
            onDismiss = { denied = false },
            content = {
                Text(
                    t("刚才没有允许通知：TA 主动找你时不会提醒，") +
                        t("只能打开应用才看得到。想开的话去系统设置里打开，") +
                        t("或者之后在「我」页「安全」里的「后台守护」再开。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
            },
            buttons = {
                DialogButtons(
                    confirmLabel = t("去系统设置"),
                    dismissLabel = t("知道了"),
                    onDismiss = { denied = false },
                    onConfirm = {
                        denied = false
                        KeepAlive.openNotificationSettings(context)
                    },
                )
            },
        )
    }
}

/**
 * 后台守护内容（0.4.0 改定时唤醒，不再常驻通知）：
 * 唤醒开关、通知权限、电池白名单、品牌自启动入口四件事一处
 * 看清，每项都给直达入口并说明用途。从系统设置回来自动刷新。
 * 不再自带卡片外壳与大标题，嵌在安全卡里用。
 */
@Composable
fun KeepAliveCard(showMessage: (String) -> Unit) {
    val context = LocalContext.current
    var keepOn by remember { mutableStateOf(KeepAlive.isEnabled(context)) }
    var notifOn by remember { mutableStateOf(KeepAlive.hasNotificationPermission(context)) }
    var batteryOn by remember { mutableStateOf(KeepAlive.isBatteryWhitelisted(context)) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        KeepAlive.markNotificationAsked(context)
        notifOn = granted
        showMessage(
            if (granted) t("通知开好了，TA 主动找你时能提醒到你。")
            else t("通知没开：TA 主动找你时不会提醒，可点下面去系统设置打开。"),
        )
    }
    DisposableEffect(context) {
        val lifecycle = (context as? LifecycleOwner)?.lifecycle
        if (lifecycle == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    keepOn = KeepAlive.isEnabled(context)
                    notifOn = KeepAlive.hasNotificationPermission(context)
                    batteryOn = KeepAlive.isBatteryWhitelisted(context)
                }
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
    }
    Column {
        Text(
            t("平时不常驻通知，应用约每半小时醒一次看看 TA 要不要找你，有消息才提醒。下面几项开好，唤醒更不容易被系统推迟；荣耀等机型管得严，仍可能延迟，不保证准时。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
        Spacer(Modifier.height(6.dp))
        SwitchRow(
            t("定时唤醒检查"),
            t("约每半小时醒一次查主动消息，没有常驻通知；关掉后主动消息可能延迟到你打开应用才出现"),
            keepOn,
        ) { on ->
            keepOn = on
            KeepAlive.setEnabled(context, on)
            showMessage(
                if (on) t("定时唤醒开好了，TA 找你时会提醒。")
                else t("定时唤醒关了，主动消息可能延迟到你打开应用才出现。"),
            )
        }
        KeepAliveRow(
            title = t("通知权限"),
            hint = if (notifOn) t("已开启，TA 主动找你时会提醒")
            else t("未开启：TA 主动找你时不会提醒，只能打开应用才看得到"),
            action = if (notifOn) t("去系统设置") else t("去开启"),
        ) {
            val activity = context as? Activity
            val canAskAgain = !KeepAlive.notificationAsked(context) ||
                (activity != null && Build.VERSION.SDK_INT >= 33 &&
                    ActivityCompat.shouldShowRequestPermissionRationale(
                        activity, Manifest.permission.POST_NOTIFICATIONS,
                    ))
            if (!notifOn && KeepAlive.notificationPermissionNeeded() && canAskAgain) {
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                KeepAlive.openNotificationSettings(context)
            }
        }
        KeepAliveRow(
            title = t("电池白名单"),
            hint = if (batteryOn) t("已加入，省电策略不容易推迟唤醒")
            else t("未加入：系统省电时可能推迟或拦下唤醒，TA 的主动消息会迟到"),
            action = if (batteryOn) t("已加入") else t("去设置"),
        ) {
            if (!batteryOn) KeepAlive.requestBatteryWhitelist(context)
        }
        KeepAliveRow(
            title = t("自启动与后台活动"),
            hint = brandGuide(Build.MANUFACTURER.orEmpty()),
            action = t("打开设置"),
        ) {
            KeepAlive.openBrandBackgroundSettings(context)
        }
    }
}

@Composable
private fun KeepAliveRow(
    title: String,
    hint: String,
    action: String,
    onAction: () -> Unit,
) {
    Spacer(Modifier.height(4.dp))
    Text(t(title), style = MaterialTheme.typography.bodyLarge)
    Text(t(hint), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
    Spacer(Modifier.height(6.dp))
    OutlinedButton(onClick = onAction) { Text(t(action)) }
    Spacer(Modifier.height(10.dp))
}
