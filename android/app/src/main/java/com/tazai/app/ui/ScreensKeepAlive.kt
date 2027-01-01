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
 * 通知权限正规申请 + 保活服务拉起（0.1.18），挂在 App 根部：
 * 进主界面后先说明用途再弹系统权限框，绝不静默跳过；
 * 被拒当场明说影响并给直达系统设置的入口，之后不再自动弹
 * （「我」页守护卡里可随时再开）。保活开关开着时拉起前台服务。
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
        if (KeepAlive.isEnabled(context)) KeepAlive.start(context)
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
                    t("TA 主动联系你、或后台守护需要你点开时，要靠通知提醒。") +
                        t("不开的话，消息只能等你打开应用才看得到。") +
                        t("守护通知不响铃、不震动，也可以在「我」页关掉。"),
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
 * 后台守护内容（0.1.18；0.2.0 挪进「我」页安全组折叠展开）：
 * 保活开关、通知权限、电池白名单、品牌自启动入口四件事一处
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
            t("让 TA 在后台也能主动联系你。下面几项都开好，后台才不容易被系统清掉。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
        Spacer(Modifier.height(6.dp))
        SwitchRow(
            t("后台守护服务"),
            t("常驻一条不响铃的通知保住进程；关掉后 TA 只能在你打开应用时找你"),
            keepOn,
        ) { on ->
            keepOn = on
            KeepAlive.setEnabled(context, on)
            showMessage(if (on) t("后台守护开好了。") else t("后台守护关了，TA 后台可能联系不上你。"))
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
            hint = if (batteryOn) t("已加入，省电策略不会清掉后台守护")
            else t("未加入：系统省电时可能清掉后台，TA 就联系不上你"),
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
