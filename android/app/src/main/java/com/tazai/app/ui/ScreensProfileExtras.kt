package com.tazai.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tazai.app.data.openingPreview
import com.tazai.app.data.removeOpening
import com.tazai.app.data.replaceOpening

/**
 * 资料页「她怎么叫你」（0.1.4，C批）：手动称呼输入。
 * 自动称呼时输入框留空、当前称呼只作占位提示（见 addressTermInputValue），
 * 保存时随资料一起提交 address_term：非空=手动，空串=恢复自动。
 */
@Composable
fun AddressTermField(
    pronoun: String,
    value: String,
    placeholder: String,
    onChange: (String) -> Unit,
) {
    LabeledField("${pronoun}怎么叫你", value, onChange, placeholder)
    Text(
        "填了就按这个叫你；留空就按关系阶段自动变——熟悉了叫名字，亲近了会起昵称。",
        style = MaterialTheme.typography.bodySmall,
        color = Palette.Muted,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

private val STAGE_NAMES = listOf("初识", "熟悉", "亲近", "交心", "专属")

/**
 * 资料页五阶段称呼（0.1.7）：每阶段一栏，留空用自动值（占位显示），
 * 当前阶段高亮标注；到阶段自动换称呼。
 */
@Composable
fun AddressTermsByStageField(
    pronoun: String,
    values: List<String>,
    autoValues: List<String>,
    currentStage: Int,
    onChange: (List<String>) -> Unit,
) {
    Spacer(Modifier.height(10.dp))
    Text("${pronoun}怎么叫你", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Text(
        "每个关系阶段可以填一个称呼，到了那个阶段自动换；留空就用自动的（灰字是自动值）。",
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
    STAGE_NAMES.forEachIndexed { i, stageName ->
        val current = i == currentStage
        LabeledField(
            if (current) "$stageName（当前阶段）" else stageName,
            values.getOrElse(i) { "" },
            { v -> onChange(values.toMutableList().also { it[i] = v }) },
            "自动：${autoValues.getOrElse(i) { "你" }}",
        )
    }
}

/**
 * 资料页「开场白」管理区（0.1.4，C批）：主开场 + 备选逐条列出，
 * 每条可编辑全文、可删除；编辑/删除确认后经 onSave 全量提交
 * （theater_opening + alternate_greetings），成功才关弹窗。
 * 这是用户自己的数据，剧场级开场也直接显示全文、不做遮蔽
 * （遮蔽只在选幕预览）。独立子 Composable，避免资料页方法寄存器膨胀。
 */
@Composable
fun OpeningsSection(
    openings: List<String>,
    saving: Boolean,
    onSave: (List<String>, (Boolean) -> Unit) -> Unit,
) {
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var deletingIndex by remember { mutableStateOf<Int?>(null) }

    Spacer(Modifier.height(14.dp))
    Text("开场白", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Text(
        "进小剧场选幕时可以选的开场。点「编辑」看全文、改全文；删掉的选幕时就不会再出现。",
        style = MaterialTheme.typography.bodySmall,
        color = Palette.Muted,
    )
    Spacer(Modifier.height(10.dp))
    if (openings.isEmpty()) {
        Text(
            "还没有开场白，选幕时不会出现卡片开场。",
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.Muted,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    } else {
        openings.forEachIndexed { index, text ->
            PaperCard(onClick = if (saving) null else ({ editingIndex = index })) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (index == 0) "开场白 1（主开场）" else "开场白 ${index + 1}",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { editingIndex = index },
                        enabled = !saving,
                    ) { Text("编辑") }
                    TextButton(
                        onClick = { deletingIndex = index },
                        enabled = !saving,
                    ) { Text("删除", color = Palette.Danger) }
                }
                Text(
                    openingPreview(text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Ink.copy(alpha = 0.78f),
                )
            }
            Spacer(Modifier.height(10.dp))
        }
    }

    val editing = editingIndex
    if (editing != null && editing in openings.indices) {
        OpeningEditorDialog(
            title = if (editing == 0) "编辑开场白 1（主开场）" else "编辑开场白 ${editing + 1}",
            initial = openings[editing],
            saving = saving,
            onDismiss = { if (!saving) editingIndex = null },
            onSave = { text ->
                onSave(replaceOpening(openings, editing, text)) { ok ->
                    if (ok) editingIndex = null
                }
            },
        )
    }

    val deleting = deletingIndex
    if (deleting != null && deleting in openings.indices) {
        ConfirmDialog(
            title = "删掉开场白 ${deleting + 1}？",
            text = when {
                deleting == 0 && openings.size > 1 ->
                    "这是主开场。删掉后下一条开场白会自动顶上成为主开场，" +
                        "选幕时就没有这一条了，不能恢复。"
                openings.size == 1 ->
                    "这是最后一条开场白。删掉后选幕时不会再出现卡片开场，不能恢复。"
                else ->
                    "删掉后选幕时就没有这一条开场白了，不能恢复。"
            },
            confirmLabel = if (saving) "删除中…" else "删除",
            danger = true,
            confirmEnabled = !saving,
            onDismiss = { if (!saving) deletingIndex = null },
            onConfirm = {
                onSave(removeOpening(openings, deleting)) { ok ->
                    if (ok) deletingIndex = null
                }
            },
        )
    }
}

/** 开场白全文编辑弹窗：复用卡指令编辑形态（多行输入 + 保存/取消）。 */
@Composable
fun OpeningEditorDialog(
    title: String,
    initial: String,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    ThemedDialog(
        title = title,
        onDismiss = onDismiss,
        content = {
            Column {
                Text(
                    "这是开场白全文，可以直接改。保存后选幕时用的就是这一版。",
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth().height(260.dp),
                    minLines = 8,
                    enabled = !saving,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                    colors = themedFieldColors(),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "${text.length} 字",
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                )
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = if (saving) "保存中…" else "保存",
                onDismiss = onDismiss,
                onConfirm = { onSave(text) },
                confirmEnabled = text.isNotBlank() && !saving,
                dismissEnabled = !saving,
            )
        },
    )
}

/** 每角色剧场提示词（去开关定版）：默认空、无预置；写了只在该角色
 * 剧场演出时注入，日常不读，清空即关。随资料保存一起提交。 */
@Composable
fun TheaterPromptField(value: String, sourceLabel: String, onChange: (String) -> Unit) {
    Spacer(Modifier.height(14.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("剧场提示词", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f))
        if (sourceLabel.isNotBlank()) {
            Text(sourceLabel, style = MaterialTheme.typography.bodySmall,
                color = Palette.Accent)
        }
    }
    Spacer(Modifier.height(4.dp))
    Text(
        "写下你希望 TA 在小剧场演出时遵循的说话方式。默认是空的，没有任何预置；" +
            "只在这位角色的剧场演出时生效，日常聊天不读，清空就不再注入。" +
            "剧场级幕由你自己写或从插件包导入。",
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
    LabeledField(
        "剧场提示词", value, onChange,
        "写下你希望 TA 在剧场演出时遵循的说话方式",
        singleLine = false, minLines = 4,
    )
}

/** 剧场提示词来源标注：与卡内 PHI 原版一致=来自卡内 PHI，否则自写；空不标。 */
fun theaterPromptSourceLabel(value: String, cardPhiOriginal: String): String = when {
    value.isBlank() -> ""
    cardPhiOriginal.isNotBlank() && value.trim() == cardPhiOriginal.trim() ->
        "来自卡内 PHI · 可编辑"
    else -> "自写"
}
