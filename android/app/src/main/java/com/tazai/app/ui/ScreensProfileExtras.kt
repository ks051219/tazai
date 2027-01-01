package com.tazai.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tazai.app.data.ModeSwitches
import com.tazai.app.data.characterModeLabel
import com.tazai.app.data.friendlyError
import com.tazai.app.data.normalizeCharacterMode
import kotlinx.coroutines.launch
import com.tazai.app.data.removeOpening
import com.tazai.app.data.replaceOpening
import java.time.LocalDate
import java.time.temporal.ChronoUnit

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
        t("填了就按这个叫你；留空就按关系阶段自动变——熟悉了叫名字，亲近了会起昵称。"),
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
    // 资料页五区版：区标题已写「TA 怎么叫你」，区内不再重复标题。
    showTitle: Boolean = true,
) {
    if (showTitle) {
        Spacer(Modifier.height(10.dp))
        Text(t("${pronoun}怎么叫你"), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
    }
    Text(
        t("每个关系阶段可以填一个称呼，到了那个阶段自动换；留空就用自动的（灰字是自动值）。"),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
    STAGE_NAMES.forEachIndexed { i, stageName ->
        val current = i == currentStage
        LabeledField(
            if (current) "$stageName（当前阶段）" else stageName,
            values.getOrElse(i) { "" },
            { v -> onChange(values.toMutableList().also { it[i] = v }) },
            "自动：${autoValues.getOrElse(i) { t("你") }}",
        )
    }
}

/**
 * 资料页「开场白」管理区（0.1.4，C批；五区重排改紧凑行）：主开场 + 备选
 * 逐条列标题与字数，默认露 3 条；每条可编辑全文、可删除，也可新增，
 * 确认后经 onSave 全量提交（theater_opening + alternate_greetings），
 * 成功才关弹窗。独立子 Composable，避免资料页方法寄存器膨胀。
 */
@Composable
fun OpeningsSection(
    openings: List<String>,
    saving: Boolean,
    onSave: (List<String>, (Boolean) -> Unit) -> Unit,
) {
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var deletingIndex by remember { mutableStateOf<Int?>(null) }
    var adding by remember { mutableStateOf(false) }
    var showAll by remember { mutableStateOf(false) }

    Spacer(Modifier.height(14.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(t("开场白"), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.width(8.dp))
        Text(
            t("共 ${openings.size} 条"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
    }
    Spacer(Modifier.height(4.dp))
    Text(
        t("进小剧场选场景时可以选的开场。点「编辑」看全文、改全文；删掉的选场景时就不会再出现。"),
        style = MaterialTheme.typography.bodySmall,
        color = Palette.Muted,
    )
    Spacer(Modifier.height(10.dp))
    if (openings.isEmpty()) {
        Text(
            t("还没有开场白，选场景时不会出现卡片开场。"),
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.Muted,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    } else {
        // 设计稿紧凑行：只露标题与字数，不铺内容预览；默认 3 条。
        val visibleCount = if (showAll) openings.size else minOf(3, openings.size)
        openings.take(visibleCount).forEachIndexed { index, text ->
            PaperCard(
                onClick = if (saving) null else ({ editingIndex = index }),
                contentPadding = 14.dp,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (index == 0) t("开场白 1（主开场）") else t("开场白 ${index + 1}"),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        t("${text.length} 字"),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                        maxLines = 1, softWrap = false,
                    )
                    TextButton(
                        onClick = { editingIndex = index },
                        enabled = !saving,
                    ) { Text(t("编辑")) }
                    TextButton(
                        onClick = { deletingIndex = index },
                        enabled = !saving,
                    ) { Text(t("删除"), color = Palette.Danger) }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        if (openings.size > 3) {
            OutlinedButton(
                onClick = { showAll = !showAll },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (showAll) t("收起，只看前 3 条") else t("展开全部 ${openings.size} 条"),
                    color = Palette.Muted,
                )
            }
            Spacer(Modifier.height(10.dp))
        }
    }
    OutlinedButton(
        onClick = { adding = true },
        enabled = !saving,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(t("＋ 新增开场白"), color = Palette.Accent, fontWeight = FontWeight.Bold) }

    if (adding) {
        OpeningEditorDialog(
            title = t("新增开场白"),
            initial = "",
            saving = saving,
            onDismiss = { if (!saving) adding = false },
            onSave = { text ->
                onSave(openings + text) { ok ->
                    if (ok) {
                        adding = false
                        showAll = true
                    }
                }
            },
        )
    }

    val editing = editingIndex
    if (editing != null && editing in openings.indices) {
        OpeningEditorDialog(
            title = if (editing == 0) t("编辑开场白 1（主开场）") else t("编辑开场白 ${editing + 1}"),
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
                    t("这是开场白全文，可以直接改。保存后选场景时用的就是这一版。"),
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
                    t("${text.length} 字"),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                )
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = if (saving) t("保存中…") else t("保存"),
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
        Text(t("剧场提示词"), style = MaterialTheme.typography.titleMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f))
        if (sourceLabel.isNotBlank()) {
            Text(t(sourceLabel), style = MaterialTheme.typography.bodySmall,
                color = Palette.Accent, maxLines = 1, softWrap = false)
        }
    }
    Spacer(Modifier.height(4.dp))
    Text(
        t("写下你希望 TA 在小剧场演出时遵循的说话方式。默认是空的，没有任何预置；") +
            t("只在这位角色的剧场演出时生效，日常聊天不读，清空就不再注入。") +
            t("剧场级场景由你自己写或从插件包导入。"),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
    LabeledField(
        t("剧场提示词"), value, onChange,
        t("写下你希望 TA 在剧场演出时遵循的说话方式"),
        singleLine = false, minLines = 4,
    )
}

/** 剧场提示词来源标注：与卡内 PHI 原版一致=来自卡内 PHI，否则自写；空不标。 */
fun theaterPromptSourceLabel(value: String, cardPhiOriginal: String): String = when {
    value.isBlank() -> ""
    cardPhiOriginal.isNotBlank() && value.trim() == cardPhiOriginal.trim() ->
        t("来自卡内 PHI · 可编辑")
    else -> t("自写")
}

/**
 * 资料页「分层设定」（0.1.11）：角色扩展入住的 TA 分层存放/取用。
 * 日常只带日常人设+TA日常，剧场只带剧场规则；显示字数、来源、
 * 实际注入与未带部分，核心锚点可回查。旧角色无分层时只说明现状。
 */
@Composable
fun LayersSection(characterId: Long, showMessage: (String) -> Unit) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var info by remember(characterId) {
        mutableStateOf<com.tazai.app.data.CharacterLayersInfo?>(null)
    }
    var editing by remember { mutableStateOf<com.tazai.app.data.CharacterLayer?>(null) }
    var showAnchors by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(characterId) {
        runCatching { com.tazai.app.data.Api.characterLayers(characterId) }
            .onSuccess { info = it }
            .onFailure { /* 加载失败不挡资料页 */ }
    }
    val current = info ?: return
    Spacer(Modifier.height(14.dp))
    Text(t("分层设定"), style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    if (!current.hasLayers) {
        Text(
            t("这位 TA 是合并设定（共 ${current.descriptionChars} 字），日常和剧场共用。") +
                t("用转换工具转成角色扩展再导入的 TA 会分层存放：日常只带人设和日常，剧场只带剧场规则。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
        return
    }
    Text(
        t(
            "日常实际带给模型 ${current.dailyInjectedChars} 字（人设+日常），" +
                "不带${current.dailyNotCarried.joinToString("、")}；" +
                "剧场实际带 ${current.theaterInjectedChars} 字（剧场规则），" +
                "不带${current.theaterNotCarried.joinToString("、")}。"
        ),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
    current.layers.forEach { layer ->
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    t(
                        "${layer.label} · ${layer.chars} 字" +
                            if (layer.sourceLabel.isNotBlank()) " · ${layer.sourceLabel}" else ""
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (layer.key == "theater_rules") {
                    Text(
                        if (layer.enabled) t("已启用，只在小剧场生效") else t("未启用，不进剧场"),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
            }
            if (layer.key == "theater_rules") {
                TextButton(onClick = {
                    scope.launch {
                        runCatching {
                            com.tazai.app.data.Api.putCharacterLayer(
                                characterId, layer.key, enabled = !layer.enabled,
                            )
                        }.onSuccess { info = it }
                            .onFailure { showMessage(friendlyError(it, t("开关没改成。"))) }
                    }
                }) { Text(if (layer.enabled) t("关闭") else t("启用")) }
            }
            TextButton(onClick = { editing = layer }) { Text(t("查看/编辑")) }
        }
    }
    if (current.anchors.isNotEmpty()) {
        TextButton(onClick = { showAnchors = !showAnchors }) {
            Text(t("核心原文锚点 ${current.anchors.size} 段" + if (showAnchors) "（收起）" else "（回查）"))
        }
        if (showAnchors) {
            current.anchors.take(50).forEach { anchor ->
                Text(anchor, style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted, modifier = Modifier.padding(vertical = 2.dp))
            }
            if (current.anchors.size > 50) {
                Text(t("只显示前 50 段，其余随备份保存。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
            }
        }
    }
    editing?.let { layer ->
        var draft by remember(layer.key) { mutableStateOf(layer.text) }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(t("编辑${layer.label}")) },
            text = {
                Column {
                    Text(
                        t("${layer.chars} 字 · ${layer.sourceLabel}。保存后标为你手改的。"),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = draft, onValueChange = { draft = it },
                        modifier = Modifier.fillMaxWidth().height(280.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        runCatching {
                            com.tazai.app.data.Api.putCharacterLayer(
                                characterId, layer.key, text = draft,
                            )
                        }.onSuccess { info = it; editing = null; showMessage(t("保存好了。")) }
                            .onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                    }
                }) { Text(t("保存")) }
            },
            dismissButton = {
                TextButton(onClick = { editing = null }) { Text(t("取消")) }
            },
        )
    }
}

/**
 * 角色资料页五区折叠（照设计稿重排）：基本 / 相处方式 / TA 怎么叫你 /
 * 设定与开场 / 危险区。默认只展开「基本」，多区可同时展开；
 * 收起时标题下摘要行报当前值，展开时摘要隐藏。只重排界面，不改字段与数据。
 */

/** 「基本」摘要：名字 · 年龄 · 性别 · 城市（未填城市明示）。 */
fun profileBasicSummary(name: String, age: String, gender: String, city: String): String =
    listOf(
        name.trim().ifBlank { t("未命名") },
        age.trim().takeIf { it.isNotBlank() }?.let { t("$it 岁") } ?: "",
        t(gender.trim()),
        city.trim().ifBlank { t("未填城市") },
    ).filter { it.isNotBlank() }.joinToString(" · ")

/** 「相处方式」摘要：关系 · 模式 · 单项开关开几项（界面露出的 7 项）。 */
fun profileModeSummary(relationship: String, mode: String, switches: ModeSwitches): String {
    val onCount = listOf(
        switches.proactive, switches.memory, switches.diary, switches.growth,
        switches.randomEvents, switches.weeklyLine, switches.sharedMoments,
    ).count { it }
    return listOf(
        relationship.trim().takeIf { it.isNotBlank() }?.let { t(it) } ?: t("未选关系"),
        t(characterModeLabel(mode)),
        t("单项开关开 $onCount/7"),
    ).joinToString(" · ")
}

/**
 * 「TA 怎么叫你」摘要：一次性剧情明示默认 {{user}}、不用填；
 * 其余报已填阶段数与当前阶段实际称呼（手填优先，留空用自动值）。
 */
fun profileCallSummary(
    mode: String,
    values: List<String>,
    autoValues: List<String>,
    currentStage: Int,
): String {
    if (normalizeCharacterMode(mode) == "oneshot") {
        return t("一次性剧情 · 默认 {{user}}，不用填")
    }
    val filled = values.count { it.isNotBlank() }
    val current = values.getOrElse(currentStage) { "" }.trim()
        .ifBlank { autoValues.getOrElse(currentStage) { t("你") } }
    return if (filled > 0) {
        t("已填 $filled/5 个阶段 · 当前叫你「$current」")
    } else {
        t("全部自动 · 当前叫你「$current」")
    }
}

/** 「设定与开场」摘要：长设定字数 · 剧场提示词 · 开场白条数。 */
fun profileSettingSummary(
    description: String,
    theaterPrompt: String,
    openingsCount: Int,
): String {
    val longLen = description.trim().length
    return t("长设定") + (if (longLen > 0) t(" $longLen 字") else t("未填")) +
        t(" · 剧场提示词") + (if (theaterPrompt.isNotBlank()) t("已填") else t("未填")) +
        t(" · 开场白 $openingsCount 条")
}

/** 相识天数：填了相识日期按日期算（当天为第 1 天），没填用后端建档日天数。 */
fun profileMeetDays(metDate: String, fallbackDays: Int?): Int? {
    val raw = metDate.trim()
    if (raw.isBlank()) return fallbackDays
    val parsed = runCatching { LocalDate.parse(raw) }.getOrNull() ?: return fallbackDays
    val diff = ChronoUnit.DAYS.between(parsed, LocalDate.now())
    return if (diff >= 0) (diff + 1).toInt() else fallbackDays
}

/** 资料页顶栏：返回 + 标题 + 右侧当前模式徽标（照设计稿）。 */
@Composable
fun ProfileHeader(modeLabel: String, onBack: () -> Unit) {
    Spacer(Modifier.height(24.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "‹",
            style = MaterialTheme.typography.headlineMedium,
            color = Palette.Accent,
            // 返回箭头固有宽不断行，英文长标题+模式徽标挤不动它。
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.clickable { onBack() }.padding(end = 12.dp),
        )
        // 英文 "Character profile" + 长模式徽标同行：标题单行自适应
        // 缩小（下限 19sp）而不是占两行；中文标题原字号不变。
        SingleLineFitText(
            t("角色资料"),
            style = MaterialTheme.typography.headlineMedium,
            minFontSize = 19.sp,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier.clip(RoundedCornerShape(999.dp))
                .background(Palette.AccentSoft)
                .border(1.dp, Palette.Accent.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp)
        ) {
            Text(
                t(modeLabel),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Accent,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
    Spacer(Modifier.height(14.dp))
}

/** 顶部身份卡：头像 + 名字 + 关系 / 模式 / 相识天数，随编辑实时变。 */
@Composable
fun ProfileIdentityCard(
    name: String,
    avatarPath: String,
    relationship: String,
    modeLabel: String,
    daysTogether: Int?,
) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Palette.Card)
            .border(1.dp, Palette.Line, RoundedCornerShape(20.dp))
            .padding(horizontal = 15.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(name, avatarPath, size = 48)
        Spacer(Modifier.width(13.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name.ifBlank { t("未命名") },
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                color = Palette.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = listOf(
                relationship.trim().takeIf { it.isNotBlank() }?.let { t(it) } ?: "",
                t(modeLabel),
                daysTogether?.let { t("相识第 $it 天") } ?: "",
            ).filter { it.isNotBlank() }.joinToString(" · ")
            if (sub.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(sub, style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
            }
        }
    }
}

/** 五区折叠壳：图标字 + 标题 + 摘要行（收起时）+ 箭头；点标题展开/收起。 */
@Composable
fun ProfileSection(
    icon: String,
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    danger: Boolean = false,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "profileSectionChevron",
    )
    Column(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(if (danger) Palette.Danger.copy(alpha = 0.05f) else Palette.Card)
            .border(
                1.dp,
                if (danger) Palette.Danger.copy(alpha = 0.45f) else Palette.Line,
                shape,
            )
    ) {
        Row(
            Modifier.fillMaxWidth()
                .clickable { onToggle() }
                .heightIn(min = 58.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (danger) Palette.Danger.copy(alpha = 0.14f)
                        else Palette.AccentSoft
                    ),
                contentAlignment = Alignment.Center,
            ) {
                // 图标位是 38dp 方框、只放一个字形：中文单字原样；
                // 英文把单字译成整词（Danger/Companion…）塞进方框
                // 会被裁，只取首字母恢复单字形图标，框宽不变。
                val glyph = if (icon.length > 1 && icon.all { it.code < 128 }) {
                    icon.first().uppercaseChar().toString()
                } else {
                    icon
                }
                Text(
                    glyph,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (danger) Palette.Danger else Palette.Accent,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    t(title),
                    style = MaterialTheme.typography.titleMedium,
                    color = if (danger) Palette.Danger else Palette.Ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!expanded && summary.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        t(summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.Muted,
                    )
                }
            }
            Spacer(Modifier.width(6.dp))
            Text(
                "⌄",
                fontSize = 20.sp,
                color = Palette.Muted,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.rotate(chevronRotation),
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column {
                HorizontalDivider(color = Palette.Line.copy(alpha = 0.7f))
                Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
                    content()
                }
            }
        }
    }
}

/** 一次性剧情称呼说明：填写框隐藏，明示默认 {{user}}，切回后原值还在。 */
@Composable
fun ProfileOneshotCallNotice() {
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.AccentSoft)
            .border(1.dp, Palette.Accent.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
            .padding(horizontal = 15.dp, vertical = 14.dp)
    ) {
        Text(
            t("一次性剧情，不用填称呼"),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Bold,
            color = Palette.Ink,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            t("TA 会默认用 {{user}} 称呼你。切回「长期养成」或「轻陪伴」后，") +
                t("这里恢复填写，之前填过的称呼也还在。"),
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.Ink,
        )
    }
}

/** 常驻底部保存栏：左侧报有没有未保存修改，右侧保存按钮。 */
@Composable
fun ProfileSaveBar(
    dirty: Boolean,
    saving: Boolean,
    enabled: Boolean,
    onSave: () -> Unit,
) {
    Column {
        HorizontalDivider(color = Palette.Line)
        Row(
            Modifier.fillMaxWidth()
                .background(Palette.Card.copy(alpha = 0.96f))
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val saveStateText = when {
                saving -> t("保存中…")
                dirty -> t("有修改，还没保存")
                else -> t("没有未保存的修改")
            }
            Text(
                saveStateText,
                style = MaterialTheme.typography.bodySmall,
                color = if (dirty && !saving) Palette.Accent else Palette.Muted,
                fontWeight = if (dirty && !saving) FontWeight.Bold else FontWeight.Normal,
                // 中文保持原 86dp 两行观感；英文长句加宽，少断行，
                // 保存按钮仍占剩余宽不被挤没。
                modifier = Modifier.width(
                    if (saveStateText.any { it in 'A'..'Z' || it in 'a'..'z' }) {
                        132.dp
                    } else {
                        86.dp
                    }
                ),
            )
            Button(
                onClick = onSave,
                enabled = enabled && !saving,
                modifier = Modifier.weight(1f).height(52.dp),
                shape = RoundedCornerShape(999.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
            ) {
                Text(
                    if (saving) t("保存中…") else t("保存"),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
            }
        }
    }
}
