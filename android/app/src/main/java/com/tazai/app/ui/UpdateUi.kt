package com.tazai.app.ui

import android.content.Context
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.tazai.app.core.AppUpdate
import com.tazai.app.core.UpdateInfo
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 检查更新弹窗（0.1.18，照已批准设计稿）：点「检查更新」直接弹窗，
 * 不跳二级页。四态：检查中 / 有新版（版本号变化+更新内容+下载安装，
 * 下载进度在按钮里走）/ 已是最新 / 检查失败（重试）。
 * 关闭：点弹窗外、右上角 ✕、底部次按钮；下载中先点「取消下载」。
 * 启动自动检查只在有新版时弹同一张新版卡，失败静默。
 */

private sealed interface UpdateCheckState {
    data object Checking : UpdateCheckState
    data class New(val info: UpdateInfo) : UpdateCheckState
    data object Latest : UpdateCheckState
    data object Failed : UpdateCheckState
}

/** 启动自动检查：有新版才弹窗，没网/没新版/失败全部静默。只查一轮。 */
@Composable
fun StartupUpdateCheck(enabled: Boolean) {
    val context = LocalContext.current
    var update by remember { mutableStateOf<UpdateInfo?>(null) }
    var checked by remember { mutableStateOf(false) }

    LaunchedEffect(enabled) {
        if (!enabled || checked) return@LaunchedEffect
        checked = true
        update = runCatching { AppUpdate.checkForUpdate(context) }.getOrNull()
    }

    update?.let { info ->
        UpdateDialog(info = info, onDismiss = { update = null })
    }
}

/** 手动检查更新弹窗：打开即强制刷新查一轮，失败给重试。 */
@Composable
fun ManualUpdateCheckDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var state by remember { mutableStateOf<UpdateCheckState>(UpdateCheckState.Checking) }
    var attempt by remember { mutableStateOf(0) }

    LaunchedEffect(attempt) {
        state = UpdateCheckState.Checking
        runCatching { AppUpdate.checkForUpdate(context, forceRefresh = true) }
            .onSuccess { info ->
                recordLastUpdateCheck(context)
                state = if (info != null) {
                    UpdateCheckState.New(info)
                } else {
                    UpdateCheckState.Latest
                }
            }
            .onFailure { state = UpdateCheckState.Failed }
    }

    UpdateCheckDialog(
        state = state,
        showAutoCheckToggle = true,
        onRetry = { attempt++ },
        onDismiss = onDismiss,
    )
}

/** 新版本弹窗（启动自动检查用）：与手动弹窗同一张新版卡。 */
@Composable
fun UpdateDialog(info: UpdateInfo, onDismiss: () -> Unit) {
    UpdateCheckDialog(
        state = UpdateCheckState.New(info),
        showAutoCheckToggle = false,
        onRetry = {},
        onDismiss = onDismiss,
    )
}

private fun recordLastUpdateCheck(context: Context) {
    val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date())
    context.getSharedPreferences("tazai_ui", Context.MODE_PRIVATE)
        .edit().putString("last_update_check_at", stamp).apply()
}

