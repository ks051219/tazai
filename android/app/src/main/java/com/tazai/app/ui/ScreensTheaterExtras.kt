package com.tazai.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.tazai.app.data.TheaterActiveSession
import com.tazai.app.data.TheaterGreeting
import com.tazai.app.data.TheaterPersona
import com.tazai.app.data.LOCKED_GREETING_PREVIEW
import com.tazai.app.data.levelLabel

/** 续演卡（0.0.23）：未结束的一场可继续。 */
@Composable
fun TheaterResumeCard(active: TheaterActiveSession, starting: Boolean, onResume: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
            .background(Palette.AccentSoft).padding(20.dp)
    ) {
        Text("还没演完", style = MaterialTheme.typography.labelMedium, color = Palette.Accent)
        Spacer(Modifier.height(6.dp))
        Text(active.title.ifBlank { "小剧场" }, style = MaterialTheme.typography.titleLarge, color = Palette.Ink)
        Text(
            "分寸 · ${levelLabel(active.level)}" +
                if (active.personaName.isNotBlank()) " · 我是${active.personaName}" else "",
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = onResume, enabled = !starting,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
        ) { Text(if (starting) "正在接上…" else "继续这一幕") }
    }
}

/** 身份选择（0.0.23）：我自己 / 用过的 / 新建，只本场生效。 */
@Composable
fun TheaterPersonaPicker(
    personas: List<TheaterPersona>,
    selectedId: Long,
    newName: String,
    onNewNameChange: (String) -> Unit,
    newDesc: String,
    onNewDescChange: (String) -> Unit,
    onSelect: (Long) -> Unit,
) {
    SectionTitle("这场你是谁")
    PaperCard {
        PersonaRow("我自己", "用设置里的名字，和日常一样", selectedId == 0L) { onSelect(0L) }
        personas.forEach { p ->
            PersonaRow(p.name, p.description.ifBlank { "用过的身份" }, selectedId == p.id) { onSelect(p.id) }
        }
        PersonaRow("新建一个身份", "名字加一句话，只在这场用", selectedId == -1L) { onSelect(-1L) }
        if (selectedId == -1L) {
            LabeledField("名字", newName, onNewNameChange, "比如：陈主管")
            LabeledField("一句话身份（选填）", newDesc, onNewDescChange, "比如：她的部门主管", singleLine = false, minLines = 2)
        }
    }
}

@Composable
private fun PersonaRow(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .background(if (selected) Palette.AccentSoft else Palette.Card)
            .clickable { onClick() }.padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = Palette.Ink)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Palette.Muted, maxLines = 2)
        }
        Text(if (selected) "●" else "○", color = Palette.Accent)
    }
    Spacer(Modifier.height(8.dp))
}

/** 多开场白选择（0.0.23）：只在卡片开场时用。
 * 0.1.7：每条右侧编辑/删除小按钮（不挤单选圈），与资料页同一套逻辑。 */
@Composable
fun TheaterGreetingPicker(
    greetings: List<TheaterGreeting>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onEdit: (Int) -> Unit = {},
    onDelete: (Int) -> Unit = {},
) {
    if (greetings.isEmpty()) return
    SectionTitle("选一个开场")
    PaperCard {
        greetings.forEach { g ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                    .background(
                        if (selectedIndex == g.index) Palette.AccentSoft else Palette.Card
                    )
                    .clickable { onSelect(g.index) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (g.index == 0) "主开场" else "开场 ${g.index + 1}",
                        style = MaterialTheme.typography.bodyLarge, color = Palette.Ink,
                    )
                    Text(
                        if (g.locked) LOCKED_GREETING_PREVIEW
                        else g.preview.ifBlank { "从这个开场演起" },
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.Muted, maxLines = 2,
                    )
                }
                TextButton(onClick = { onEdit(g.index) }) { Text("编辑") }
                TextButton(onClick = { onDelete(g.index) }) {
                    Text("删除", color = Palette.Danger)
                }
                Text(if (selectedIndex == g.index) "●" else "○", color = Palette.Accent)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** 选幕页开场编辑/删除弹窗（0.1.7）：复用资料页编辑器与确认文案。 */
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
            title = if (editing == 0) "编辑开场白 1（主开场）" else "编辑开场白 ${editing + 1}",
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
            onDismiss = { if (!saving) onDismissDelete() },
            onConfirm = { onConfirmDelete(deleting) },
        )
    }
}
