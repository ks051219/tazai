package com.tazai.app.ui

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.tazai.app.data.Api
import com.tazai.app.data.CharacterDetail
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.MemoryGroups
import com.tazai.app.data.MemoryItem
import com.tazai.app.data.WorldEntry
import com.tazai.app.data.addressTermInputValue
import com.tazai.app.data.characterModeLabel
import com.tazai.app.data.normalizeCharacterMode
import com.tazai.app.data.cleanCharacterSummary
import com.tazai.app.data.mergeOpenings
import com.tazai.app.data.openingUpdateFields
import com.tazai.app.data.pronounForGender
import com.tazai.app.data.normalizeLevel
import com.tazai.app.data.friendlyError
import com.tazai.app.data.levelLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun JournalScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    // 照设计稿手账详情只留关系卡+这周的生活+九宫格：去说话走聊天列表，
    // 心事走聊天顶栏信封，这两个回调保留签名兼容调用方，页面内不再用。
    @Suppress("UNUSED_PARAMETER") onOpenChat: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenWorld: () -> Unit,
    onOpenRegex: () -> Unit,
    onOpenDiary: () -> Unit,
    onOpenStatusFields: () -> Unit,
    onOpenAnniversaries: () -> Unit,
    onOpenTheater: () -> Unit,
    onOpenUnlock: () -> Unit,
    showMessage: (String) -> Unit,
    onOpenHeart: () -> Unit = {},
) {
    var detail by remember { mutableStateOf<CharacterDetail?>(null) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(character.id) {
        // 点进手账即已读：更新提示/红点消失；同时后台检查自动日记。
        launch { runCatching { Api.journalSeen(character.id) } }
        launch { runCatching { Api.diariesAutoCheck() } }
        // 0.1.0：后台预加载场景单，点进小剧场秒开。
        Api.prefetchTheaterScenes(character.id)
        runCatching { Api.character(character.id) }
            .onSuccess { detail = it }
            .onFailure { showMessage(friendlyError(it, t("手账加载失败。"))) }
        loading = false
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        item {
            ScreenHeader("${character.name}的手账", "", onBack)
            if (loading) {
                LoadingRow()
            } else {
                val d = detail
                // 模式开关决定手账露什么（0.1.18）：一次性剧情默认全关，
                // 这周的生活/共同小事与日记·记忆·纪念日格子按开关隐藏；
                // 只是不显示，数据不删，开关打开就恢复。
                // 详情没回先按角色模式预设，避免隐藏项先闪一下。
                val switches = d?.modeSwitches
                    ?: com.tazai.app.data.defaultModeSwitches(character.mode)
                val oneshot = com.tazai.app.data.normalizeCharacterMode(
                    d?.mode ?: character.mode
                ) == "oneshot"
                // 照设计稿：关系卡 → 这周的生活 → 九宫格九格。
                JournalRelationshipCard(character, d)
                if (switches.weeklyLine || switches.sharedMoments) {
                    LifeLineCard(
                        character, showMessage,
                        showWeekly = switches.weeklyLine,
                        showShared = switches.sharedMoments,
                    )
                }
                JournalGrid(
                    buildList {
                        if (switches.diary) add(
                            JournalGridEntry(
                                t("日记"), "${character.pronoun}写下的日子",
                                showDot = character.journalUpdate.contains("日记"),
                                onClick = onOpenDiary,
                            )
                        )
                        if (switches.memory) add(
                            JournalGridEntry(t("记忆"), t("记得与淡忘"), onClick = onOpenMemory)
                        )
                        add(JournalGridEntry(t("解锁"), t("关系的新事"), onClick = onOpenUnlock))
                        add(JournalGridEntry(
                            t("世界书"), "${character.pronoun}的设定集", onClick = onOpenWorld,
                        ))
                        if (!oneshot) add(
                            JournalGridEntry(
                                t("纪念日"), t("你们的日子"), onClick = onOpenAnniversaries,
                            )
                        )
                        add(JournalGridEntry(
                            t("小剧场"),
                            if ((d?.stage ?: character.stage) >= 2) {
                                t("一起演一个场景")
                            } else {
                                t("再亲近一点解锁")
                            },
                            onClick = onOpenTheater,
                        ))
                        add(
                            JournalGridEntry(
                                t("状态字段"), t("剧场状态栏"),
                                onClick = onOpenStatusFields,
                            )
                        )
                        add(JournalGridEntry(t("正则"), t("只在剧场生效"), onClick = onOpenRegex))
                        // 角色资料移出九宫格（改走聊天页右上角更多菜单），
                        // 这一格给心愿：心事/心愿与纪念物都在心事页。
                        add(
                            JournalGridEntry(
                                t("心愿"), t("心事与纪念"), onClick = onOpenHeart,
                            )
                        )
                    },
                )
                Spacer(Modifier.height(32.dp))
            }
        }
    }
}


/** 纪念日独立页面（0.0.18）：增删管理都在这里。 */
@Composable
fun AnniversaryScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        item {
            ScreenHeader(t("纪念日"), t("和") + character.name + t("一起记着"), onBack)
            AnniversaryCard(character, showMessage)
            Spacer(Modifier.height(32.dp))
        }
    }
}

