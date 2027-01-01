package com.tazai.app.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import com.tazai.app.data.GENDERS
import com.tazai.app.data.Api
import com.tazai.app.data.CardFile
import com.tazai.app.data.CharacterDetail
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.RELATIONSHIPS
import com.tazai.app.data.friendlyError
import com.tazai.app.data.ImportPreview
import com.tazai.app.data.parseMessageTimeMillis
import com.tazai.app.data.PluginTemplateInfo
import com.tazai.app.data.defaultModeSwitches
import com.tazai.app.data.timeSeparatorLabel
import com.tazai.app.data.statusCapsuleInnerWidthDp
import com.tazai.app.data.statusCapsuleOverflowPx
import com.tazai.app.data.statusCapsuleWidthDp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
fun CharacterListScreen(
    title: String,
    subtitle: String,
    // 0.0.19：对话页与手账页一眼可辨——同一份角色数据，两种呈现。
    journalMode: Boolean = false,
    characters: List<CharacterItem>,
    loading: Boolean,
    loadError: String? = null,
    onRetry: () -> Unit = {},
    onOpen: (CharacterItem) -> Unit,
    onCreate: () -> Unit,
    onImport: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    // 对话页按最近一条消息排序：新的在前，没聊过的沉底；
    // 时间相同/都无消息时保持后端原序（下标兜底，次序稳定不跳）。
    // 手账页不按消息排，保持原序。
    val displayCharacters = remember(characters, journalMode) {
        if (journalMode) characters else characters.withIndex()
            .sortedWith(
                // 无消息/时间解析不了按最小值沉底（compareByDescending
                // 配 nullsLast() 不但推不出类型，语义还会把空值顶到最前）。
                compareByDescending<IndexedValue<CharacterItem>> {
                    parseMessageTimeMillis(it.value.lastMessageAt) ?: Long.MIN_VALUE
                }.thenBy { it.index }
            )
            .map { it.value }
    }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t(title), style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(2.dp))
                    Text(t(subtitle), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
                }
                if (!journalMode) {
                    Column {
                        // 设计稿：40dp 小圆、白底细边、陶土色 + 号。
                        Box(
                            Modifier.size(40.dp).clip(CircleShape)
                                .background(Palette.Card)
                                .border(1.dp, Palette.Line, CircleShape)
                                .clickable { menuOpen = true }
                                .semantics { contentDescription = t("新角色") },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "＋",
                                color = Palette.Accent,
                                fontSize = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        ThemedMenu(
                            expanded = menuOpen,
                            onDismiss = { menuOpen = false },
                            items = listOf(
                                ThemedMenuItem("✏️", t("自己创建")) {
                                    menuOpen = false; onCreate()
                                },
                                ThemedMenuItem("📥", t("导入角色包")) {
                                    menuOpen = false; onImport()
                                },
                            ),
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        if (loading) {
            item { LoadingRow() }
        } else if (characters.isEmpty() && loadError != null) {
            // 加载失败 ≠ 没有角色：明确报错并给重试，绝不装空。
            item {
                EmptyState(
                    t("角色没能加载出来"),
                    "$loadError\n这不代表角色没了——先点重试；还不行就重启应用，数据都还在手机里。",
                )
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onRetry,
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(t("重试加载")) }
            }
        } else if (characters.isEmpty()) {
            item {
                if (journalMode) {
                    EmptyState(
                        t("还没有谁住进来"),
                        t("先在对话页添加角色，之后就能翻 TA 的手账。"),
                    )
                } else {
                    EmptyState(
                        t("还没有谁住进来"),
                        t("导入一张酒馆角色卡，或者自己捏一个角色。之后你们的故事从这里开始。"),
                    )
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = onImport,
                            colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                        ) { Text(t("导入角色卡")) }
                        OutlinedButton(onClick = onCreate) { Text(t("自己捏一个")) }
                    }
                }
            }
        } else {
            items(displayCharacters, key = { it.id }) { c ->
                if (journalMode) {
                    // 手账页（0.0.20 精简）：标题+阶段徽章，仅更新时多一行提示+红点。
                    PaperCard(onClick = { onOpen(c) }, contentPadding = 12.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Avatar(c.name, c.avatarPath, size = 44)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        c.name + t("的手账"),
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        // 英文长名先省略名字，阶段徽标不被挤出卡片。
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (c.stageName.isNotBlank()) {
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            t(c.stageName),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Palette.Accent,
                                            maxLines = 1,
                                            softWrap = false,
                                            modifier = Modifier
                                                .background(
                                                    Palette.AccentSoft,
                                                    RoundedCornerShape(8.dp),
                                                )
                                                .padding(horizontal = 8.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                if (c.journalUpdate.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        t(c.journalUpdate),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Palette.Accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (c.journalUpdate.isNotBlank()) {
                                Box(
                                    Modifier.size(9.dp).clip(CircleShape)
                                        .background(Color(0xFFD95F4B))
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text("›", color = Palette.Muted, style = MaterialTheme.typography.titleLarge)
                        }
                    }
                } else {
                    // 对话页：聊天列表——最近一条消息与时间，像微信列表。
                    PaperCard(onClick = { onOpen(c) }, contentPadding = 12.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box {
                                Avatar(c.name, c.avatarPath, size = 44)
                                if (c.unreadCount > 0) {
                                    // 个位数正圆、两位数才胶囊（见 UnreadCountBadge）。
                                    UnreadCountBadge(
                                        count = c.unreadCount,
                                        ringColor = Palette.Card,
                                        modifier = Modifier.align(Alignment.TopEnd)
                                            .offset(x = 6.dp, y = (-6).dp),
                                    )
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        c.name,
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        // 名字占满剩余宽先省略，胶囊与时间
                                        // 固定贴右，时间右上角对齐不错位。
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (c.routineStatus.isNotBlank()) {
                                        Spacer(Modifier.width(8.dp))
                                        StatusCapsule(c.routineStatus)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    val lastLabel = timeSeparatorLabel(
                                        null,
                                        parseMessageTimeMillis(c.lastMessageAt),
                                        System.currentTimeMillis(),
                                    )
                                    if (lastLabel != null) {
                                        Text(
                                            t(lastLabel),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Palette.Muted,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    when {
                                        c.lastMessage.isNotBlank() && c.lastMessageRole == "user" ->
                                            t("我：") + c.lastMessage
                                        c.lastMessage.isNotBlank() -> c.lastMessage
                                        else -> listOfNotNull(
                                            c.routineStatus.takeIf { it.isNotBlank() }?.let { t(it) },
                                            t("还没聊过，点进去说第一句"),
                                        ).joinToString(" · ")
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Palette.Muted,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(18.dp)) }
    }
}

/**
 * 对话页状态胶囊（0.0.20，0.0.21 修宽与跑马灯）：名字后面，固定宽
 * 完整显示 5 个中文字符（含内边距、随系统字号放大），超出在胶囊内
 * 左右滚动。0.0.20 的坑：Text 被胶囊 max 宽约束后测到的宽度就是
 * 约束宽，溢出量恒为 0，跑马灯永不触发且第 5 个字被切掉一半；
 * 现在文字用 unbounded 测真实宽，溢出量据此算，滚动确实生效。
 */
/**
 * 状态胶囊分色（设计稿，按 routineStatus 关键词判）：
 * 主动找你类暖陶土、在外活动/地点类绿、其余（昨晚聊过、休息等）灰米。
 */
private fun statusCapsuleColors(text: String): Pair<Color, Color> = when {
    listOf("主动", "刚找你", "找你了", "想你", "等你", "惦记你")
        .any { text.contains(it) } ->
        Palette.AccentSoft to Palette.Accent
    text.contains("活动") || listOf(
        "出门", "路上", "散步", "逛", "咖啡馆", "公园", "书店", "学校",
        "公司", "上班", "上课", "旅行", "外面", "街上", "市场", "健身",
        "跑步", "海边", "山里", "店里", "馆里",
    ).any { text.contains(it) } ->
        Color(0xFFDFEBD8) to Color(0xFF4F7A45)
    else -> Color(0xFFEEE6D8) to Color(0xFF8A7D6B)
}

@Composable
fun StatusCapsule(text: String) {
    val density = LocalDensity.current
    var textWidthPx by remember(text) { mutableStateOf(0) }
    val capsuleWidth = statusCapsuleWidthDp(density.fontScale)
    val innerWidthPx = with(density) { statusCapsuleInnerWidthDp(density.fontScale).dp.toPx() }
    val overflowPx = statusCapsuleOverflowPx(textWidthPx, innerWidthPx)
    val (capsuleBg, capsuleFg) = statusCapsuleColors(text)
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(capsuleBg)
            // 固定宽且不被同行名字/时间挤压：5 字必须完整露出。
            .requiredWidth(capsuleWidth.dp)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    ) {
        // 0.1.17：不溢出就不建无限动画（列表里每行一个胶囊，
        // 以前每行都挂一个永不停的 transition，哪怕文字根本不用滚，
        // 还每帧重组整行）。只有真溢出才进跑马灯分支。
        if (overflowPx > 0f) {
            StatusCapsuleMarquee(text, capsuleFg, overflowPx) { textWidthPx = it }
        } else {
            StatusCapsuleText(text, capsuleFg, offsetPx = { 0 }) { textWidthPx = it }
        }
    }
}

/** 跑马灯分支：只有文字真溢出时才建无限动画（0.1.17 从 StatusCapsule 拆出）。 */
@Composable
private fun StatusCapsuleMarquee(
    text: String,
    color: Color,
    overflowPx: Float,
    onMeasured: (Int) -> Unit,
) {
    val transition = rememberInfiniteTransition(label = "capsule")
    val offsetPx = transition.animateFloat(
        initialValue = 0f,
        targetValue = -overflowPx,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = (overflowPx * 28).toInt().coerceIn(1200, 6000),
                easing = LinearEasing,
            ),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "capsuleOffset",
    )
    // 偏移在布局阶段用 lambda 读动画值：每帧只重排这一行文字，
    // 不再触发组合期重组（以前 offsetPx by delegate 在组合期读）。
    StatusCapsuleText(text, color, offsetPx = { offsetPx.value.toInt() }, onMeasured = onMeasured)
}

/** 胶囊文字本体：unbounded 测真实宽；offsetPx 延迟到布局阶段读。 */
@Composable
private fun StatusCapsuleText(
    text: String,
    color: Color,
    offsetPx: () -> Int,
    onMeasured: (Int) -> Unit,
) {
    Text(
        t(text),
        style = MaterialTheme.typography.bodySmall.copy(
            fontSize = 12.sp,
            letterSpacing = 0.sp,
        ),
        color = color,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier
            .offset { androidx.compose.ui.unit.IntOffset(x = offsetPx(), y = 0) }
            // 不受胶囊宽约束地测真实文字宽，溢出量才算得准。
            .wrapContentWidth(align = Alignment.Start, unbounded = true)
            .onSizeChanged { onMeasured(it.width) },
    )
}

/**
 * 关系选择：预设 chip + 「自定义」chip（青梅竹马、师徒、同事……）。
 * 已选值不在预设里时视为自定义并回显到输入框；创建/导入/资料页共用。
 */
@Composable
fun RelationshipPicker(selected: String, onSelect: (String) -> Unit) {
    var customMode by remember {
        mutableStateOf(selected.isNotBlank() && selected !in RELATIONSHIPS)
    }
    var customText by remember {
        mutableStateOf(if (selected !in RELATIONSHIPS) selected else "")
    }
    Column {
        Text(t("你们现在是什么关系？"), style = MaterialTheme.typography.labelMedium, color = Palette.Muted)
        Spacer(Modifier.height(8.dp))
        ChoiceChips(
            RELATIONSHIPS + t("自定义"),
            if (customMode) t("自定义") else selected,
        ) { choice ->
            if (choice == "自定义" || choice == t("自定义")) {
                customMode = true
                onSelect(customText)
            } else {
                customMode = false
                onSelect(choice)
            }
        }
        if (customMode) {
            LabeledField(
                t("自定义关系"), customText,
                { value ->
                    customText = value.take(16)
                    onSelect(customText)
                },
                t("比如：青梅竹马、师徒、同事"),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            t("关系决定一开始的亲近程度和分寸，之后会随相处慢慢变化。"),
            style = MaterialTheme.typography.bodySmall,
            color = Palette.Muted,
        )
    }
}

@Composable
fun CreateCharacterScreen(
    onBack: () -> Unit,
    onDone: (CharacterDetail) -> Unit,
    showMessage: (String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var age by remember { mutableStateOf("") }
    var summary by remember { mutableStateOf("") }
    var personality by remember { mutableStateOf("") }
    var habits by remember { mutableStateOf("") }
    var background by remember { mutableStateOf("") }
    var relationship by remember { mutableStateOf(t("陌生人")) }
    // 0.1.18：性别不默认女，未选提交时弹确认强制选。
    var gender by remember { mutableStateOf("") }
    var confirmGender by remember { mutableStateOf(false) }
    var metDate by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("long") }
    var modeSwitches by remember { mutableStateOf(defaultModeSwitches("long")) }
    // 记性性格档位：性格步可选五档，默认均衡。
    var memoryTier by remember { mutableStateOf("balanced") }
    var saving by remember { mutableStateOf(false) }
    var templates by remember { mutableStateOf<List<PluginTemplateInfo>>(emptyList()) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        templates = runCatching {
            Api.plugins().flatMap { it.personalityTemplates }
        }.getOrDefault(emptyList())
    }

    fun submitCreate(confirmedGender: String) {
        val ageInt = age.toIntOrNull() ?: return
        saving = true
        val description = buildString {
            if (personality.isNotBlank()) append(t("性格：")).append(personality.trim())
            if (habits.isNotBlank()) append("\n小习惯：").append(habits.trim())
            if (background.isNotBlank()) append("\n背景：").append(background.trim())
        }
        scope.launch {
            runCatching {
                Api.createCharacter(
                    name.trim(), ageInt, summary.trim(), description,
                    relationship.trim(), confirmedGender, metDate.trim(), mode, modeSwitches,
                    memoryTier,
                )
            }.onSuccess { onDone(it) }
                .onFailure { showMessage(friendlyError(it, t("创建失败。"))) }
            saving = false
        }
    }
    if (confirmGender) {
        GenderConfirmDialog(
            characterName = name.trim(),
            onSelect = { gender = it; confirmGender = false; submitCreate(it) },
            onDismiss = { confirmGender = false },
        )
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        item {
            ScreenHeader(t("自己捏一个角色"), t("像聊天一样告诉我这是谁"), onBack)
            if (templates.isNotEmpty()) {
                Text(
                    t("从性格模板开始（可选）"),
                    style = MaterialTheme.typography.labelMedium, color = Palette.Muted,
                )
                Spacer(Modifier.height(8.dp))
                ChoiceChips(templates.map { it.name }, "") { choice ->
                    templates.firstOrNull { it.name == choice }?.let { tpl ->
                        if (tpl.detail.isNotBlank()) summary = tpl.detail
                        if (tpl.description.isNotBlank()) personality = tpl.description
                        showMessage("已用「${tpl.name}」填好介绍和性格，可以再改。")
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            LabeledField(t("叫什么名字？"), name, { name = it }, t("名字"))
            AgeGenderRow(
                ageLabel = t("多大了？（必填，决定分寸）"),
                age = age,
                onAgeChange = { age = it },
                gender = gender,
                onGenderChange = { gender = it },
            )
            LabeledField(t("一句话介绍"), summary, { summary = it }, t("比如：花店老板，笑起来有酒窝"))
            LabeledField(
                t("是什么性格？"), personality, { personality = it },
                t("比如：清冷、嘴硬心软，熟了之后很粘人"),
                singleLine = false, minLines = 2,
            )
            Spacer(Modifier.height(10.dp))
            MemoryTierPicker(memoryTier) { memoryTier = it }
            Spacer(Modifier.height(10.dp))
            LabeledField(
                t("有什么小习惯？"), habits, { habits = it },
                t("比如：紧张时捏衣角，睡前要喝热牛奶"),
                singleLine = false, minLines = 2,
            )
            LabeledField(
                t("背景故事（可选）"), background, { background = it },
                t("写一段话就行，系统会自己拆解使用"),
                singleLine = false, minLines = 3,
            )
            Spacer(Modifier.height(10.dp))
            RelationshipPicker(relationship) { relationship = it }
            LabeledField(
                t("相识日期（可选）"), metDate, { metDate = it },
                t("比如：2025-06-01。恋人等关系可填你们相识那天；不填按今天算"),
            )
            Spacer(Modifier.height(10.dp))
            ModePicker(mode, modeSwitches, { m, sw -> mode = m; modeSwitches = sw })
            Spacer(Modifier.height(22.dp))
            Button(
                onClick = {
                    if (saving) return@Button
                    if (name.isBlank()) { showMessage(t("先起个名字。")); return@Button }
                    if (age.toIntOrNull() == null) {
                        showMessage(t("年龄要填，它决定分寸边界。")); return@Button
                    }
                    if (relationship.isBlank()) {
                        showMessage(t("选一下你们的关系，或者填一个自定义关系。")); return@Button
                    }
                    if (gender.isBlank()) { confirmGender = true; return@Button }
                    submitCreate(gender)
                },
                enabled = !saving,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
            ) { Text(if (saving) t("正在住进来…") else t("让角色住进来")) }
            Spacer(Modifier.height(32.dp))
        }
    }
}

@Composable
fun ImportCharacterScreen(
    onBack: () -> Unit,
    onDone: (CharacterDetail) -> Unit,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var card by remember { mutableStateOf<JSONObject?>(null) }
    var fileName by remember { mutableStateOf("") }
    var age by remember { mutableStateOf("") }
    var relationship by remember { mutableStateOf(t("陌生人")) }
    // 0.1.18：性别不默认女；卡/预览判出才预填，判不出导入时弹确认。
    var gender by remember { mutableStateOf("") }
    var confirmGender by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    // 0.1.0 导入确认页：预览（不落库）+ 卡内指令勾选（默认不勾）。
    var metDate by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<ImportPreview?>(null) }
    var useSystemPrompt by remember { mutableStateOf(false) }
    var phiPlacement by remember { mutableStateOf("theater_prompt") }
    var mode by remember { mutableStateOf("long") }
    var modeSwitches by remember { mutableStateOf(defaultModeSwitches("long")) }

    val picker = rememberSafeFilePicker(showMessage) { uri ->
        if (reading) return@rememberSafeFilePicker
        reading = true
        scope.launch {
            runCatching {
                val bytes = readUriBytesBounded(context, uri)
                // 解析放 IO 线程：大卡/PNG 解码不卡界面、不撑主线程。
                val parsed = withContext(Dispatchers.IO) { CardFile.parse(bytes) }
                fileName = uri.lastPathSegment?.substringAfterLast('/') ?: t("角色卡")
                parsed
            }.onSuccess { parsed ->
                card = parsed
                preview = null
                gender = CardFile.detectGender(parsed)
                useSystemPrompt = false
                phiPlacement = "theater_prompt"
                runCatching { Api.importPreview(parsed) }
                    .onSuccess {
                        preview = it
                        // 后端判出的性别优先；两边都判不出保持空，导入时确认。
                        if (it.gender.isNotBlank()) gender = it.gender
                    }
                    .onFailure {
                        showMessage(friendlyError(it, t("这张卡预览失败，换一张再试。")))
                    }
            }
                .onFailure {
                    showMessage(
                        friendlyError(it, t("角色卡解析失败，换一张再试。"))
                    )
                }
            reading = false
        }
    }

    fun pickCard() {
        if (reading || saving) return
        picker()
    }

    fun submitImport(confirmedGender: String) {
        val c = card ?: return
        val ageInt = age.toIntOrNull() ?: return
        saving = true
        scope.launch {
            runCatching {
                Api.importCharacter(
                    c, ageInt, relationship.trim(), confirmedGender,
                    useSystemPrompt, phiPlacement, metDate.trim(), mode, modeSwitches,
                )
            }.onSuccess { detail ->
                val n = detail.importedWorldEntries ?: 0
                showMessage(
                    if (n > 0) "住进来了，带了 $n 条世界书。开场白在小剧场里。"
                    else t("住进来了。开场白在小剧场里，日常从你第一句开始。")
                )
                onDone(detail)
            }.onFailure {
                showMessage(friendlyError(it, t("导入失败。")) + t("选好的卡还在，可以再试一次。"))
            }
            saving = false
        }
    }
    if (confirmGender) {
        GenderConfirmDialog(
            characterName = card?.let { CardFile.previewName(it) } ?: "",
            onSelect = { gender = it; confirmGender = false; submitImport(it) },
            onDismiss = { confirmGender = false },
        )
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        item {
            ScreenHeader(t("导入酒馆角色卡"), t("JSON 或 PNG 都可以，世界书会一起带进来"), onBack)
            PaperCard {
                if (card == null) {
                    Text(t("选一张角色卡"), style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        t("人设、示例对话和世界书都会带进来。卡里的开场白不会进日常聊天，会放进小剧场，之后在剧场选场景里就能演。日常聊天从你的第一句话开始。"),
                        style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = { pickCard() },
                        enabled = !reading && !saving,
                        colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                    ) { Text(if (reading) t("正在读这张卡…") else t("选择文件")) }
                } else {
                    val c = card!!
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Avatar(CardFile.previewName(c), "")
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(CardFile.previewName(c), style = MaterialTheme.typography.titleMedium)
                            val s = CardFile.previewSummary(c)
                            if (s.isNotBlank()) {
                                Text(s, style = MaterialTheme.typography.bodyMedium,
                                    color = Palette.Muted, maxLines = 2)
                            }
                            if (fileName.isNotBlank()) {
                                Text(fileName, style = MaterialTheme.typography.bodySmall,
                                    color = Palette.Muted)
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        t("开场白会放进小剧场，不会出现在日常聊天里。"),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                    TextButton(
                        onClick = { pickCard() },
                        enabled = !reading && !saving,
                    ) { Text(if (reading) t("正在读…") else t("换一张")) }
                }
            }
            if (card != null) {
                Spacer(Modifier.height(12.dp))
                ImportPreviewCard(
                    preview = preview,
                    useSystemPrompt = useSystemPrompt,
                    onUseSystemPrompt = { useSystemPrompt = it },
                    phiPlacement = phiPlacement,
                    onPhiPlacement = { phiPlacement = it },
                )
            }
            Spacer(Modifier.height(8.dp))
            AgeGenderRow(
                ageLabel = t("年龄（必填，你确认的才算）"),
                age = age,
                onAgeChange = { age = it },
                gender = gender,
                onGenderChange = { gender = it },
            )
            if (card != null && preview != null && gender.isBlank()) {
                Text(
                    t("这张卡没写明性别，点「确认导入」时会请你选，不会默认按「女」。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Danger,
                )
            }
            Spacer(Modifier.height(10.dp))
            RelationshipPicker(relationship) { relationship = it }
            LabeledField(
                t("相识日期（可选）"), metDate, { metDate = it },
                t("比如：2025-06-01。恋人等关系可填你们相识那天；不填按今天算"),
            )
            Spacer(Modifier.height(10.dp))
            ModePicker(mode, modeSwitches, { m, sw -> mode = m; modeSwitches = sw })
            Spacer(Modifier.height(22.dp))
            Button(
                onClick = {
                    if (saving || reading) return@Button
                    if (card == null) { showMessage(t("先选一张角色卡。")); return@Button }
                    if (age.toIntOrNull() == null) {
                        showMessage(t("年龄要填，它决定分寸边界。")); return@Button
                    }
                    if (relationship.isBlank()) {
                        showMessage(t("选一下你们的关系，或者填一个自定义关系。")); return@Button
                    }
                    if (gender.isBlank()) { confirmGender = true; return@Button }
                    submitImport(gender)
                },
                enabled = !saving,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
            ) { Text(if (saving) t("正在导入…") else t("确认导入")) }
            Spacer(Modifier.height(32.dp))
        }
    }
}


/** 导入确认卡（0.1.0）：落库前看清卡里有什么；卡内指令单独勾选，默认不生效。 */
@Composable
private fun ImportPreviewCard(
    preview: ImportPreview?,
    useSystemPrompt: Boolean,
    onUseSystemPrompt: (Boolean) -> Unit,
    phiPlacement: String,
    onPhiPlacement: (String) -> Unit,
) {
    PaperCard {
        Text(t("导入前确认"), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        if (preview == null) {
            Text(t("正在看这张卡里有什么…"), color = Palette.Muted,
                style = MaterialTheme.typography.bodyMedium)
            return@PaperCard
        }
        val lines = mutableListOf<String>()
        lines += t("设定约 ${preview.descriptionLen} 字")
        lines += if (preview.hasOpening) t("有开场白（进小剧场）") +
            if (preview.alternateGreetings > 0) t("，另有 ${preview.alternateGreetings} 个备选开场") else ""
            else t("没有开场白")
        lines += if (preview.worldEntries > 0) {
            t("世界书 ${preview.worldEntries} 条（日常 ${preview.worldDaily} · 剧场 ${preview.worldTheater}）")
        } else {
            t("这张卡没有世界书")
        }
        lines += t("正则 ${preview.regexRules} 条（只在剧场生效）")
        // 记性性格：卡里写了按卡的，没写显示均衡默认。
        lines += t("记性性格：") + t(com.tazai.app.data.memoryTierLabel(preview.memoryTier)) +
            if (preview.memoryTier == "balanced") t("（默认）") else ""
        // 状态栏识别结果写全（0.1.1 定版）。
        lines += when {
            preview.statusNote.isNotBlank() -> t("状态栏：${preview.statusNote}")
            preview.statusFields.isNotEmpty() ->
                t("状态栏：识别到卡自带字段（${preview.statusFields.joinToString("、")}），演出时用卡的")
            else -> t("状态栏：这张卡没有自带状态栏，演出时显示默认状态")
        }
        if (preview.hasTheaterLevelContent) {
            lines += t("这张卡含剧场级内容（判定依据 ${preview.theaterLevelEvidence} 处）")
            lines += t("世界书条目已按整卡判定标级：剧场级条目只在剧场注入、日常不注入，导入后可逐条改回")
            lines += t("分级只是标注；你自己导入的卡内容由你负责")
        }
        lines.forEach { line ->
            Text("· $line", style = MaterialTheme.typography.bodyMedium)
        }
        if (preview.openingPreview.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(t("开场白预览：${preview.openingPreview}"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted, maxLines = 3)
        }
        if (preview.systemPrompt.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            SwitchRow(
                title = t("启用卡内系统提示词"),
                hint = "卡作者写的指令（${preview.systemPrompt.length} 字），勾选后每次对话都会带上。默认不启用。",
                checked = useSystemPrompt, onChange = onUseSystemPrompt,
            )
            preview.systemPromptWarnings.forEach { w ->
                Text("⚠ " + t(w), color = Palette.Danger,
                    style = MaterialTheme.typography.bodySmall)
            }
            Text(preview.systemPrompt.take(300),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted, maxLines = 6)
        }
        if (preview.postHistory.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Text(
                t("卡内历史后指令放哪里（${preview.postHistory.length} 字）"),
                style = MaterialTheme.typography.bodyLarge,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                when (phiPlacement) {
                    "card_instruction" ->
                        t("按卡内指令每轮生效：日常聊天和剧场演出都会带上，影响力很强。")
                    "none" -> t("不启用：只存档原文，导入后可在角色资料页再决定。")
                    else ->
                        t("卡内历史后指令将填入剧场提示词（只在剧场生效）。") +
                            t("导入后可在角色资料页查看、修改或清空；已有内容时跳过不覆盖。")
                },
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                preview.postHistory.lines().filter { it.isNotBlank() }
                    .take(3).joinToString("\n"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                maxLines = 3,
            )
            Spacer(Modifier.height(8.dp))
            ChoiceChips(
                listOf("填入剧场提示词", "每轮生效", "不启用"),
                when (phiPlacement) {
                    "card_instruction" -> t("每轮生效")
                    "none" -> t("不启用")
                    else -> t("填入剧场提示词")
                },
            ) { label ->
                onPhiPlacement(
                    when (label) {
                        "每轮生效" -> "card_instruction"
                        "不启用" -> "none"
                        else -> "theater_prompt"
                    }
                )
            }
            preview.postHistoryWarnings.forEach { w ->
                Text("⚠ " + t(w), color = Palette.Danger,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(t("点「确认导入」才会写入；返回或换一张都不会落库。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
    }
}

@Composable
fun ScreenHeader(title: String, subtitle: String, onBack: (() -> Unit)?) {
    Spacer(Modifier.height(24.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            Text(
                "‹",
                style = MaterialTheme.typography.headlineMedium,
                color = Palette.Accent,
                // 返回箭头按固有宽占位、不断行，英文长标题挤不动它。
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.clickable { onBack() }.padding(end = 12.dp),
            )
        }
        // 标题列只占剩余宽：英文长标题单行自适应缩小（下限 19sp，
        // 仍放不下才省略），不再占两行把箭头顶偏；中文短标题原字号。
        Column(Modifier.weight(1f)) {
            SingleLineFitText(
                t(title),
                style = MaterialTheme.typography.headlineMedium,
                minFontSize = 19.sp,
                modifier = Modifier.fillMaxWidth(),
            )
            if (subtitle.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(
                    t(subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Muted,
                )
            }
        }
    }
    Spacer(Modifier.height(18.dp))
}
