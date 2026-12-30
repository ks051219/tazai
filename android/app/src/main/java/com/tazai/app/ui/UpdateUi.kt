package com.tazai.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.tazai.app.core.AppUpdate
import com.tazai.app.core.UpdateInfo
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.launch

/**
 * 启动自动检查：有新版本弹提示，一键下载并调系统安装；
 * 没网/没新版/失败全部静默，绝不打扰。只查一轮。
 */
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

/** 新版本弹窗：下载进度 + 安装许可引导 + 调系统安装器。 */
@Composable
fun UpdateDialog(info: UpdateInfo, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var error by remember { mutableStateOf<String?>(null) }
    var needPermission by remember { mutableStateOf(false) }

    ThemedDialog(
        title = "有新版本 ${info.versionName}",
        onDismiss = { if (!downloading) onDismiss() },
        content = {
            Column {
                Text(
                    "当前是 ${AppUpdate.currentVersionName(context)}。下载后覆盖安装，角色和聊天都不会丢。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                val notes = AppUpdate.cleanReleaseNotes(info.notes)
                if (notes.isNotBlank()) {
                    Spacer(Modifier.height(12.dp))
                    Text("这一版更新了什么", style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(4.dp))
                    Column(
                        Modifier.heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(notes, style = MaterialTheme.typography.bodyMedium,
                            color = Palette.Muted)
                    }
                }
                if (downloading) {
                    Spacer(Modifier.height(16.dp))
                    if (progress >= 0f) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                            color = Palette.Accent,
                            trackColor = Palette.AccentSoft,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "正在下载… ${(progress * 100).toInt()}%",
                            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = Palette.Accent,
                            trackColor = Palette.AccentSoft,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "正在下载…",
                            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                        )
                    }
                }
                error?.let {
                    Spacer(Modifier.height(12.dp))
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = Palette.Danger)
                }
                if (needPermission) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "还差一步：系统需要你允许《朝守暮候》安装应用。点下面按钮去开启，回来再点「下载并安装」。",
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                    )
                }
            }
        },
        buttons = {
          Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
          ) {
            OutlinedButton(
                onClick = onDismiss,
                enabled = !downloading,
                modifier = Modifier.weight(1f).height(46.dp),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = Palette.AccentSoft,
                    contentColor = Palette.Ink,
                ),
                border = null,
            ) { Text("稍后", maxLines = 1, softWrap = false) }
            Box(Modifier.weight(1.4f)) {
            if (needPermission) {
                Button(
                    onClick = { AppUpdate.openInstallPermissionSettings(context) },
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text("去开启许可", maxLines = 1, softWrap = false) }
            } else {
                Button(
                    onClick = {
                        if (!AppUpdate.canInstall(context)) {
                            needPermission = true
                            return@Button
                        }
                        downloading = true
                        error = null
                        progress = 0f
                        scope.launch {
                            runCatching {
                                AppUpdate.downloadApk(context, info) { progress = it }
                            }.onSuccess { file ->
                                downloading = false
                                runCatching { AppUpdate.installApk(context, file) }
                                    .onSuccess { onDismiss() }
                                    .onFailure {
                                        error = "没能打开系统安装器，请稍后再试。"
                                    }
                            }.onFailure {
                                downloading = false
                                error = friendlyError(it, "下载失败，稍后再试。")
                            }
                        }
                    },
                    enabled = !downloading,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) {
                    Text(
                        if (downloading) "下载中…" else "下载并安装",
                        maxLines = 1, softWrap = false,
                    )
                }
            }
            }
          }
        },
    )
}