/**
 * 纪念日（0.0.17）：相识天数自动算；可记几个每年同一天的日子，
 * 到了那天她聊天时会自然提一句。不做照片墙、不进设置页。
 */
@Composable
private fun AnniversaryCard(character: CharacterItem, showMessage: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var info by remember(character.id) {
        mutableStateOf<com.tazai.app.data.AnniversaryInfo?>(null)
    }
    var title by remember(character.id) { mutableStateOf("") }
    var month by remember(character.id) { mutableStateOf("") }
    var day by remember(character.id) { mutableStateOf("") }
    var busy by remember(character.id) { mutableStateOf(false) }

    fun reload() {
        scope.launch {
            runCatching { Api.anniversaries(character.id) }
                .onSuccess { info = it }
                .onFailure { showMessage(friendlyError(it, t("纪念日加载失败。"))) }
        }
    }
    LaunchedEffect(character.id) { reload() }

    PaperCard {
        val days = info?.daysTogether ?: character.daysTogether
        Text(
            if (days != null) t("相识第 $days 天") else t("你们的故事正在开始"),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            t("记下对你们特别的日子，到了那天，${character.pronoun}会自然地提一句。"),
            style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
        )
        info?.anniversaries?.forEach { a ->
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        a.title + if (a.isToday) t(" · 就是今天") else "",
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (a.isToday) Palette.Accent else Palette.Ink,
                    )
                    Text(
                        t("每年 ${a.dateLabel}"),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
                TextButton(
                    onClick = {
                        if (busy) return@TextButton
                        busy = true
                        scope.launch {
                            runCatching { Api.deleteAnniversary(a.id) }
                                .onSuccess { showMessage(t("这个日子删掉了。")); reload() }
                                .onFailure { showMessage(friendlyError(it, t("删除失败。"))) }
                            busy = false
                        }
                    },
                    enabled = !busy,
                ) { Text(t("删除"), color = Palette.Danger) }
            }
        }
        Spacer(Modifier.height(14.dp))
        LabeledField(t("日子名字"), title, { title = it }, t("比如：第一次见面"))
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f)) {
                LabeledField(
                    t("月"), month, { month = it.filter { ch -> ch.isDigit() }.take(2) },
                    "1-12", keyboardType = KeyboardType.Number,
                )
            }
            Column(Modifier.weight(1f)) {
                LabeledField(
                    t("日"), day, { day = it.filter { ch -> ch.isDigit() }.take(2) },
                    "1-31", keyboardType = KeyboardType.Number,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = {
                if (busy) return@OutlinedButton
                val m = month.toIntOrNull()
                val d = day.toIntOrNull()
                if (title.isBlank() || m == null || d == null) {
                    showMessage(t("名字、月、日都填一下。"))
                    return@OutlinedButton
                }
                busy = true
                scope.launch {
                    runCatching { Api.createAnniversary(character.id, title.trim(), m, d) }
                        .onSuccess {
                            title = ""; month = ""; day = ""
                            showMessage("记下了，到了那天${character.pronoun}会记得。")
                            reload()
                        }
                        .onFailure { showMessage(friendlyError(it, t("没记上，检查一下日期。"))) }
                    busy = false
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth().height(48.dp),
        ) { Text(if (busy) t("正在记…") else t("记下这个日子")) }
    }
}

@Composable
fun MemoryScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    var groups by remember { mutableStateOf<MemoryGroups?>(null) }
    var loading by remember { mutableStateOf(true) }
    var editing by remember { mutableStateOf<MemoryItem?>(null) }
    var deleting by remember { mutableStateOf<MemoryItem?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun reload() {
        runCatching { Api.memories(character.id) }
            .onSuccess { groups = it }
            .onFailure { showMessage(friendlyError(it, t("记忆加载失败。"))) }
        loading = false
    }
    LaunchedEffect(character.id) { reload() }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            ScreenHeader(
                "${character.name}的记忆",
                t("分四层放着：小事会慢慢淡，重要的事记得牢。点一条可以改或删。"),
                onBack,
            )
            if (loading) LoadingRow()
        }
        val g = groups
        if (!loading && g != null) {
            if (g.isEmpty) {
                item {
                    EmptyState(
                        t("还没记住什么"),
                        t("多聊聊，重要的事会被记下来，写进这里。"),
                    )
                }
            } else {
                // 四层都显示，空层留一句说明，不崩也不藏。
                memorySection(
                    t("快忘"),
                    t("刚发生的小事，还没定下来，过几天可能就散了。"),
                    g.quick, onEdit = { editing = it },
                )
                memorySection(
                    t("长期"),
                    t("重要的事，记得牢，不容易忘。"),
                    g.longTerm, onEdit = { editing = it },
                )
                memorySection(
                    t("淡忘"),
                    t("正在慢慢变淡，再提起可能会重新记牢。"),
                    g.fading, onEdit = { editing = it },
                )
                memorySection(
                    t("归档"),
                    t("已经淡出日常，不再主动想起，但还留在这里。"),
                    g.archived, onEdit = { editing = it },
                )
            }
        }
        item { Spacer(Modifier.height(32.dp)) }
    }

    editing?.let { item ->
        MemoryEditDialog(
            item = item,
            onDismiss = { editing = null },
            onDelete = { deleting = item; editing = null },
            onSave = { content, importance ->
                scope.launch {
                    runCatching { Api.updateMemory(item.id, content, importance) }
                        .onSuccess {
                            editing = null
                            showMessage(t("记好了，之后按这条来。"))
                            reload()
                        }
                        .onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                }
            },
        )
    }
    deleting?.let { item ->
        ConfirmDialog(
            title = "让${character.pronoun}忘掉这条？",
            text = "「${item.content}」删掉后${character.pronoun}就不再记得这件事，也不会在聊天里提起。不能恢复。",
            confirmLabel = t("忘掉它"),
            danger = true,
            onDismiss = { deleting = null },
            onConfirm = {
                scope.launch {
                    runCatching { Api.deleteMemory(item.id) }
                        .onSuccess {
                            deleting = null
                            showMessage(t("已经忘掉了。"))
                            reload()
                        }
                        .onFailure { showMessage(friendlyError(it, t("删除失败。"))) }
                }
            },
        )
    }
}

