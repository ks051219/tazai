package com.tazai.app.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tazai.app.data.Api
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.DiaryItem
import com.tazai.app.data.RegexRule
import com.tazai.app.data.diaryDateLabel
import com.tazai.app.data.diaryIsToday
import com.tazai.app.data.diaryMoodFromContent
import com.tazai.app.data.extractRegexScripts
import com.tazai.app.data.friendlyError
import com.tazai.app.data.levelLabel
import com.tazai.app.data.regexImportMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 正则与状态栏：酒馆正则规则的管理页。
 * 规则仅在小剧场演出时生效（产出状态栏等）；日常聊天里出现的状态栏会被自动剥离。
 */
@Composable
fun RegexRulesScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    var rules by remember(character.id) { mutableStateOf<List<RegexRule>>(emptyList()) }
    var loading by remember(character.id) { mutableStateOf(true) }
    var editing by remember(character.id) { mutableStateOf<RegexRule?>(null) }
    var creating by remember(character.id) { mutableStateOf(false) }
    var deleting by remember(character.id) { mutableStateOf<RegexRule?>(null) }
    var importing by remember(character.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    suspend fun reload() {
        runCatching { Api.regexRules(character.id) }
            .onSuccess { rules = it }
            .onFailure { showMessage(friendlyError(it, t("正则规则加载失败。"))) }
        loading = false
    }

    val filePicker = rememberSafeFilePicker(showMessage) { uri ->
        if (importing) return@rememberSafeFilePicker
        importing = true
        scope.launch {
            runCatching {
                val text = readUriTextBounded(
                    context, uri,
                    tooLargeMessage = t("这个文件太大了（超过 20MB），不像正则规则文件。请重新选一个。"),
                )
                val scripts = withContext(Dispatchers.IO) { extractRegexScripts(text) }
                    ?: throw IllegalArgumentException(
                        t("这个文件里没找到正则规则。可以选规则数组 JSON、含 regex_scripts 的文件，或整张酒馆卡。")
                    )
                Api.importRegexRules(character.id, scripts)
            }.onSuccess { (imported, skipped, unsupported) ->
                showMessage(regexImportMessage(imported, skipped, unsupported))
                reload()
            }.onFailure {
                showMessage(friendlyError(it, t("导入失败，请确认是酒馆正则 JSON 文件。")))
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
                t("正则与状态栏"),
                "${character.name}的酒馆正则规则",
                onBack,
            )
            PaperCard {
                Text(
                    t("规则只在小剧场演出时生效：把演出文本里的标记换成状态栏等内容，状态会显示在演出页顶部。日常聊天永远不跑这些规则，日常里出现的状态栏会被自动剥离，不会打扰你们说话。"),
                    style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                )
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { creating = true },
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                ) { Text(t("＋ 加一条")) }
                OutlinedButton(
                    onClick = {
                        if (!importing) filePicker()
                    },
                    enabled = !importing,
                ) { Text(if (importing) t("导入中…") else t("导入 JSON")) }
            }
            Spacer(Modifier.height(8.dp))
            if (loading) LoadingRow()
            else if (rules.isEmpty()) {
                EmptyState(
                    t("还没有正则规则"),
                    t("可以导入酒馆卡里的 regex_scripts，或手动加一条简单的查找替换。"),
                )
            }
        }
        items(rules, key = { it.id }) { rule ->
            PaperCard {
                Text(
                    rule.name.ifBlank { t("未命名规则") },
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    t("查找：${rule.findRegex.ifBlank { t("（空）") }}"),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace, color = Palette.Muted,
                    maxLines = 3,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    t("替换：${rule.replaceString.ifBlank { t("（空）") }}"),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace, color = Palette.Muted,
                    maxLines = 3,
                )
                if (rule.level != "L0") {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        t("分寸 · ${levelLabel(rule.level)}"),
                        style = MaterialTheme.typography.bodySmall, color = Palette.Accent,
                    )
                }
                SwitchRow(
                    title = t("启用这条"),
                    hint = if (rule.enabled) t("演出时会跑这条规则。") else t("停用中，演出时跳过。"),
                    checked = rule.enabled,
                ) { enabled ->
                    scope.launch {
                        runCatching {
                            Api.updateRegexRule(
                                rule.id, JSONObject().put("enabled", enabled)
                            )
                        }.onSuccess { updated ->
                            rules = rules.map { if (it.id == updated.id) updated else it }
                        }.onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { editing = rule }) { Text(t("编辑")) }
                    TextButton(onClick = { deleting = rule }) {
                        Text(t("删除"), color = Palette.Danger)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(32.dp)) }
    }

    if (creating || editing != null) {
        RegexRuleEditor(
            initial = editing,
            onDismiss = { creating = false; editing = null },
            onSave = { name, find, replace, enabled ->
                scope.launch {
                    val fields = JSONObject()
                        .put("name", name)
                        .put("find_regex", find)
                        .put("replace_string", replace)
                        .put("enabled", enabled)
                    runCatching {
                        if (editing != null) Api.updateRegexRule(editing!!.id, fields)
                        else Api.createRegexRule(character.id, fields)
                    }.onSuccess {
                        creating = false; editing = null; reload()
                    }.onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                }
            },
        )
    }

    deleting?.let { rule ->
        ConfirmDialog(
            title = t("删掉这条规则？"),
            text = "「${rule.name.ifBlank { t("未命名规则") }}」会被删除，之后演出就不再跑它。",
            confirmLabel = t("删除"),
            danger = true,
            onDismiss = { deleting = null },
            onConfirm = {
                scope.launch {
                    runCatching { Api.deleteRegexRule(rule.id) }
                        .onSuccess { deleting = null; reload() }
                        .onFailure { showMessage(friendlyError(it, t("删除失败。"))) }
                }
            },
        )
    }
}