/** 弹窗外壳：居中卡片 + 右上角 ✕，点外关闭（Dialog 默认行为）。 */
@Composable
private fun UpdateCheckDialog(
    state: UpdateCheckState,
    showAutoCheckToggle: Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    // 下载中不许点外/✕ 关掉，免得下载变孤儿；先点「取消下载」。
    var downloading by remember { mutableStateOf(false) }
    val guardedDismiss = { if (!downloading) onDismiss() }

    Dialog(onDismissRequest = guardedDismiss) {
        Card(
            shape = RoundedCornerShape(26.dp),
            colors = CardDefaults.cardColors(containerColor = Palette.Card),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box {
                Column(Modifier.padding(horizontal = 24.dp, vertical = 22.dp)) {
                    when (state) {
                        UpdateCheckState.Checking -> UpdateCheckingBody(onCancel = guardedDismiss)
                        is UpdateCheckState.New -> UpdateNewBody(
                            info = state.info,
                            onDownloadingChange = { downloading = it },
                            onDismiss = onDismiss,
                        )
                        UpdateCheckState.Latest -> UpdateLatestBody(onDismiss = guardedDismiss)
                        UpdateCheckState.Failed -> UpdateFailedBody(
                            onRetry = onRetry,
                            onDismiss = guardedDismiss,
                        )
                    }
                    if (showAutoCheckToggle) {
                        Spacer(Modifier.height(14.dp))
                        AutoUpdateCheckRow()
                    }
                }
                Text(
                    "✕",
                    color = Palette.Muted,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable { guardedDismiss() }
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
    }
}

/** 顶部图标砖：暖陶底（检查中/有新版）/ 绿底对勾（已最新）/ 红陶底叹号（失败）。 */
@Composable
private fun UpdateIconTile(glyph: String, ok: Boolean = false, warn: Boolean = false) {
    val bg = when {
        ok -> Color(0xFFE6ECD7)
        warn -> Color(0xFFF6E0D4)
        else -> Palette.AccentSoft
    }
    val fg = when {
        ok -> Color(0xFF5D7A35)
        warn -> Color(0xFFB0512C)
        else -> Palette.Accent
    }
    Box(
        Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(62.dp).clip(RoundedCornerShape(20.dp)).background(bg),
            contentAlignment = Alignment.Center,
        ) {
            if (glyph == "↻") {
                val transition = rememberInfiniteTransition(label = "updateSpin")
                val angle by transition.animateFloat(
                    initialValue = 0f,
                    targetValue = 360f,
                    animationSpec = infiniteRepeatable(
                        tween(1000, easing = LinearEasing),
                        RepeatMode.Restart,
                    ),
                    label = "updateSpinAngle",
                )
                Text(
                    glyph, color = fg,
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.rotate(angle),
                )
            } else {
                Text(glyph, color = fg, style = MaterialTheme.typography.headlineMedium)
            }
        }
    }
}

@Composable
private fun UpdateTitle(text: String) {
    Spacer(Modifier.height(14.dp))
    Text(
        text,
        style = MaterialTheme.typography.titleLarge,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun UpdateSub(text: String) {
    Spacer(Modifier.height(6.dp))
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = Palette.Muted,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** 主按钮（暖陶胶囊）；progress 非空时按钮内走进度填充。 */
@Composable
private fun UpdatePrimaryButton(
    label: String,
    enabled: Boolean = true,
    progress: Float? = null,
    onClick: () -> Unit,
) {
    Box(
        Modifier.fillMaxWidth().height(50.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(if (enabled) Palette.Accent else Palette.Accent.copy(alpha = 0.55f))
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        if (progress != null && progress >= 0f) {
            Box(
                Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).height(50.dp)
                    .align(Alignment.CenterStart)
                    .background(Color.White.copy(alpha = 0.28f)),
            )
        }
        Text(
            label,
            color = Color(0xFFFFF8EC),
            fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1, softWrap = false,
        )
    }
}

/** 次按钮（无底胶囊文字）。 */
@Composable
private fun UpdateGhostButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().height(46.dp)
            .clip(RoundedCornerShape(999.dp))
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = Palette.Muted,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1, softWrap = false,
        )
    }
}

@Composable
private fun UpdateCheckingBody(onCancel: () -> Unit) {
    val context = LocalContext.current
    UpdateIconTile("↻")
    UpdateTitle(t("正在检查更新…"))
    UpdateSub("当前版本 v${AppUpdate.currentVersionName(context)}")
    Spacer(Modifier.height(16.dp))
    UpdateGhostButton(t("取消"), onCancel)
}

@Composable
private fun UpdateLatestBody(onDismiss: () -> Unit) {
    val context = LocalContext.current
    UpdateIconTile("✓", ok = true)
    UpdateTitle(t("已是最新版本"))
    UpdateSub(
        "当前版本 v${AppUpdate.currentVersionName(context)}，暂时没有更新。\n" +
            t("有新版时点这里就能直接下载。"),
    )
    Spacer(Modifier.height(20.dp))
    UpdatePrimaryButton(t("知道了")) { onDismiss() }
}

@Composable
private fun UpdateFailedBody(onRetry: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    UpdateIconTile("⚠", warn = true)
    UpdateTitle(t("检查失败"))
    UpdateSub(
        "没连上更新服务器，可能是网络不稳。\n" +
            "当前版本 v${AppUpdate.currentVersionName(context)} 不受影响。",
    )
    Spacer(Modifier.height(20.dp))
    UpdatePrimaryButton(t("重试")) { onRetry() }
    Spacer(Modifier.height(8.dp))
    UpdateGhostButton(t("关闭"), onDismiss)
}

/** 有新版：版本号变化 + 更新内容 + 下载安装（进度/许可/失败都在卡内）。 */
@Composable
private fun UpdateNewBody(
    info: UpdateInfo,
    onDownloadingChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var error by remember { mutableStateOf<String?>(null) }
    var needPermission by remember { mutableStateOf(false) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }

    fun setDownloading(on: Boolean) {
        downloading = on
        onDownloadingChange(on)
    }

    UpdateIconTile("↓")
    UpdateTitle(t("发现新版本"))
    Spacer(Modifier.height(10.dp))
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "v${AppUpdate.currentVersionName(context)}",
            color = Palette.Muted, style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            "  →  ", color = Palette.Muted,
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            "v${info.versionName}",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.ExtraBold,
        )
    }

    val notes = remember(info.notes) {
        AppUpdate.cleanReleaseNotes(info.notes).lines()
            .map { it.trim().removePrefix("- ").removePrefix("• ").trim() }
            .filter { it.isNotEmpty() }
    }
    if (notes.isNotEmpty()) {
        Spacer(Modifier.height(14.dp))
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Palette.AccentSoft.copy(alpha = 0.45f))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Text(
                t("更新内容"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
            Spacer(Modifier.height(4.dp))
            Column(
                Modifier.heightIn(max = 180.dp).verticalScroll(rememberScrollState()),
            ) {
                notes.forEach { line ->
                    Text(
                        "· $line",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.Ink,
                    )
                }
            }
        }
    }

    error?.let {
        Spacer(Modifier.height(12.dp))
        Text(
            it, style = MaterialTheme.typography.bodyMedium, color = Palette.Danger,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
        )
    }
    if (needPermission) {
        Spacer(Modifier.height(12.dp))
        Text(
            t("还差一步：系统需要你允许《朝守暮候》安装应用。") +
                t("点下面按钮去开启，回来再点「下载安装」。"),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
        )
    }

    Spacer(Modifier.height(20.dp))
    if (needPermission) {
        UpdatePrimaryButton(t("去开启许可")) {
            AppUpdate.openInstallPermissionSettings(context)
        }
    } else {
        UpdatePrimaryButton(
            label = if (downloading) {
                if (progress >= 0f) "正在下载… ${(progress * 100).toInt()}%"
                else t("正在下载…")
            } else t("下载安装"),
            enabled = !downloading,
            progress = if (downloading) progress else null,
        ) {
            if (!AppUpdate.canInstall(context)) {
                needPermission = true
                return@UpdatePrimaryButton
            }
            setDownloading(true)
            error = null
            progress = 0f
            downloadJob = scope.launch {
                runCatching {
                    AppUpdate.downloadApk(context, info) { progress = it }
                }.onSuccess { file ->
                    setDownloading(false)
                    runCatching { AppUpdate.installApk(context, file) }
                        .onSuccess { onDismiss() }
                        .onFailure { error = t("没能打开系统安装器，请稍后再试。") }
                }.onFailure {
                    setDownloading(false)
                    if (it !is kotlinx.coroutines.CancellationException) {
                        error = friendlyError(it, t("下载失败，稍后再试。"))
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    UpdateGhostButton(if (downloading) t("取消下载") else t("稍后再说")) {
        if (downloading) {
            downloadJob?.cancel()
            setDownloading(false)
            progress = 0f
        } else {
            onDismiss()
        }
    }
    Spacer(Modifier.height(10.dp))
    Text(
        t("覆盖安装不丢数据") + if (info.sizeBytes > 0) {
            " · 安装包约 ${"%.0f".format(info.sizeBytes / 1024.0 / 1024.0)} MB"
        } else "",
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
    )
}

/** 自动检查开关（原二级页的「更新方式」，随弹窗保留，不丢能力）。 */
@Composable
private fun AutoUpdateCheckRow() {
    val context = LocalContext.current
    var autoCheck by remember {
        mutableStateOf(
            context.getSharedPreferences("tazai_ui", Context.MODE_PRIVATE)
                .getBoolean("auto_update_check", true),
        )
    }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                t("自动检查更新"),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                t("打开应用时查一轮，有新版才弹窗"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
        }
        Switch(
            checked = autoCheck,
            onCheckedChange = { on ->
                autoCheck = on
                context.getSharedPreferences("tazai_ui", Context.MODE_PRIVATE)
                    .edit().putBoolean("auto_update_check", on).apply()
            },
        )
    }
}