fun importanceLabel(importance: Float): String = when {
    importance >= 0.85f -> t("很重要")
    importance >= 0.6f -> t("重要")
    importance >= 0.35f -> t("一般")
    else -> t("小事")
}

/** 记忆纠正弹窗（0.1.0）：改内容 + 重要程度四档。 */
@Composable
private fun MemoryEditDialog(
    item: MemoryItem,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
    onSave: (String, Float) -> Unit,
) {
    var content by remember(item.id) { mutableStateOf(item.content) }
    var importance by remember(item.id) { mutableStateOf(item.importance) }
    ThemedDialog(
        title = t("改这条记忆"),
        onDismiss = onDismiss,
        content = {
            Column {
                LabeledField(t("内容"), content, { content = it }, singleLine = false, minLines = 2)
                Spacer(Modifier.height(10.dp))
                Text(t("重要程度"), style = MaterialTheme.typography.bodyLarge)
                Spacer(Modifier.height(6.dp))
                ChoiceChips(
                    listOf("小事", "一般", "重要", "很重要"),
                    importanceLabel(importance),
                ) { label ->
                    importance = when (label) {
                        "小事" -> 0.2f
                        "一般" -> 0.5f
                        "重要" -> 0.75f
                        else -> 0.95f
                    }
                }
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = onDelete) {
                    Text(t("让TA忘掉这条"), color = Palette.Danger)
                }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = t("保存"),
                onDismiss = onDismiss,
                onConfirm = { onSave(content.trim(), importance) },
                confirmEnabled = content.isNotBlank(),
            )
        },
    )
}

