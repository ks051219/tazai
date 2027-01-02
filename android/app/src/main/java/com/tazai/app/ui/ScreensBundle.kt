package com.tazai.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tazai.app.data.BundleZip

/**
 * 扩展合集预览（0.5.0 功能批③）：先列清合集里每个子包，
 * 坏的标明跳过原因；勾选要装的之后逐个走单包确认
 * （每个包单独确认给谁用），失败单个跳过不挡后面的。
 */

fun bundleTypeLabel(type: String): String = when (type) {
    "character" -> "角色包"
    "story" -> "剧情扩展"
    "life" -> "生活扩展"
    "theme" -> "主题扩展"
    "rule" -> "规则包"
    "language" -> "语言包"
    "preset" -> "模式预设包"
    "anniversary" -> "纪念日心愿包"
    "weekly_line" -> "一周生活线包"
    "shared_moments" -> "共同小事包"
    "voice" -> "音色包"
    "bundle" -> "扩展合集"
    "unknown" -> "未知类型"
    else -> type
}

@Composable
fun BundleImportDialog(
    bundle: BundleZip.Result,
    onDismiss: () -> Unit,
    onStart: (List<BundleZip.SubPack>) -> Unit,
) {
    val checked = remember(bundle) {
        mutableStateListOf<Boolean>().apply {
            addAll(bundle.subPacks.map { it.importable })
        }
    }
    val selectedCount = checked.count { it }
    ThemedDialog(
        title = t("导入合集「${bundle.name}」"),
        onDismiss = onDismiss,
        content = {
            Column {
                Text(
                    t("合集里有 ${bundle.subPacks.size} 个子包。勾选要装的，接下来会逐个确认每个包给谁用；") +
                        t("某个包装不上会跳过并说明，不挡后面的。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                bundle.problems.forEach { problem ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        t(problem),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Danger,
                    )
                }
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.heightIn(max = 380.dp)) {
                    itemsIndexed(bundle.subPacks) { index, pack ->
                        Row(
                            Modifier.padding(vertical = 4.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Checkbox(
                                checked = checked[index],
                                enabled = pack.importable,
                                onCheckedChange = { checked[index] = it },
                            )
                            Column(Modifier.weight(1f).padding(top = 10.dp)) {
                                Text(
                                    pack.name +
                                        if (pack.version.isNotBlank()) " · ${pack.version}" else "",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (pack.importable) Palette.Ink else Palette.Muted,
                                )
                                Text(
                                    t(bundleTypeLabel(pack.packageType)) +
                                        if (pack.appliesText.isNotBlank()) {
                                            " · " + t(pack.appliesText)
                                        } else {
                                            ""
                                        },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Palette.Muted,
                                )
                                if (pack.problem != null) {
                                    Text(
                                        t(pack.problem),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Palette.Danger,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = if (selectedCount > 0) {
                    t("逐个确认（$selectedCount 个）")
                } else {
                    t("先勾选要装的包")
                },
                dismissLabel = t("取消"),
                confirmEnabled = selectedCount > 0,
                onDismiss = onDismiss,
                onConfirm = {
                    onStart(bundle.subPacks.filterIndexed { index, _ -> checked[index] })
                },
            )
        },
    )
}

/** 合集逐个导入结束后的汇总：装好了哪些、跳过了哪些及原因。 */
@Composable
fun BundleSummaryDialog(
    bundleName: String,
    results: List<String>,
    onDismiss: () -> Unit,
) {
    ThemedDialog(
        title = t("合集「$bundleName」导入完成"),
        onDismiss = onDismiss,
        content = {
            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                itemsIndexed(results) { _, line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.Ink,
                        modifier = Modifier.padding(vertical = 3.dp),
                    )
                }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = t("知道了"),
                dismissLabel = t("关闭"),
                onDismiss = onDismiss,
                onConfirm = onDismiss,
            )
        },
    )
}