@Composable
private fun RegexRuleEditor(
    initial: RegexRule?,
    onDismiss: () -> Unit,
    onSave: (name: String, find: String, replace: String, enabled: Boolean) -> Unit,
) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var find by remember { mutableStateOf(initial?.findRegex ?: "") }
    var replace by remember { mutableStateOf(initial?.replaceString ?: "") }
    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }

    ThemedDialog(
        title = if (initial == null) t("加一条正则规则") else t("编辑正则规则"),
        onDismiss = onDismiss,
        content = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LabeledField(t("名称"), name, { name = it }, t("比如：状态栏"))
                LabeledField(
                    t("查找（正则）"), find, { find = it },
                    t("比如：<status>(.*?)</status>"),
                    singleLine = false, minLines = 2,
                )
                LabeledField(
                    t("替换为"), replace, { replace = it },
                    "比如：$1",
                    singleLine = false, minLines = 2,
                )
                Text(
                    t("只在小剧场演出时生效。复杂的酒馆规则建议直接导入 JSON，这里适合改小地方。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
                SwitchRow(t("启用这条"), "", enabled) { enabled = it }
            }
        },
        buttons = {
            DialogButtons(
                confirmLabel = t("保存"),
                onDismiss = onDismiss,
                onConfirm = { onSave(name.trim(), find.trim(), replace, enabled) },
                confirmEnabled = find.isNotBlank(),
            )
        },
    )
}

/**
 * 日记（照设计稿翻书）：一页一篇，左右滑或点两边箭头翻页，
 * 页角是日期与当天心情，底部页码点可跳页；「写今天」是右上角
 * 小胶囊（暖纸描边），不再是整宽大按钮。空态保留。
 * 心情：今天那页用角色现有心情（emotion_text），往日只认正文里
 * 明确写出的情绪词（diaryMoodFromContent），没有就省略不编造。
 */
