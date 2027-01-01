package com.tazai.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.tazai.app.data.Api
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.CustomStatusField
import com.tazai.app.data.friendlyError
import com.tazai.app.data.levelLabel
import com.tazai.app.data.normalizeLevel
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 自定义状态字段：给角色定几项固定状态（心情、地点、衣着……），
 * 导入卡和自己捏的角色都能用。启用的字段会按分寸带进她的状态里；
 * 标成「只在剧场」的，日常聊天不会出现。
 */
@Composable
fun StatusFieldsScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    var fields by remember(character.id) {
        mutableStateOf<List<CustomStatusField>>(emptyList())
    }
    var loading by remember(character.id) { mutableStateOf(true) }
    var loadFailed by remember(character.id) { mutableStateOf(false) }
    var editing by remember(character.id) { mutableStateOf<CustomStatusField?>(null) }
    var creating by remember(character.id) { mutableStateOf(false) }
    var deleting by remember(character.id) { mutableStateOf<CustomStatusField?>(null) }
    var saving by remember(character.id) { mutableStateOf(false) }
    var theaterLevelAvailable by remember(character.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun reload() {
        loading = true
        loadFailed = false
        runCatching { Api.statusFields(character.id) }
            .onSuccess { fields = it }
            .onFailure {
                loadFailed = true
                showMessage(friendlyError(it, t("状态字段加载失败。")))
            }
        loading = false
    }

    LaunchedEffect(character.id) {
        reload()
        runCatching { Api.prefs(character.id) }
            .onSuccess { theaterLevelAvailable = it.theaterLevelAvailable }
    }

    /** 后端回的对象若缺字段，用本地这条补齐，避免列表被刷成空白。 */
    fun merged(old: CustomStatusField, updated: CustomStatusField): CustomStatusField =
        updated.copy(
            id = if (updated.id != 0L) updated.id else old.id,
            characterId = if (updated.characterId != 0L) {
                updated.characterId
            } else old.characterId,
            label = updated.label.ifBlank { old.label },
            level = normalizeLevel(updated.level),
        )

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            ScreenHeader(
                "${character.name}的状态字段",
                "给${character.pronoun}定几项固定状态",
                onBack,
            )
            PaperCard {
                Text(
                    if (theaterLevelAvailable) {
                        t("比如心情、所在地点、衣着。启用的字段会按分寸出现在${character.pronoun}的状态里；标成「只在剧场」的，日常聊天不会出现。导入的卡和自己捏的角色都能用。")
                    } else {
                        t("比如心情、所在地点、衣着。启用的字段会按分寸出现在${character.pronoun}的状态里。导入的卡和自己捏的角色都能用。")
                    },
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = { if (!saving) creating = true },
                enabled = !saving && !loading,
                colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
            ) { Text(t("＋ 加一个字段")) }
            Spacer(Modifier.height(8.dp))
            if (loading) {
                LoadingRow()
            } else if (loadFailed && fields.isEmpty()) {
                EmptyState(t("没能打开"), t("状态字段没加载出来，点下面重新试一次。"))
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = { scope.launch { reload() } }) {
                    Text(t("重新加载"))
                }
            } else if (fields.isEmpty()) {
                EmptyState(
                    t("还没有状态字段"),
                    t("加一个试试：字段名写「心情」，值写「有点想你」。"),
                )
            }
        }
        itemsIndexed(fields, key = { index, field -> "${field.id}#$index" }) { _, field ->
            PaperCard {
                Row {
                    Column(Modifier.weight(1f)) {
                        Text(
                            field.label.ifBlank { t("未命名状态") },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            field.value.ifBlank { t("（还没填值）") },
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.Muted,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            t(
                                "分寸 · ${levelLabel(field.level)}" +
                                    if (field.enabled) "" else " · 已停用"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.Accent,
                        )
                    }
                }
                SwitchRow(
                    title = t("启用这个字段"),
                    hint = if (field.enabled) {
                        "会按上面的分寸出现在${character.pronoun}的状态里。"
                    } else {
                        t("停用中，不会出现。")
                    },
                    checked = field.enabled,
                    enabled = !saving,
                ) { enabled ->
                    if (saving) return@SwitchRow
                    saving = true
                    // 先本地翻转，手感即时；失败再翻回来并提示。
                    fields = fields.map {
                        if (it.id == field.id) it.copy(enabled = enabled) else it
                    }
                    scope.launch {
                        runCatching {
                            Api.updateStatusField(
                                field.id, JSONObject().put("enabled", enabled)
                            )
                        }.onSuccess { updated ->
                            fields = fields.map {
                                if (it.id == field.id) merged(it, updated) else it
                            }
                        }.onFailure {
                            fields = fields.map {
                                if (it.id == field.id) {
                                    it.copy(enabled = !enabled)
                                } else it
                            }
                            showMessage(friendlyError(it, t("保存失败，再试一次。")))
                        }
                        saving = false
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { if (!saving) editing = field },
                        enabled = !saving,
                    ) { Text(t("编辑")) }
                    TextButton(
                        onClick = { if (!saving) deleting = field },
                        enabled = !saving,
                    ) {
                        Text(t("删除"), color = Palette.Danger)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(32.dp)) }
    }

    if (creating || editing != null) {
        StatusFieldEditor(
            initial = editing,
            theaterLevelAvailable = theaterLevelAvailable,
            saving = saving,
            onDismiss = { if (!saving) { creating = false; editing = null } },
            onSave = { label, value, enabled, level ->
                if (saving) return@StatusFieldEditor
                saving = true
                val body = JSONObject()
                    .put("label", label)
                    .put("value", value)
                    .put("enabled", enabled)
                    .put("level", level)
                scope.launch {
                    runCatching {
                        val target = editing
                        if (target != null) {
                            Api.updateStatusField(target.id, body)
                        } else {
                            Api.createStatusField(character.id, body)
                        }
                    }.onSuccess {
                        // 成功才关表单；失败时表单和输入都留着，可改可重试。
                        creating = false
                        editing = null
                        showMessage(t("状态字段保存好了。"))
                        reload()
                    }.onFailure {
                        showMessage(
                            friendlyError(it, t("保存失败。")) + t("填的内容还在，可以再试一次。")
                        )
                    }
                    saving = false
                }
            },
        )
    }

    deleting?.let { field ->
        ConfirmDialog(
            title = t("删掉这个状态字段？"),
            text = "「${field.label.ifBlank { t("未命名状态") }}」会被删除，之后就不再出现在${character.pronoun}的状态里。",
            confirmLabel = t("删除"),
            danger = true,
            onDismiss = { if (!saving) deleting = null },
            onConfirm = {
                if (saving) return@ConfirmDialog
                saving = true
                scope.launch {
                    runCatching { Api.deleteStatusField(field.id) }
                        .onSuccess {
                            deleting = null
                            fields = fields.filter { it.id != field.id }
                            showMessage(t("删掉了。"))
                        }
                        .onFailure {
                            showMessage(friendlyError(it, t("删除失败，再试一次。")))
                        }
                    saving = false
                }
            },
        )
    }
}

@Composable
private fun StatusFieldEditor(
    initial: CustomStatusField?,
    theaterLevelAvailable: Boolean,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (label: String, value: String, enabled: Boolean, level: String) -> Unit,
) {
    var label by remember(initial?.id) { mutableStateOf(initial?.label ?: "") }
    var value by remember(initial?.id) { mutableStateOf(initial?.value ?: "") }
    var enabled by remember(initial?.id) { mutableStateOf(initial?.enabled ?: true) }
    var level by remember(initial?.id) {
        mutableStateOf(normalizeLevel(initial?.level))
    }

    ThemedDialog(
        title = if (initial == null) t("加一个状态字段") else t("编辑状态字段"),
        onDismiss = onDismiss,
        content = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LabeledField(t("字段名"), label, { label = it.take(24) }, t("比如：心情"))
                LabeledField(
                    t("值"), value, { value = it.take(120) },
                    t("比如：有点想你"),
                    singleLine = false, minLines = 2,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    t("分寸"),
                    style = MaterialTheme.typography.labelMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(8.dp))
                ChoiceChips(
                    if (theaterLevelAvailable) listOf("日常", "暧昧", "只在剧场")
                    else listOf("日常", "暧昧"),
                    if (!theaterLevelAvailable && level == "L2") t("日常") else levelLabel(level),
                ) { choice ->
                    level = when (choice) {
                        "暧昧" -> "L1"
                        "只在剧场" -> "L2"
                        else -> "L0"
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    if (theaterLevelAvailable) {
                        t("日常随处可见；暧昧跟随你们的关系；只在剧场，日常聊天永远不会出现。")
                    } else {
                        t("日常随处可见；暧昧跟随你们的关系。")
                    },
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                SwitchRow(t("启用这个字段"), "", enabled) { enabled = it }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = if (saving) t("保存中…") else t("保存"),
                onDismiss = onDismiss,
                onConfirm = { onSave(label.trim(), value.trim(), enabled, level) },
                confirmEnabled = label.isNotBlank() && !saving,
                dismissEnabled = !saving,
            )
        },
    )
}
