package com.tazai.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tazai.app.data.Api
import com.tazai.app.data.SerialProgress
import com.tazai.app.data.TheaterSettlement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 选场景页开场编辑/删除弹窗（0.1.7）：复用资料页编辑器与确认文案。 */
@Composable
fun GreetingEditDeleteDialogs(
    openings: List<String>,
    editingIndex: Int?,
    deletingIndex: Int?,
    saving: Boolean,
    onDismissEdit: () -> Unit,
    onDismissDelete: () -> Unit,
    onSaveEdit: (Int, String) -> Unit,
    onConfirmDelete: (Int) -> Unit,
) {
    val editing = editingIndex
    if (editing != null && editing in openings.indices) {
        OpeningEditorDialog(
            title = if (editing == 0) t("编辑开场白 1（主开场）") else t("编辑开场白 ${editing + 1}"),
            initial = openings[editing],
            saving = saving,
            onDismiss = { if (!saving) onDismissEdit() },
            onSave = { text -> onSaveEdit(editing, text) },
        )
    }
    val deleting = deletingIndex
    if (deleting != null && deleting in openings.indices) {
        ConfirmDialog(
            title = "删掉开场白 ${deleting + 1}？",
            text = when {
                deleting == 0 && openings.size > 1 ->
                    t("这是主开场。删掉后下一条开场白会自动顶上成为主开场，") +
                        t("选场景时就没有这一条了，不能恢复。")
                openings.size == 1 ->
                    t("这是最后一条开场白。删掉后选场景时不会再出现卡片开场，不能恢复。")
                else ->
                    t("删掉后选场景时就没有这一条开场白了，不能恢复。")
            },
            confirmLabel = if (saving) t("删除中…") else t("删除"),
            danger = true,
            confirmEnabled = !saving,
            onDismiss = { if (!saving) onDismissDelete() },
            onConfirm = { onConfirmDelete(deleting) },
        )
    }
}

/** 场景图进程内缓存（0.1.17）：同图只取一次、只解码一次。 */
private val sceneImageCache = BitmapLruCache(12)

/**
 * 场景图（0.1.9 zip 附件）：异步取图解码，失败就不显示，不挡演出。
 * 0.1.17：降采样到长边约 1080（原图可能是几千像素，整图解码
 * 又慢又占内存）+ 进程内缓存（选场景↔演出往返不重复取图）+
 * 加载中先占住调用方给的固定高度，图到不跳高；真失败才收起。
 */
@Composable
fun PluginSceneImage(
    pluginId: String,
    imagePath: String,
    modifier: Modifier = Modifier,
) {
    if (pluginId.isBlank() || imagePath.isBlank()) return
    val cacheKey = "$pluginId|$imagePath"
    var bitmap by remember(cacheKey) { mutableStateOf(sceneImageCache[cacheKey]) }
    var failed by remember(cacheKey) { mutableStateOf(false) }
    LaunchedEffect(cacheKey) {
        if (bitmap != null) return@LaunchedEffect
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = Api.pluginAttachment(pluginId, imagePath)
                    ?: return@runCatching null
                decodeSampledBitmap(bytes, 1080)
            }.getOrNull()
        }
        if (decoded != null) {
            sceneImageCache.put(cacheKey, decoded)
            bitmap = decoded
        } else {
            failed = true
        }
    }
    if (failed && bitmap == null) return
    Box(modifier.background(Palette.AccentSoft.copy(alpha = 0.35f))) {
        bitmap?.let { bmp ->
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = t("场景图"),
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

/** 底部小按钮（选项/暖纸）：开着时描边加深，一眼看出状态。 */
@Composable
fun TheaterSmallButton(
    label: String,
    active: Boolean,
    textColor: Color,
    cardColor: Color,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(
            if (active) 1.5.dp else 1.dp,
            if (active) Palette.Accent else textColor.copy(alpha = 0.35f),
        ),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = if (active) Palette.Accent else textColor.copy(alpha = 0.75f),
            containerColor = cardColor,
        ),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(t(label), fontSize = 13.sp)
    }
}

/** 连载结算卡（0.1.9）：本场景完成、关键选择、下一个场景解锁/结局。 */
@Composable
fun TheaterSettlementCard(
    settlement: TheaterSettlement,
    textColor: Color,
    cardColor: Color,
    onNextChapter: () -> Unit,
    onRest: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth()
            .background(cardColor, RoundedCornerShape(18.dp))
            .padding(16.dp),
    ) {
        if (settlement.failedMessage.isNotBlank()) {
            Text(
                t(settlement.failedMessage),
                color = textColor,
                fontSize = 14.sp,
            )
        }
        Text(
            if (settlement.failedMessage.isNotBlank()) {
                t("本场景结算没保存上")
            } else if (settlement.chapter > 0) {
                t("第${settlement.chapter}章完成 · ${settlement.title}")
            } else {
                t("本场景完成 · ${settlement.title}")
            },
            color = Palette.Accent,
            style = MaterialTheme.typography.titleMedium,
        )
        if (settlement.keyChoice.isNotBlank()) {
            Text(
                t("关键选择：${settlement.keyChoice}"),
                color = textColor,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        if (settlement.flagLabels.isNotEmpty()) {
            Text(
                t("记下的选择：${settlement.flagLabels.joinToString("、")}"),
                color = textColor.copy(alpha = 0.75f),
                fontSize = 13.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        when {
            settlement.nextSceneId.isNotBlank() -> Text(
                t("下一个场景已解锁：${settlement.nextTitle}"),
                color = textColor.copy(alpha = 0.85f),
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
            settlement.ending.isNotBlank() -> Text(
                t("结局：${settlement.ending}"),
                color = textColor.copy(alpha = 0.85f),
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (settlement.nextSceneId.isNotBlank()) {
                Button(
                    onClick = onNextChapter,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Palette.Accent,
                        contentColor = Color.White,
                    ),
                ) { Text(t("进入下一个场景")) }
            }
            OutlinedButton(
                onClick = onRest,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = textColor),
            ) { Text(t("先休息")) }
        }
    }
}

/** 连载进度区（选场景页）：已完成章节、关键选择、旗标与结局收集。 */
@Composable
fun SerialProgressSection(progress: List<SerialProgress>) {
    if (progress.isEmpty()) return
    Column(
        Modifier.fillMaxWidth()
            .background(Palette.Card, RoundedCornerShape(18.dp))
            .padding(16.dp),
    ) {
        Text(
            t("连载进度"),
            style = MaterialTheme.typography.titleMedium,
            color = Palette.Ink,
        )
        progress.forEach { group ->
            Text(
                group.pluginName.ifBlank { t("连载") },
                color = Palette.Accent,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 10.dp),
            )
            group.completed.forEach { chapter ->
                Text(
                    t(
                        "✓ 第${chapter.chapter}章 ${chapter.title}" +
                            if (chapter.keyChoice.isNotBlank()) {
                                " · ${chapter.keyChoice}"
                            } else {
                                ""
                            }
                    ),
                    color = Palette.Ink.copy(alpha = 0.85f),
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (group.flagLabels.isNotEmpty()) {
                Text(
                    t("记下的选择：${group.flagLabels.joinToString("、")}"),
                    color = Palette.Muted,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (group.endings.isNotEmpty()) {
                Text(
                    t("结局收集：${group.endings.joinToString("、")}"),
                    color = Palette.Muted,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}
