package com.tazai.app.ui

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tazai.app.data.Api
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.DiaryItem
import com.tazai.app.data.RegexRule
import com.tazai.app.data.diaryDateLabel
import com.tazai.app.data.diaryIsToday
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
                    "查找：${rule.findRegex.ifBlank { t("（空）") }}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace, color = Palette.Muted,
                    maxLines = 3,
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    "替换：${rule.replaceString.ifBlank { t("（空）") }}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace, color = Palette.Muted,
                    maxLines = 3,
                )
                if (rule.level != "L0") {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "分寸 · ${levelLabel(rule.level)}",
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

/** 日记：她写给自己的话，一天一篇。 */
@Composable
fun DiaryScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    var diaries by remember(character.id) { mutableStateOf<List<DiaryItem>>(emptyList()) }
    var loading by remember(character.id) { mutableStateOf(true) }
    var writing by remember(character.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val today = remember {
        SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date())
    }
    val hasToday = diaries.any { diaryIsToday(it.createdAt, today) }

    suspend fun reload() {
        runCatching { Api.diaries(character.id) }
            .onSuccess { diaries = it }
            .onFailure { showMessage(friendlyError(it, t("日记加载失败。"))) }
        loading = false
    }

    LaunchedEffect(character.id) { reload() }

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            ScreenHeader(
                "${character.name}的日记",
                "${character.pronoun}写给自己的话，一天一篇",
                onBack,
            )
            Button(
                onClick = {
                    if (writing) return@Button
                    writing = true
                    scope.launch {
                        runCatching { Api.generateDiary(character.id) }
                            .onSuccess { result ->
                                if (result.created) {
                                    showMessage("${character.pronoun}写好了今天的日记。")
                                } else {
                                    showMessage(t("今天的日记已经写过了，就在下面。"))
                                }
                                reload()
                            }
                            .onFailure {
                                showMessage(friendlyError(it, t("日记没写成，再试一次。")))
                            }
                        writing = false
                    }
                },
                enabled = !writing,
                modifier = Modifier.fillMaxWidth().height(50.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
            ) { Text(if (writing) "${character.pronoun}在写…" else "写今天的日记") }
            if (hasToday && !loading) {
                Spacer(Modifier.height(8.dp))
                Text(
                    t("今天的日记已经写好了。"),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                )
            }
            Spacer(Modifier.height(8.dp))
            if (loading) LoadingRow(t("正在翻日记…"))
            else if (diaries.isEmpty()) {
                EmptyState(
                    t("还没有日记"),
                    "聊过之后点上面，让${character.pronoun}把今天的心情写下来。写过的日子会一篇篇留在这里。",
                )
            }
        }
        items(diaries, key = { it.id }) { diary ->
            PaperCard {
                Row {
                    Text(
                        diaryDateLabel(diary.createdAt),
                        style = MaterialTheme.typography.labelMedium, color = Palette.Accent,
                        modifier = Modifier.weight(1f),
                    )
                    if (diary.level != "L0") {
                        Text(
                            levelLabel(diary.level),
                            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    diary.content,
                    style = MaterialTheme.typography.bodyLarge.copy(
                        fontFamily = FontFamily.Serif, lineHeight = 27.sp,
                    ),
                )
            }
        }
        item { Spacer(Modifier.height(32.dp)) }
    }
}