private fun androidx.compose.foundation.lazy.LazyListScope.memorySection(
    title: String,
    description: String,
    items: List<MemoryItem>,
    onEdit: (MemoryItem) -> Unit,
) {
    item {
        Column {
            SectionTitle(title)
            Text(
                t(description),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
        }
    }
    if (items.isEmpty()) {
        item {
            Text(
                t("这一层还空着。"),
                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    } else {
        items(items, key = { it.id }) { item ->
            PaperCard(onClick = { onEdit(item) }) {
                Text(item.content, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    t("重要程度 ${importanceLabel(item.importance)} · 点按可改/删"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
        }
    }
}

@Composable
fun WorldBookScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    var entries by remember { mutableStateOf<List<WorldEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var editing by remember { mutableStateOf<WorldEntry?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<WorldEntry?>(null) }
    var importing by remember { mutableStateOf(false) }
    var updatingLevelId by remember { mutableStateOf<Long?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    suspend fun reload() {
        runCatching { Api.worldEntries(character.id) }
            .onSuccess { entries = it }
            .onFailure { showMessage(friendlyError(it, t("世界书加载失败。"))) }
        loading = false
    }
    val bookPicker = rememberSafeFilePicker(showMessage) { uri ->
        if (importing) return@rememberSafeFilePicker
        importing = true
        scope.launch {
            runCatching {
                val text = readUriTextBounded(
                    context, uri,
                    tooLargeMessage = t("这个文件太大了（超过 20MB），不像一本世界书。请重新选一个。"),
                )
                val book = withContext(Dispatchers.IO) {
                    runCatching { JSONObject(text.trim().trimStart('\uFEFF')) }
                        .getOrElse {
                            throw IllegalArgumentException(
                                t("这个文件不是完整的世界书 JSON，请确认是酒馆世界书文件。")
                            )
                        }
                }
                Api.importWorldBook(character.id, book)
            }.onSuccess { (imported, skipped) ->
                showMessage(
                    "导入了 $imported 条世界书" +
                        if (skipped > 0) "，跳过 $skipped 条重复的。分级默认日常可见，可逐条改。" else "。分级默认日常可见，可逐条改。"
                )
                reload()
            }.onFailure {
                showMessage(friendlyError(it, t("世界书导入失败，请确认是酒馆世界书 JSON 文件。")))
            }
            importing = false
        }
    }

    LaunchedEffect(character.id) { reload() }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            ScreenHeader(
                "${character.name}的世界书",
                t("聊到关键词时，这段设定会自然带进来"),
                onBack,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { creating = true },
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(t("＋ 加一条")) }
                OutlinedButton(
                    onClick = {
                        if (!importing) bookPicker()
                    },
                    enabled = !importing,
                ) { Text(if (importing) t("导入中…") else t("导入酒馆世界书")) }
            }
            Spacer(Modifier.height(8.dp))
            if (loading) LoadingRow()
            else if (entries.isEmpty()) {
                EmptyState(
                    t("还没有世界书条目"),
                    t("比如关键词「雨夜」，写怕打雷、会躲进被子。聊到雨夜，画面就有了。"),
                )
            }
        }
        items(entries, key = { it.id }) { entry ->
            PaperCard(onClick = { editing = entry }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            entry.keywords.ifBlank { t("（无关键词）") },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            entry.content,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.Muted, maxLines = 3,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            t(
                                "分寸 · ${levelLabel(entry.level)}" +
                                    if (entry.enabled) "" else " · 已停用"
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = Palette.Accent,
                        )
                        Spacer(Modifier.height(6.dp))
                        // 分级直接在列表里改：日常 / 暧昧 / 只在剧场，点了立刻保存。
                        ChoiceChips(
                            listOf("日常", "暧昧", "只在剧场"),
                            levelLabel(entry.level),
                            enabled = updatingLevelId == null,
                        ) { label ->
                            val level = when (label) {
                                "暧昧" -> "L1"
                                "只在剧场" -> "L2"
                                else -> "L0"
                            }
                            if (level == normalizeLevel(entry.level)) {
                                return@ChoiceChips
                            }
                            updatingLevelId = entry.id
                            val previous = entries
                            entries = entries.map {
                                if (it.id == entry.id) it.copy(level = level) else it
                            }
                            scope.launch {
                                runCatching {
                                    Api.updateWorldEntry(
                                        entry.id,
                                        JSONObject()
                                            .put("keywords", entry.keywords)
                                            .put("content", entry.content)
                                            .put("level", level)
                                            .put("enabled", entry.enabled),
                                    )
                                }.onSuccess { updated ->
                                    entries = entries.map {
                                        if (it.id == updated.id) updated else it
                                    }
                                    showMessage("这条世界书改成「$label」了。")
                                }.onFailure {
                                    entries = previous
                                    showMessage(friendlyError(it, t("分寸没改成，再试一次。")))
                                }
                                updatingLevelId = null
                            }
                        }
                        if (updatingLevelId == entry.id) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                t("正在保存分寸…"),
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.Muted,
                            )
                        }
                    }
                    TextButton(onClick = { deleting = entry }) {
                        Text(t("删除"), color = Palette.Danger)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(32.dp)) }
    }

    if (creating || editing != null) {
        WorldEntryEditor(
            initial = editing,
            onDismiss = { creating = false; editing = null },
            onSave = { keywords, content, level, enabled, secondary, isConstant, probability, depth ->
                scope.launch {
                    val fields = JSONObject()
                        .put("keywords", keywords)
                        .put("content", content)
                        .put("level", level)
                        .put("enabled", enabled)
                        .put("secondary_keywords", secondary)
                        .put("is_constant", isConstant)
                        .put("probability", probability)
                        .put("depth", depth)
                    runCatching {
                        if (editing != null) Api.updateWorldEntry(editing!!.id, fields)
                        else Api.createWorldEntry(character.id, fields)
                    }.onSuccess {
                        creating = false; editing = null; reload()
                    }.onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                }
            },
        )
    }

    deleting?.let { entry ->
        ConfirmDialog(
            title = t("删掉这条世界书？"),
            text = "「${entry.keywords}」这条设定会被删除，之后就不会再被想起。",
            confirmLabel = t("删除"),
            danger = true,
            onDismiss = { deleting = null },
            onConfirm = {
                scope.launch {
                    runCatching { Api.deleteWorldEntry(entry.id) }
                        .onSuccess { deleting = null; reload() }
                        .onFailure { showMessage(friendlyError(it, t("删除失败。"))) }
                }
            },
        )
    }
}

@Composable
private fun WorldEntryEditor(
    initial: WorldEntry?,
    onDismiss: () -> Unit,
    onSave: (String, String, String, Boolean, String, Boolean, Double, Int) -> Unit,
) {
    var keywords by remember { mutableStateOf(initial?.keywords ?: "") }
    var content by remember { mutableStateOf(initial?.content ?: "") }
    var level by remember { mutableStateOf(normalizeLevel(initial?.level)) }
    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }
    var secondary by remember { mutableStateOf(initial?.secondaryKeywords ?: "") }
    var isConstant by remember { mutableStateOf(initial?.isConstant ?: false) }
    var probability by remember { mutableStateOf((initial?.probability ?: 100.0).toInt().toString()) }
    var depth by remember { mutableStateOf((initial?.depth ?: 4).toString()) }
    // 高级选项默认折叠（界面优化批）；已有非默认高级值时展开，免得看不见。
    var showAdvanced by remember {
        mutableStateOf(
            initial != null && (initial.secondaryKeywords.isNotBlank() ||
                initial.probability != 100.0 || initial.depth != 4)
        )
    }

    ThemedDialog(
        title = if (initial == null) t("加一条世界书") else t("编辑世界书"),
        onDismiss = onDismiss,
        content = {
            // 限高内部滚动，取消/保存固定在底部不随内容滚（界面优化批）。
            Column(
                Modifier.heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                LabeledField(t("关键词（逗号分隔）"), keywords, { keywords = it }, t("比如：雨夜,打雷"))
                LabeledField(
                    t("设定描述"), content, { content = it },
                    t("比如：怕打雷，会躲进被子只露眼睛"),
                    singleLine = false, minLines = 3,
                )
                Spacer(Modifier.height(8.dp))
                Text(t("分寸"), style = MaterialTheme.typography.labelMedium, color = Palette.Muted)
                Spacer(Modifier.height(8.dp))
                ChoiceChips(listOf("日常", "暧昧", "只在剧场"), levelLabel(level)) { label ->
                    level = when (label) {
                        "暧昧" -> "L1"
                        "只在剧场" -> "L2"
                        else -> "L0"
                    }
                }
                Spacer(Modifier.height(6.dp))
                // 说明只显示选中档一行。
                Text(
                    when (level) {
                        "L1" -> t("暧昧 · 跟随你们的关系")
                        "L2" -> t("只在剧场 · 日常聊天永远不会带进来")
                        else -> t("日常 · 随处可见")
                    },
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                Spacer(Modifier.height(10.dp))
                // 常驻与启用并排一行。
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            t("常驻"),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = isConstant, onCheckedChange = { isConstant = it })
                    }
                    Row(
                        Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            t("启用"),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                    }
                }
                Text(
                    t("常驻不用关键词，每轮都带上。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { showAdvanced = !showAdvanced }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        t("高级选项"),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.weight(1f),
                    )
                    Text(if (showAdvanced) t("收起") else t("展开"), color = Palette.Accent)
                }
                if (showAdvanced) {
                    LabeledField(
                        t("次级关键词（选填，逗号分隔）"), secondary,
                        { secondary = it }, t("主关键词和它都出现才触发"),
                    )
                    // 触发概率与深度并排一行。
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        LabeledField(
                            t("触发概率 %"), probability,
                            { probability = it.filter { c -> c.isDigit() } }, "100",
                            keyboardType = KeyboardType.Number,
                            modifier = Modifier.weight(1f),
                        )
                        LabeledField(
                            t("深度（0=不限）"), depth,
                            { depth = it.filter { c -> c.isDigit() } }, "4",
                            keyboardType = KeyboardType.Number,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        t("深度只看最近几条消息里有没有关键词。"),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = t("保存"),
                onDismiss = onDismiss,
                onConfirm = {
                    onSave(
                        keywords.trim(), content.trim(), level, enabled, secondary.trim(),
                        isConstant,
                        (probability.toDoubleOrNull() ?: 100.0).coerceIn(0.0, 100.0),
                        (depth.toIntOrNull() ?: 4).coerceIn(0, 50),
                    )
                },
                confirmEnabled = content.isNotBlank(),
            )
        },
    )
}

/**
 * 角色资料页（照设计稿五区折叠重排）：基本 / 相处方式 / TA 怎么叫你 /
 * 设定与开场 / 危险区，默认只展开「基本」，多区可同时展开，
 * 收起时摘要行报当前值；保存常驻底部。只重排界面，字段与保存逻辑不变。
 * 一次性剧情时称呼区隐藏填写、明示默认 {{user}}，原称呼值保留不丢。
 */
@Composable
fun ProfileScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    onDeleted: () -> Unit,
    onSaved: () -> Unit,
    showMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var detail by remember { mutableStateOf<CharacterDetail?>(null) }
    var name by remember { mutableStateOf("") }
    var age by remember { mutableStateOf("") }
    var summary by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var relationship by remember { mutableStateOf(t("陌生人")) }
    var gender by remember { mutableStateOf(character.gender) }
    var avatarPath by remember { mutableStateOf("") }
    var city by remember { mutableStateOf("") }
    var likes by remember { mutableStateOf("") }
    var voiceId by remember { mutableStateOf("") }
    var useSystemPrompt by remember { mutableStateOf(false) }
    var usePostHistory by remember { mutableStateOf(false) }
    var theaterPrompt by remember { mutableStateOf("") }
    var metDate by remember { mutableStateOf("") }
    // 0.1.4：手动称呼输入（自动称呼时为空）与开场白统一列表。
    var addressTermInput by remember { mutableStateOf("") }
    var addressTerms by remember { mutableStateOf(List(5) { "" }) }
    var openings by remember { mutableStateOf<List<String>>(emptyList()) }
    var openingsSaving by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(character.mode) }
    var modeSwitches by remember {
        mutableStateOf(com.tazai.app.data.defaultModeSwitches(character.mode))
    }
    var editingPrompt by remember { mutableStateOf<String?>(null) }
    var showDescription by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    // 五区折叠：默认只展开「基本」。
    var expandedSections by remember { mutableStateOf(setOf("basic")) }
    // 加载完成时的字段快照，与当前值比对得出「有修改，还没保存」。
    var savedSnapshot by remember { mutableStateOf<String?>(null) }

    fun snapshot(): String = listOf(
        name, age, summary, description, relationship, gender, avatarPath, city, likes, voiceId,
        useSystemPrompt.toString(), usePostHistory.toString(), theaterPrompt, metDate,
        addressTerms.joinToString(""), mode, modeSwitches.toString(),
    ).joinToString("")

    fun toggleSection(key: String) {
        expandedSections = if (key in expandedSections) {
            expandedSections - key
        } else {
            expandedSections + key
        }
    }

    LaunchedEffect(character.id) {
        runCatching { Api.character(character.id) }
            .onSuccess { d ->
                detail = d
                name = d.name
                age = d.age?.toString() ?: ""
                summary = d.summary
                description = d.description
                relationship = d.relationship
                gender = d.gender
                avatarPath = d.avatarPath
                city = d.city
                likes = d.likes
                voiceId = d.voiceId
                useSystemPrompt = d.useCardSystemPrompt
                usePostHistory = d.useCardPostHistory
                theaterPrompt = d.theaterPrompt
                metDate = if (d.metDateSet) d.metDate else ""
                // 自动称呼不回填输入框，只作占位提示，防误置手动标记。
                addressTermInput = addressTermInputValue(d)
                addressTerms = d.addressTermsByStage
                mode = d.mode
                modeSwitches = d.modeSwitches
                openings = mergeOpenings(d.theaterOpening, d.alternateGreetings)
                savedSnapshot = snapshot()
            }
            .onFailure { showMessage(friendlyError(it, t("资料加载失败。"))) }
    }

    var pickingAvatar by remember { mutableStateOf(false) }
    val avatarPicker = rememberSafeFilePicker(showMessage, IMAGE_PICKER_MIME_TYPES) { uri ->
        if (pickingAvatar) return@rememberSafeFilePicker
        pickingAvatar = true
        scope.launch {
            runCatching {
                val bytes = readUriBytesBounded(
                    context, uri,
                    tooLargeMessage = t("这张图太大了（超过 20MB），换一张小一点的。"),
                )
                withContext(Dispatchers.IO) {
                    // 只探尺寸不整图解码：选错文件（非图片）在这里拦下。
                    val bounds = android.graphics.BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                    }
                    android.graphics.BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.size, bounds
                    )
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                        throw IllegalArgumentException(t("这个文件不是图片，请选一张图片做头像。"))
                    }
                    val file = File(avatarDir(context.filesDir), "${character.id}.png")
                    file.writeBytes(bytes)
                    file.absolutePath
                }
            }.onSuccess { avatarPath = it; showMessage(t("头像换好了，保存后生效。")) }
                .onFailure { showMessage(friendlyError(it, t("头像读取失败。"))) }
            pickingAvatar = false
        }
    }

    fun saveProfile() {
        if (name.isBlank()) { showMessage(t("名字不能为空。")); return }
        if (relationship.isBlank()) {
            showMessage(t("选一下你们的关系，或者填一个自定义关系。"))
            return
        }
        saving = true
        val fields = JSONObject()
            .put("name", name.trim())
            .put("summary", summary.trim())
            .put("description", description.trim())
            .put("relationship", relationship.trim())
            .put("gender", gender)
            .put("avatar_path", avatarPath)
            .put("city", city.trim())
            .put("likes", likes.trim())
            .put("voice_id", voiceId.trim())
            .put("use_card_system_prompt", useSystemPrompt)
            .put("use_card_post_history", usePostHistory)
            .put("met_date", metDate.trim())
            .put("theater_prompt", theaterPrompt)
            // 一次性剧情只是隐藏填写，称呼原值照常提交，切回不丢。
            .put(
                "address_terms_by_stage",
                org.json.JSONArray(addressTerms.map { it.trim() }),
            )
            .put("mode", com.tazai.app.data.normalizeCharacterMode(mode))
            .put("mode_switches", modeSwitches.toJson())
        age.toIntOrNull()?.let { fields.put("age", it) }
        scope.launch {
            runCatching { Api.updateCharacter(character.id, fields) }
                .onSuccess {
                    savedSnapshot = snapshot()
                    showMessage(t("保存好了。"))
                    onSaved()
                }
                .onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
            saving = false
        }
    }

    val modeLabel = characterModeLabel(mode)
    val oneshot = normalizeCharacterMode(mode) == "oneshot"
    val meetDays = profileMeetDays(metDate, detail?.daysTogether)
    val dirty = detail != null && savedSnapshot != null && snapshot() != savedSnapshot

    Column(Modifier.fillMaxSize().imePadding()) {
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp)
        ) {
            item {
                ProfileHeader(modeLabel, onBack)
                if (detail == null) {
                    LoadingRow()
                } else {
                    ProfileIdentityCard(
                        name = name.ifBlank { character.name },
                        avatarPath = avatarPath,
                        relationship = relationship,
                        modeLabel = modeLabel,
                        daysTogether = meetDays,
                    )
                    Spacer(Modifier.height(12.dp))
                }
            }
            if (detail != null) {
                item {
                    ProfileSection(
                        icon = t("资"),
                        title = t("基本"),
                        summary = profileBasicSummary(name, age, gender, city),
                        expanded = "basic" in expandedSections,
                        onToggle = { toggleSection("basic") },
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Avatar(name.ifBlank { character.name }, avatarPath, size = 52)
                            Spacer(Modifier.width(14.dp))
                            OutlinedButton(
                                onClick = {
                                    if (!pickingAvatar) {
                                        avatarPicker()
                                    }
                                },
                                enabled = !pickingAvatar,
                            ) {
                                Text(if (pickingAvatar) t("读取中…") else t("换头像"))
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        LabeledField(t("名字"), name, { name = it })
                        AgeGenderRow(
                            ageLabel = t("年龄"),
                            age = age,
                            onAgeChange = { age = it },
                            gender = gender,
                            onGenderChange = { gender = it },
                        )
                        LabeledField(
                            t("一句话简介"), summary, { summary = it },
                            singleLine = false, minLines = 2,
                        )
                        LabeledField(
                            "${character.pronoun}所在的城市（可选）", city, { city = it },
                            "比如：杭州。填了${character.pronoun}会知道那边的天气",
                        )
                        LabeledField(
                            t("TA 喜欢什么（可选）"), likes, { likes = it },
                            t("比如：猫、茶、旧电影。用顿号分开，TA 会从喜好里自然带话题、轮换着聊，不会一直重复同一件"),
                        )
                        LabeledField(
                            t("TA 的音色 ID（可选）"), voiceId, { voiceId = it },
                            t("在语音服务商那里挑的音色 ID；空着用「TA 的声音」里的默认音色"),
                        )
                        LabeledField(
                            t("相识日期（可选）"), metDate, { metDate = it },
                            t("比如：2025-06-01"),
                        )
                        Text(
                            if (meetDays != null) {
                                t("现在显示相识第 $meetDays 天。清空则按建档日算。")
                            } else {
                                t("恋人等关系可填你们相识那天，清空按建档日算。")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.Muted,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                }
                item {
                    ProfileSection(
                        icon = t("伴"),
                        title = t("相处方式"),
                        summary = profileModeSummary(relationship, mode, modeSwitches),
                        expanded = "mode" in expandedSections,
                        onToggle = { toggleSection("mode") },
                    ) {
                        RelationshipPicker(relationship) { relationship = it }
                        Spacer(Modifier.height(14.dp))
                        ModePicker(
                            mode, modeSwitches,
                            { m, sw -> mode = m; modeSwitches = sw },
                            showSwitches = true,
                        )
                        Spacer(Modifier.height(14.dp))
                        // 记性性格出生时定档，资料页只读展示。
                        MemoryTierLine(detail?.memoryTier ?: character.memoryTier)
                    }
                    Spacer(Modifier.height(12.dp))
                }
                item {
                    ProfileSection(
                        icon = t("唤"),
                        title = t("TA 怎么叫你"),
                        summary = profileCallSummary(
                            mode, addressTerms,
                            detail?.addressTermsAuto ?: List(5) { t("你") },
                            detail?.stage ?: character.stage,
                        ),
                        expanded = "call" in expandedSections,
                        onToggle = { toggleSection("call") },
                    ) {
                        if (oneshot) {
                            ProfileOneshotCallNotice()
                        } else {
                            AddressTermsByStageField(
                                pronoun = pronounForGender(gender),
                                values = addressTerms,
                                autoValues = detail?.addressTermsAuto ?: List(5) { t("你") },
                                currentStage = detail?.stage ?: character.stage,
                                onChange = { addressTerms = it },
                                showTitle = false,
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }
                item {
                    ProfileSection(
                        icon = t("设"),
                        title = t("设定与开场"),
                        summary = profileSettingSummary(
                            description, theaterPrompt, openings.size,
                        ),
                        expanded = "setting" in expandedSections,
                        onToggle = { toggleSection("setting") },
                    ) {
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { showDescription = !showDescription }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                t("长设定"),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (description.isBlank()) {
                                    t("还没有长设定")
                                } else {
                                    t("共 ${description.trim().length} 字")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.Muted,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (showDescription) t("收起") else t("展开"),
                                color = Palette.Accent,
                            )
                        }
                        if (showDescription) {
                            LabeledField(
                                t("完整设定"), description, { description = it },
                                t("性格、经历、说话习惯……写在这里，日常和剧场都会带上。"),
                                singleLine = false, minLines = 6,
                            )
                        } else {
                            Text(
                                cleanCharacterSummary("", description).take(60)
                                    .ifBlank { t("还没有长设定。") },
                                style = MaterialTheme.typography.bodyMedium,
                                color = Palette.Muted,
                            )
                        }
                        val d = detail
                        if (d != null && (d.cardSystemPromptLen > 0 ||
                                d.cardPostHistoryLen > 0 ||
                                d.cardSystemPromptOriginal.isNotBlank() ||
                                d.cardPostHistoryOriginal.isNotBlank())
                        ) {
                            Spacer(Modifier.height(14.dp))
                            Text(
                                t("角色卡指令"),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            if (d.cardSystemPromptLen > 0 ||
                                d.cardSystemPromptOriginal.isNotBlank()
                            ) {
                                SwitchRow(
                                    title = t("启用卡内系统提示词"),
                                    hint = "导入时带进来的指令（${d.cardSystemPrompt.length} 字），关掉就不带。点下面可看全文、改、恢复原版。",
                                    checked = useSystemPrompt,
                                ) { useSystemPrompt = it }
                                TextButton(onClick = { editingPrompt = "system" }) {
                                    Text(t("查看/编辑系统提示词原文"))
                                }
                            }
                            if (d.cardPostHistoryLen > 0 ||
                                d.cardPostHistoryOriginal.isNotBlank()
                            ) {
                                SwitchRow(
                                    title = t("启用卡内历史后指令"),
                                    hint = "每轮对话最后追加（${d.cardPostHistory.length} 字），影响力很强。点下面可看全文、改、恢复原版。",
                                    checked = usePostHistory,
                                ) { usePostHistory = it }
                                TextButton(onClick = { editingPrompt = "post" }) {
                                    Text(t("查看/编辑历史后指令原文"))
                                }
                            }
                        }
                        TheaterPromptField(
                            value = theaterPrompt,
                            sourceLabel = theaterPromptSourceLabel(
                                theaterPrompt, detail?.cardPostHistoryOriginal ?: "",
                            ),
                            onChange = { theaterPrompt = it },
                        )
                        OpeningsSection(
                            openings = openings,
                            saving = openingsSaving,
                            onSave = { newOpenings, done ->
                                if (openingsSaving) {
                                    done(false)
                                } else {
                                    openingsSaving = true
                                    scope.launch {
                                        runCatching {
                                            Api.updateCharacter(
                                                character.id,
                                                openingUpdateFields(newOpenings),
                                            )
                                        }.onSuccess { updated ->
                                            // 以后端返回为准（删主开场后备选顶上的结果也在里面）；
                                            // 不动称呼输入框，用户未保存的手动称呼不被冲掉。
                                            detail = updated
                                            openings = mergeOpenings(
                                                updated.theaterOpening,
                                                updated.alternateGreetings,
                                            )
                                            showMessage(t("开场白保存好了。"))
                                            done(true)
                                        }.onFailure {
                                            showMessage(
                                                friendlyError(it, t("开场白保存失败。"))
                                            )
                                            done(false)
                                        }
                                        openingsSaving = false
                                    }
                                }
                            },
                        )
                        LayersSection(character.id, showMessage)
                    }
                    Spacer(Modifier.height(12.dp))
                }
                item {
                    ProfileSection(
                        icon = t("危"),
                        title = t("危险区"),
                        summary = t("重置经历 / 删除角色 · 默认收起"),
                        expanded = "danger" in expandedSections,
                        onToggle = { toggleSection("danger") },
                        danger = true,
                    ) {
                        Text(
                            t("重置后${name.ifBlank { character.name }}像刚住进来一样：") +
                                t("设定还在，经历清零。删除则连设定一起没了。"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = Palette.Muted,
                        )
                        Spacer(Modifier.height(12.dp))
                        ResetCharacterSection(
                            character = character,
                            onReset = { onSaved() },
                            showMessage = showMessage,
                            embedded = true,
                        )
                        Spacer(Modifier.height(6.dp))
                        TextButton(
                            onClick = { confirmDelete = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                t("删除角色"),
                                color = Palette.Danger,
                                textDecoration = TextDecoration.Underline,
                            )
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                }
            }
        }
        ProfileSaveBar(
            dirty = dirty,
            saving = saving,
            enabled = detail != null,
            onSave = { saveProfile() },
        )
    }

    val editing = editingPrompt
    val d0 = detail
    if (editing != null && d0 != null) {
        CardPromptEditor(
            title = if (editing == "system") t("卡内系统提示词") else t("卡内历史后指令"),
            initial = if (editing == "system") d0.cardSystemPrompt else d0.cardPostHistory,
            original = if (editing == "system") {
                d0.cardSystemPromptOriginal
            } else {
                d0.cardPostHistoryOriginal
            },
            onDismiss = { editingPrompt = null },
            onSave = { text ->
                scope.launch {
                    val field = if (editing == "system") {
                        "card_system_prompt"
                    } else {
                        "card_post_history"
                    }
                    runCatching {
                        Api.updateCharacter(character.id, JSONObject().put(field, text))
                    }.onSuccess {
                        detail = it
                        editingPrompt = null
                        showMessage(t("改好了，之后对话用你改的版本。"))
                    }.onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                }
            },
        )
    }

    if (confirmDelete) {
        ConfirmDialog(
            title = "让${character.name}离开？",
            text = "${character.name}的聊天、记忆、世界书都会一起删除，不能恢复。",
            confirmLabel = t("删除"),
            danger = true,
            onDismiss = { confirmDelete = false },
            onConfirm = {
                scope.launch {
                    runCatching { Api.deleteCharacter(character.id) }
                        .onSuccess { confirmDelete = false; onDeleted() }
                        .onFailure { showMessage(friendlyError(it, t("删除失败。"))) }
                }
            },
        )
    }
}


/** 卡内指令查看/编辑（0.1.1）：看全文、改、恢复卡内原版。 */
@Composable
private fun CardPromptEditor(
    title: String,
    initial: String,
    original: String,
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
                    if (text == original) t("这是卡内原版。可以直接改，改完保存后对话用你的版本。")
                    else t("已改过（与卡内原版不同）。可以继续改，或恢复原版。"),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth().height(260.dp),
                    minLines = 8,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                    colors = themedFieldColors(),
                )
                if (original.isNotBlank() && text != original) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { text = original }) {
                        Text(t("恢复卡内原版"))
                    }
                }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = t("保存"),
                onDismiss = onDismiss,
                onConfirm = { onSave(text) },
            )
        },
    )
}
