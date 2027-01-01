package com.tazai.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * 备份口令弹窗（D批）：全量备份与单角色导出/导入共用，
 * 从数据与备份页拆出来，避免大页面方法寄存器超限。
 */

/**
 * 导出前选加密方式：不加密，或设口令加密（输两次确认）。
 * onChoose(null) = 不加密；onChoose(口令) = 加密导出。
 */
@Composable
fun BackupExportEncryptionDialog(
    title: String,
    onDismiss: () -> Unit,
    onChoose: (String?) -> Unit,
) {
    var encrypt by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    ThemedDialog(
        title = title,
        onDismiss = onDismiss,
        content = {
            Column {
                Text(
                    t("可以给这份文件设一个口令加密，别人拿到文件也打不开；") +
                        t("也可以不加密直接导出。模型密钥本来就不进备份文件。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(12.dp))
                ChoiceChips(
                    listOf("不加密", "设口令加密"),
                    if (encrypt) t("设口令加密") else t("不加密"),
                ) { choice ->
                    encrypt = choice == "设口令加密"
                    error = null
                }
                if (encrypt) {
                    LabeledField(
                        t("口令（至少 6 位）"), password, { password = it; error = null },
                        t("导入时要输这个口令"),
                        keyboardType = KeyboardType.Password, password = true,
                    )
                    LabeledField(
                        t("再输一次确认"), confirm, { confirm = it; error = null },
                        t("两次要一致"),
                        keyboardType = KeyboardType.Password, password = true,
                    )
                    Text(
                        t("口令只用来加密这份文件，不会保存到任何地方。") +
                            t("忘了口令，这份文件就再也打不开了，没有找回办法，请记牢。"),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Danger,
                    )
                }
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(t(it), style = MaterialTheme.typography.bodyMedium, color = Palette.Danger)
                }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = if (encrypt) t("加密导出") else t("直接导出"),
                onDismiss = onDismiss,
                onConfirm = {
                    if (!encrypt) {
                        onChoose(null)
                    } else when {
                        password.length < 6 -> error = t("口令至少 6 位，再长一点更安全。")
                        password != confirm -> error = t("两次输入的口令不一致，再检查一下。")
                        else -> onChoose(password)
                    }
                },
            )
        },
    )
}

/**
 * 导出选加密 + 导入输口令两个弹窗的统一挂载点：
 * 全量/单角色共用，父页面只传状态与回调，给大页面方法减寄存器。
 */
@Composable
fun BackupEncryptionDialogs(
    exportTitle: String,
    showExportEncryption: Boolean,
    onDismissExportEncryption: () -> Unit,
    onChooseExportEncryption: (String?) -> Unit,
    showImportPassword: Boolean,
    importPasswordError: String?,
    unlocking: Boolean,
    onDismissImportPassword: () -> Unit,
    onSubmitImportPassword: (String) -> Unit,
) {
    if (showExportEncryption) {
        BackupExportEncryptionDialog(
            title = exportTitle,
            onDismiss = onDismissExportEncryption,
            onChoose = onChooseExportEncryption,
        )
    }
    if (showImportPassword) {
        BackupImportPasswordDialog(
            error = importPasswordError,
            busy = unlocking,
            onDismiss = onDismissImportPassword,
            onSubmit = onSubmitImportPassword,
        )
    }
}

/**
 * 导入加密备份时输口令。错口令由调用方把 error 传回来，
 * 弹窗不关、可以重输；没解开之前不会导入任何数据。
 */
@Composable
fun BackupImportPasswordDialog(
    error: String?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var password by remember { mutableStateOf("") }
    ThemedDialog(
        title = t("这份备份已加密"),
        onDismiss = { if (!busy) onDismiss() },
        content = {
            Column {
                Text(
                    t("输入导出时设的口令才能打开。口令不对不会导入任何数据，") +
                        t("也不会影响现在手机里的数据。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                LabeledField(
                    t("口令"), password, { password = it },
                    t("导出时设的口令"),
                    keyboardType = KeyboardType.Password, password = true,
                )
                error?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(t(it), style = MaterialTheme.typography.bodyMedium, color = Palette.Danger)
                }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = if (busy) t("正在打开…") else t("打开备份"),
                onDismiss = onDismiss,
                confirmEnabled = !busy && password.isNotEmpty(),
                dismissEnabled = !busy,
                onConfirm = { if (!busy && password.isNotEmpty()) onSubmit(password) },
            )
        },
    )
}
