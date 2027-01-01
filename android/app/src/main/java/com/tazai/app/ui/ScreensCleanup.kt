package com.tazai.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.tazai.app.data.Api
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.DataUsageItem
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.launch

/**
 * 清理与重置（0.1.13 界面批，照已批准设计稿三入口）：
 * 聊天菜单清理（全部/30天以前，记忆日记关系不受影响）、
 * 资料页底部危险区重置（两栏明示清/留、可先导出、勾选知情）、
 * 数据页总览（条数/占用、单清/批量清）。
 * 本件独立文件+独立提交，可单独回滚；不改原有布局，只在底部/菜单加项。
 */
@Composable
fun ClearMessagesDialog(
    character: CharacterItem,
    onDismiss: () -> Unit,
    onCleared: (Int) -> Unit,
    showMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun clear(days: Int) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { Api.clearMessages(character.id, days) }
                .onSuccess { onCleared(it) }
                .onFailure { showMessage(friendlyError(it, t("清理没成功，再试一次。"))) }
            busy = false
        }
    }
    ThemedDialog(
        title = t("清理聊天记录"),
        onDismiss = onDismiss,
        content = {
            Column {
                Text(
                    t("只清和${character.name}的日常聊天；记忆、日记、关系和剧场记录都不受影响。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(14.dp))
                OutlinedButton(onClick = { clear(30) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth()) { Text(t("只清 30 天以前的")) }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { clear(0) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Danger),
                ) { Text(t("清理全部聊天记录")) }
            }
        },
        buttons = {
            OutlinedButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                Text(t("取消"))
            }
        },
    )
}

@Composable
fun ResetCharacterSection(
    character: CharacterItem,
    onReset: () -> Unit,
    showMessage: (String) -> Unit,
    // 资料页五区版：已在「危险区」折叠区内，只出按钮，不再套一层框与标题。
    embedded: Boolean = false,
) {
    var confirm by remember { mutableStateOf(false) }
    if (embedded) {
        OutlinedButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
            Text(t("重置这个角色"), color = Palette.Danger)
        }
    } else {
        Spacer(Modifier.height(26.dp))
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                .border(1.dp, Palette.Danger.copy(alpha = 0.5f), RoundedCornerShape(18.dp))
                .background(Palette.Danger.copy(alpha = 0.05f))
                .padding(18.dp)
        ) {
            Column {
                Text(t("危险区"), style = MaterialTheme.typography.titleMedium, color = Palette.Danger)
                Spacer(Modifier.height(6.dp))
                Text(
                    t("重置后${character.name}像刚住进来一样，设定还在，经历清零。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(t("重置这个角色"), color = Palette.Danger)
                }
            }
        }
    }
    if (confirm) {
        ResetCharacterDialog(
            character = character,
            onDismiss = { confirm = false },
            onReset = { confirm = false; onReset() },
            showMessage = showMessage,
        )
    }
}

@Composable
private fun ResetCharacterDialog(
    character: CharacterItem,
    onDismiss: () -> Unit,
    onReset: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var acknowledged by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    ThemedDialog(
        title = "重置${character.name}？",
        onDismiss = onDismiss,
        content = {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(t("将被清除"), fontWeight = FontWeight.Bold, color = Palette.Danger)
                        Text(t("聊天记录\n记忆\n日记\n关系进度\n纪念日\n剧场场次"),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(t("将保留"), fontWeight = FontWeight.Bold, color = Palette.Accent)
                        Text(t("角色设定\n头像\n世界书\n状态字段\n开场白\n扩展包"),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    t("重置前建议先在「我 → 数据与备份」导出一份备份，重置不能撤销。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = acknowledged, onCheckedChange = { acknowledged = it })
                    Text(t("我知道重置后经历清零、不能恢复"),
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        buttons = {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                    Text(t("取消"))
                }
                Button(
                    onClick = {
                        if (busy) return@Button
                        busy = true
                        scope.launch {
                            runCatching { Api.resetCharacter(character.id) }
                                .onSuccess { showMessage("${character.name}已重置，像刚住进来一样。"); onReset() }
                                .onFailure { showMessage(friendlyError(it, t("重置没成功，再试一次。"))) }
                            busy = false
                        }
                    },
                    enabled = acknowledged && !busy,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Danger),
                ) { Text(t("确认重置")) }
            }
        },
    )
}

@Composable
fun DataUsageCard(
    characters: List<CharacterItem>,
    showMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf<List<DataUsageItem>>(emptyList()) }
    var selected by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var confirmClear by remember { mutableStateOf<List<DataUsageItem>?>(null) }

    fun reload() {
        scope.launch {
            runCatching { Api.dataUsage() }.onSuccess { items = it }
        }
    }
    LaunchedEffect(characters) { reload() }
    val totalCount = items.sumOf { it.messageCount }
    val totalBytes = items.sumOf { it.bytes }

    PaperCard {
        Text(t("聊天占用"), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text(
            t("共 $totalCount 条日常聊天，约 ${formatBytes(totalBytes)}。清理只清聊天，记忆日记关系不受影响。"),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
        Spacer(Modifier.height(10.dp))
        items.forEach { item ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(
                    checked = item.characterId in selected,
                    onCheckedChange = { on ->
                        selected = if (on) selected + item.characterId
                        else selected - item.characterId
                    },
                )
                Column(Modifier.weight(1f)) {
                    Text(item.name, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        t(
                            "${item.messageCount} 条 · ${formatBytes(item.bytes)}" +
                                if (totalBytes > 0) " · 占 ${item.bytes * 100 / totalBytes}%" else ""
                        ),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
                TextButton(onClick = { confirmClear = listOf(item) }) {
                    Text(t("清理"), color = Palette.Danger)
                }
            }
            HorizontalDivider(color = Palette.Line.copy(alpha = 0.6f))
        }
        if (selected.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = { confirmClear = items.filter { it.characterId in selected } },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(t("批量清理选中 ${selected.size} 位的聊天"), color = Palette.Danger) }
        }
    }

    confirmClear?.let { targets ->
        ConfirmDialog(
            title = t("清理聊天记录？"),
            text = "将清掉 ${targets.joinToString("、") { it.name }} 的全部日常聊天，记忆、日记、关系不受影响，不能恢复。",
            confirmLabel = t("清理"),
            danger = true,
            onDismiss = { confirmClear = null },
            onConfirm = {
                confirmClear = null
                scope.launch {
                    var deleted = 0
                    var failed = false
                    targets.forEach { t ->
                        runCatching { Api.clearMessages(t.characterId, 0) }
                            .onSuccess { deleted += it }
                            .onFailure { failed = true }
                    }
                    selected = emptySet()
                    reload()
                    showMessage(
                        if (failed) t("有的没清掉，再试一次。") else "已清理 $deleted 条聊天记录。"
                    )
                }
            },
        )
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
}
