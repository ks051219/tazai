package com.tazai.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import com.tazai.app.data.TheaterPersona
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.launch

/**
 * 身份管理（0.1.13 界面批）：「我」页用户信息区展开统一管理——
 * 身份列表带绑定标注，可绑定/改绑/解绑、编辑、删除（带确认），
 * 新增可选择是否绑定。选场景页只显示我自己+未绑定/绑定当前+临时。
 * 本件独立文件+独立提交，可单独回滚。
 */
/**
 * 身份列表进程内缓存（0.1.17）：「我」页展开/收起、进二级页返回时
 * 先显示缓存的最终高度，不再先闪「还没有身份」再跳成列表；
 * 短时间重进不重复拉，增删改后强制刷新。null = 还没拉到过。
 */
private object IdentityCache {
    var personas by mutableStateOf<List<TheaterPersona>?>(null)
    var lastRefreshMs: Long = 0L
    var inFlight: Boolean = false
}

@Composable
fun IdentityManager(
    characters: List<CharacterItem>,
    showMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val personas = IdentityCache.personas ?: emptyList()
    var editing by remember { mutableStateOf<TheaterPersona?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<TheaterPersona?>(null) }

    fun reload(force: Boolean = false) {
        if (IdentityCache.inFlight) return
        val fresh = IdentityCache.personas != null &&
            System.currentTimeMillis() - IdentityCache.lastRefreshMs < 15_000L
        if (fresh && !force) return
        IdentityCache.inFlight = true
        scope.launch {
            try {
                runCatching { Api.personas() }
                    .onSuccess {
                        IdentityCache.personas = it
                        IdentityCache.lastRefreshMs = System.currentTimeMillis()
                    }
                    .onFailure { showMessage(friendlyError(it, t("身份加载失败。"))) }
            } finally {
                IdentityCache.inFlight = false
            }
        }
    }
    LaunchedEffect(Unit) { reload() }

    Column(Modifier.fillMaxWidth()) {
        Text(t("我的身份"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(
            t("绑定到角色的身份，只在那个角色的小剧场出现；未绑定的随处可选。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
        Spacer(Modifier.height(8.dp))
        if (IdentityCache.personas == null) {
            // 首拉还没回来：先占一行高度，列表到了不跳高。
            Box(Modifier.fillMaxWidth().height(44.dp), contentAlignment = Alignment.CenterStart) {
                Text(t("正在加载身份…"), style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
            }
        } else if (personas.isEmpty()) {
            Text(t("还没有身份。"), style = MaterialTheme.typography.bodyMedium, color = Palette.Muted)
        }
        personas.forEach { persona ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(persona.name, style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold)
                    Text(
                        t(listOf(
                            listOf(persona.gender, persona.pronoun)
                                .filter { it.isNotBlank() }.joinToString(" · "),
                            persona.description,
                            if (persona.boundCharacterId > 0)
                                t("已绑定 · ${persona.boundCharacterName.ifBlank { t("某位 TA") }}")
                            else t("未绑定"),
                        ).filter { it.isNotBlank() }.joinToString(" · ")),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
                TextButton(onClick = { editing = persona }) { Text(t("编辑/绑定")) }
                TextButton(onClick = { deleting = persona }) {
                    Text(t("删除"), color = Palette.Danger)
                }
            }
            HorizontalDivider(color = Palette.Line.copy(alpha = 0.6f))
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = { adding = true }, modifier = Modifier.fillMaxWidth()) {
            Text(t("＋ 新增身份"))
        }
    }

    if (adding || editing != null) {
        val initial = editing
        var name by remember(initial?.id, adding) { mutableStateOf(initial?.name ?: "") }
        var desc by remember(initial?.id, adding) { mutableStateOf(initial?.description ?: "") }
        var gender by remember(initial?.id, adding) { mutableStateOf(initial?.gender ?: "") }
        var pronoun by remember(initial?.id, adding) { mutableStateOf(initial?.pronoun ?: "") }
        var boundId by remember(initial?.id, adding) {
            mutableStateOf(initial?.boundCharacterId ?: 0L)
        }
        var boundMenu by remember { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        ThemedDialog(
            title = if (initial == null) t("新增身份") else t("编辑身份"),
            onDismiss = { adding = false; editing = null },
            content = {
                // 字段变多后弹窗内容可滚，小屏/大字号不溢出。
                Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) {
                    LabeledField(t("名字"), name, { name = it }, t("比如：陈主管"))
                    IdentityFields(
                        gender = gender, onGenderChange = { gender = it },
                        pronoun = pronoun, onPronounChange = { pronoun = it },
                        intro = desc, onIntroChange = { desc = it },
                        introLabel = t("一句话设定（选填）"),
                        introHint = t("比如：对方的部门主管，表面严厉其实护短"),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(t("绑定角色"), style = MaterialTheme.typography.labelMedium,
                        color = Palette.Muted)
                    Box {
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                .background(Palette.FieldBg)
                                .clickable { boundMenu = true }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                characters.firstOrNull { it.id == boundId }?.name ?: t("未绑定"),
                                modifier = Modifier.weight(1f),
                            )
                            Text("▾", color = Palette.Accent)
                        }
                        DropdownMenu(
                            expanded = boundMenu,
                            onDismissRequest = { boundMenu = false },
                            modifier = Modifier.heightIn(max = 320.dp),
                        ) {
                            DropdownMenuItem(
                                text = { Text(t("未绑定")) },
                                onClick = { boundId = 0L; boundMenu = false },
                            )
                            characters.forEach { c ->
                                DropdownMenuItem(
                                    text = { Text(t("绑定 · ${c.name}")) },
                                    onClick = { boundId = c.id; boundMenu = false },
                                )
                            }
                        }
                    }
                    if (boundId > 0) {
                        TextButton(onClick = { boundId = 0L }) { Text(t("解绑")) }
                    }
                }
            },
            buttons = {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { adding = false; editing = null },
                        modifier = Modifier.weight(1f),
                    ) { Text(t("取消")) }
                    Button(
                        onClick = {
                            if (name.isBlank()) { showMessage(t("身份名字不能为空。")); return@Button }
                            saving = true
                            scope.launch {
                                runCatching {
                                    if (initial == null) {
                                        Api.createPersona(name, desc, boundId, gender, pronoun)
                                    } else {
                                        Api.updatePersona(initial.id, name, desc, boundId, gender, pronoun)
                                    }
                                }.onSuccess {
                                    adding = false; editing = null; reload(force = true)
                                    showMessage(t("身份保存好了。"))
                                }.onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                                saving = false
                            }
                        },
                        enabled = !saving,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                    ) { Text(t("保存")) }
                }
            },
        )
    }

    deleting?.let { persona ->
        ConfirmDialog(
            title = t("删除这个身份？"),
            text = "「${persona.name}」会从身份列表里删掉，不能恢复；已经演过的场次不受影响。",
            confirmLabel = t("删除"),
            danger = true,
            onDismiss = { deleting = null },
            onConfirm = {
                deleting = null
                scope.launch {
                    runCatching { Api.deletePersona(persona.id) }
                        .onSuccess { reload(force = true); showMessage("已删除身份「${persona.name}」。") }
                        .onFailure { showMessage(friendlyError(it, t("删除没成功，再试一次。"))) }
                }
            },
        )
    }
}