@Composable
fun DiaryScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    var diaries by remember(character.id) { mutableStateOf<List<DiaryItem>>(emptyList()) }
    var loading by remember(character.id) { mutableStateOf(true) }
    var writing by remember(character.id) { mutableStateOf(false) }
    var todayEmotion by remember(character.id) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val today = remember {
        SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
    }
    val hasToday = diaries.any { diaryIsToday(it.createdAt, today) }
    // 翻书顺序：旧的在前、新的在后，打开先停在最新一页。
    val pages = remember(diaries) { diaries.sortedBy { it.createdAt } }
    val pager = rememberPagerState(pageCount = { pages.size })

    suspend fun reload() {
        runCatching { Api.diaries(character.id) }
            .onSuccess { diaries = it }
            .onFailure { showMessage(friendlyError(it, t("日记加载失败。"))) }
        loading = false
    }

    LaunchedEffect(character.id) {
        launch {
            runCatching { Api.character(character.id) }
                .onSuccess { todayEmotion = it.emotionText }
        }
        reload()
    }
    // 首次打开、以及写完今天（页数变多）后，翻到最新一页。
    LaunchedEffect(pages.size, loading) {
        if (!loading && pages.isNotEmpty()) {
            pager.scrollToPage(pages.lastIndex)
        }
    }

    fun goPage(index: Int) {
        if (pages.isEmpty()) return
        scope.launch {
            pager.animateScrollToPage(index.coerceIn(0, pages.lastIndex))
        }
    }

    fun writeToday() {
        if (writing) return
        if (hasToday) {
            // 今天已写：直接翻到今天那页，不重复调生成。
            showMessage(t("今天的日记已经写好了。"))
            goPage(pages.indexOfLast { diaryIsToday(it.createdAt, today) })
            return
        }
        writing = true
        scope.launch {
            runCatching { Api.generateDiary(character.id) }
                .onSuccess { result ->
                    if (result.created) {
                        showMessage("${character.pronoun}写好了今天的日记。")
                    } else {
                        showMessage(t("今天的日记已经写好了。"))
                    }
                    reload()
                }
                .onFailure {
                    showMessage(friendlyError(it, t("日记没写成，再试一次。")))
                }
            writing = false
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(24.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "‹",
                style = MaterialTheme.typography.headlineMedium,
                color = Palette.Accent,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.clickable { onBack() }.padding(end = 12.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    t("${character.name}的日记"),
                    style = MaterialTheme.typography.headlineMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    t("${character.pronoun}写给自己的话，一天一篇"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            DiaryWriteCapsule(
                label = when {
                    writing -> "${character.pronoun}在写…"
                    hasToday -> t("今天已写")
                    else -> t("写今天")
                },
                enabled = !writing,
                onClick = ::writeToday,
            )
        }
        Spacer(Modifier.height(18.dp))
        when {
            loading -> LoadingRow(t("正在翻日记…"))
            pages.isEmpty() -> EmptyState(
                t("还没有日记"),
                "聊过之后点右上角「写今天」，让${character.pronoun}把今天的心情" +
                    "写下来。写过的日子会一篇篇留在这里。",
            )
            else -> {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    HorizontalPager(
                        state = pager,
                        pageSpacing = 12.dp,
                        modifier = Modifier.fillMaxSize()
                            .padding(horizontal = 36.dp),
                    ) { index ->
                        val diary = pages[index]
                        val mood = if (diaryIsToday(diary.createdAt, today) &&
                            todayEmotion.isNotBlank()
                        ) {
                            todayEmotion
                        } else {
                            diaryMoodFromContent(diary.content)
                        }
                        DiaryPage(
                            diary = diary,
                            mood = mood,
                            page = index + 1,
                            total = pages.size,
                        )
                    }
                    DiaryArrow(
                        glyph = "‹",
                        enabled = pager.currentPage > 0,
                        modifier = Modifier.align(Alignment.CenterStart),
                    ) { goPage(pager.currentPage - 1) }
                    DiaryArrow(
                        glyph = "›",
                        enabled = pager.currentPage < pages.lastIndex,
                        modifier = Modifier.align(Alignment.CenterEnd),
                    ) { goPage(pager.currentPage + 1) }
                }
                Spacer(Modifier.height(14.dp))
                DiaryPageDots(
                    total = pages.size,
                    current = pager.currentPage,
                    onJump = ::goPage,
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/** 右上角小胶囊：暖纸底 + 描边，不用整宽大按钮/蓝色。 */
@Composable
private fun DiaryWriteCapsule(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(Palette.Card)
            .border(1.dp, Palette.FieldBorder, RoundedCornerShape(50))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            t(label),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) Palette.Accent else Palette.Muted,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/** 日记一页：页角日期+心情，正文可上下滚，右下角页码。 */
@Composable
private fun DiaryPage(diary: DiaryItem, mood: String, page: Int, total: Int) {
    val shape = RoundedCornerShape(Palette.cornerRadius.dp)
    Column(
        Modifier.fillMaxSize()
            .clip(shape)
            .background(Palette.Card)
            .border(1.dp, Palette.Line, shape)
            .padding(20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                t(diaryDateLabel(diary.createdAt)),
                style = MaterialTheme.typography.labelMedium,
                color = Palette.Accent,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (mood.isNotBlank()) {
                Text(
                    t("心情 · $mood"),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                    maxLines = 1,
                )
            }
            if (diary.level != "L0") {
                Spacer(Modifier.width(8.dp))
                Text(
                    t(levelLabel(diary.level)),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            diary.content,
            style = MaterialTheme.typography.bodyLarge.copy(
                fontFamily = FontFamily.Serif, lineHeight = 27.sp,
            ),
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
        )
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            Text(
                "$page / $total",
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
            )
        }
    }
}

/** 页两边的翻页箭头：到头变灰不可点。 */
@Composable
private fun DiaryArrow(
    glyph: String,
    enabled: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(Palette.Card)
            .border(1.dp, Palette.Line, CircleShape)
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            glyph,
            style = MaterialTheme.typography.titleLarge,
            color = if (enabled) Palette.Accent else Palette.Line,
        )
    }
}

/** 底部页码点：点哪个跳哪页；页多时可左右滑着找。 */
@Composable
private fun DiaryPageDots(total: Int, current: Int, onJump: (Int) -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(total) { index ->
                Box(
                    Modifier.size(20.dp).clickable { onJump(index) },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(if (index == current) 10.dp else 7.dp)
                            .clip(CircleShape)
                            .background(
                                if (index == current) Palette.Accent else Palette.Line
                            ),
                    )
                }
            }
        }
    }
}
