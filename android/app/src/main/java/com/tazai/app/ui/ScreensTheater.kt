package com.tazai.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import android.content.Context
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tazai.app.data.Api
import com.tazai.app.data.TheaterSegment
import com.tazai.app.data.TheaterSegmentKind
import com.tazai.app.data.splitTheaterParagraph
import com.tazai.app.data.ApiException
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.StatusField
import com.tazai.app.data.TheaterActiveSession
import com.tazai.app.data.TheaterGreeting
import com.tazai.app.data.TheaterPersona
import com.tazai.app.data.TheaterScene
import com.tazai.app.data.TheaterStart
import com.tazai.app.data.chineseErrorText
import com.tazai.app.data.greetingPreviewText
import com.tazai.app.data.friendlyError
import com.tazai.app.data.levelLabel
import com.tazai.app.data.mergeOpenings
import com.tazai.app.data.openingUpdateFields
import com.tazai.app.data.removeOpening
import com.tazai.app.data.replaceOpening
import com.tazai.app.data.parseStatusNumeric
import com.tazai.app.data.timeSeparatorLabel
import kotlinx.coroutines.launch

/** 演出中的一行：role 为 "user"（你的台词/动作）或 "assistant"（旁白与台词）。
 *  id 必须稳定唯一，LazyColumn 靠它做 key，重复/漂移会闪退或串行。 */
private data class TheaterLine(
    val id: Long,
    val role: String,
    val content: String,
    val atMillis: Long = System.currentTimeMillis(),
)

/** 演出配色（0.1.1）：深茶墨 / 暖纸可切换，记住选择。 */
private data class TheaterPalette(
    val bg: Color,
    val card: Color,
    val text: Color,
    val narration: Color,
    // 发送键禁用态（B批）：两套配色都显式给色，不走浅色 scheme 派生隐形。
    val sendDisabledContainer: Color,
    val sendDisabledContent: Color,
)

private val TheaterDarkPalette = TheaterPalette(
    bg = Palette.TheaterBg,
    card = Palette.TheaterCard,
    text = Palette.TheaterText,
    narration = Color(0xFFB3A08A),
    sendDisabledContainer = Color(0xFF4A3B2C),
    sendDisabledContent = Color(0xFFD8C4A8),
)

private val TheaterWarmPalette = TheaterPalette(
    bg = Color(0xFFF3E9D7),
    card = Color(0xFFFBF4E6),
    text = Color(0xFF3D2F22),
    narration = Color(0xFF8A7458),
    sendDisabledContainer = Color(0xFFD9C6A8),
    sendDisabledContent = Color(0xFF6B5638),
)

/**
 * 小剧场：先选幕（预设幕 + 自定义幕），再进入全屏深色演出页。
 * 结束演出后显示余韵，确认后经 onBack 回到日常聊天。
 */
@Composable
fun TheaterScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    showMessage: (String) -> Unit,
) {
    var scenes by remember(character.id) { mutableStateOf<List<TheaterScene>>(emptyList()) }
    var personas by remember(character.id) { mutableStateOf<List<TheaterPersona>>(emptyList()) }
    var greetings by remember(character.id) { mutableStateOf<List<TheaterGreeting>>(emptyList()) }
    var activeSession by remember(character.id) { mutableStateOf<TheaterActiveSession?>(null) }
    var selectedPersonaId by remember(character.id) { mutableStateOf(0L) }
    var newPersonaName by remember(character.id) { mutableStateOf("") }
    var newPersonaDesc by remember(character.id) { mutableStateOf("") }
    var greetingIndex by remember(character.id) { mutableStateOf(0) }
    var hiddenPresetCount by remember(character.id) { mutableStateOf(0) }
    var sceneToDelete by remember(character.id) { mutableStateOf<TheaterScene?>(null) }
    // 选幕页开场编辑/删除（0.1.7）：全文从资料详情取，保存后刷新幕单。
    var openingsFull by remember(character.id) { mutableStateOf<List<String>>(emptyList()) }
    var editingGreeting by remember(character.id) { mutableStateOf<Int?>(null) }
    var deletingGreeting by remember(character.id) { mutableStateOf<Int?>(null) }
    var greetingSaving by remember(character.id) { mutableStateOf(false) }
    var loadingScenes by remember(character.id) { mutableStateOf(true) }
    var theaterLevelAvailable by remember(character.id) { mutableStateOf(false) }
    var starting by remember(character.id) { mutableStateOf(false) }
    var session by remember(character.id) { mutableStateOf<TheaterStart?>(null) }
    val lines = remember(character.id) { mutableStateListOf<TheaterLine>() }
    var choices by remember(character.id) { mutableStateOf<List<String>>(emptyList()) }
    var statusFields by remember(character.id) { mutableStateOf<List<StatusField>>(emptyList()) }
    var statusExpanded by remember(character.id) { mutableStateOf(false) }
    var input by remember(character.id) { mutableStateOf("") }
    var sending by remember(character.id) { mutableStateOf(false) }
    var ending by remember(character.id) { mutableStateOf(false) }
    var afterglow by remember(character.id) { mutableStateOf<String?>(null) }
    // 上一句没接上时的原文和台词行 id：输入/选项保留，可一键重试且不重复台词。
    var failedText by remember(character.id) { mutableStateOf<String?>(null) }
    var failedLineId by remember(character.id) { mutableStateOf<Long?>(null) }

    // 自定义幕表单
    var customTitle by remember(character.id) { mutableStateOf("") }
    var customPrompt by remember(character.id) { mutableStateOf("") }
    var customLevel by remember(character.id) { mutableStateOf("日常") }
    // 预设幕默认折叠：卡片开场和自己写的一幕优先，预设只是备选。
    var presetsExpanded by remember(character.id) { mutableStateOf(false) }
    // 结束确认（0.0.18）：防误触，点「结束演出」先问一句，默认继续演。
    var confirmEnd by remember(character.id) { mutableStateOf(false) }
    // 0.1.1 暖纸/深茶墨切换：本机记住选择。
    val context = LocalContext.current
    var warmPaper by remember {
        mutableStateOf(
            context.getSharedPreferences("tazai_ui", Context.MODE_PRIVATE)
                .getBoolean("theater_warm_paper", false)
        )
    }
    // 0.1.1 选幕先跳转演出页再加载：pending 为占位幕，加载态在演出页内显示。
    var stageLoading by remember(character.id) { mutableStateOf(false) }
    var pendingStage by remember(character.id) { mutableStateOf<TheaterStart?>(null) }
    var startCancelled by remember(character.id) { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    LaunchedEffect(character.id) {
        // 0.1.0：先用预加载缓存秒开选幕页，再后台刷新最新幕单。
        Api.cachedTheaterScenes(character.id)?.let { cached ->
            scenes = cached.scenes
            hiddenPresetCount = cached.hiddenPresetCount
            personas = cached.personas
            greetings = cached.greetings
            activeSession = cached.activeSession
            theaterLevelAvailable = cached.theaterLevelAvailable
            loadingScenes = false
        }
        runCatching { Api.theaterScenes(character.id) }
            .onSuccess {
                scenes = it.scenes
                hiddenPresetCount = it.hiddenPresetCount
                personas = it.personas
                greetings = it.greetings
                activeSession = it.activeSession
                theaterLevelAvailable = it.theaterLevelAvailable
                Api.logEventAsync(
                    "theater_enter",
                    "进入小剧场，幕单 ${it.scenes.size} 幕，已删预设 ${it.hiddenPresetCount} 幕。",
                )
            }
            .onFailure {
                Api.logEventAsync(
                    "theater_enter_failed",
                    "幕单加载失败：${it.javaClass.simpleName} ${it.message?.take(200)}",
                )
                showMessage(friendlyError(it, "幕单加载失败，退出重进再试。"))
            }
        loadingScenes = false
    }
    LaunchedEffect(lines.size, sending, session?.sessionId) {
        if (session == null) return@LaunchedEffect
        // 演出列表的真实 item 数：顶部留白 + 台词行 + （入戏提示）+ 底部留白。
        val itemCount = 2 + lines.size + if (sending) 1 else 0
        val target = (itemCount - 1).coerceAtLeast(0)
        // 列表可能还没排版好或刚被清空，滚不到就放弃，绝不因为滚动闪退。
        runCatching { listState.animateScrollToItem(target) }
    }

    fun loadOpeningsThen(action: (List<String>) -> Unit) {
        scope.launch {
            runCatching { Api.character(character.id) }
                .onSuccess {
                    openingsFull = mergeOpenings(it.theaterOpening, it.alternateGreetings)
                    action(openingsFull)
                }
                .onFailure { showMessage(friendlyError(it, "开场白加载失败。")) }
        }
    }

    fun saveOpenings(newOpenings: List<String>, deletedIndex: Int?, done: (Boolean) -> Unit) {
        if (greetingSaving) { done(false); return }
        greetingSaving = true
        scope.launch {
            runCatching {
                Api.updateCharacter(character.id, openingUpdateFields(newOpenings))
                Api.theaterScenes(character.id)
            }.onSuccess { result ->
                scenes = result.scenes; greetings = result.greetings
                personas = result.personas; activeSession = result.activeSession
                hiddenPresetCount = result.hiddenPresetCount
                theaterLevelAvailable = result.theaterLevelAvailable
                openingsFull = newOpenings
                // 删当前选中：选中转移到同位置下一条（或最后一条）；删光归零。
                if (deletedIndex != null) {
                    greetingIndex = when {
                        newOpenings.isEmpty() -> 0
                        greetingIndex > deletedIndex -> greetingIndex - 1
                        greetingIndex == deletedIndex ->
                            minOf(deletedIndex, newOpenings.size - 1)
                        else -> greetingIndex
                    }
                }
                showMessage(if (deletedIndex != null) "开场白删掉了。" else "开场白保存好了。")
                done(true)
            }.onFailure {
                showMessage(friendlyError(it, "开场白保存失败。"))
                done(false)
            }
            greetingSaving = false
        }
    }

    fun enterSession(start: TheaterStart) {
        if (startCancelled) {
            // 加载中先离开：不强行跳回演出页，这一幕已建好可续演。
            startCancelled = false
            stageLoading = false
            pendingStage = null
            return
        }
        lines.clear()
        if (start.lines.isNotEmpty()) {
            start.lines.forEachIndexed { i, l ->
                lines.add(TheaterLine(l.id * 1000 + i, l.role, l.content))
            }
        } else if (start.opening.isNotBlank()) {
            lines.add(TheaterLine(System.nanoTime(), "assistant", start.opening))
        }
        choices = start.choices
        statusFields = start.status
        input = ""
        failedText = null
        failedLineId = null
        stageLoading = false
        pendingStage = null
        session = start
        if (start.opening.isBlank()) {
            showMessage("幕拉开了，${character.pronoun}还没开口，你先来一句。")
        }
    }

    fun startFailed(e: Throwable) {
        stageLoading = false
        pendingStage = null
        if (e is ApiException && e.code == "theater_level_locked") {
            showMessage(
                chineseErrorText(
                    e.message,
                    "这一幕的分寸当前不可用。",
                )
            )
        } else if (e is ApiException && e.code == "no_api_key") {
            showMessage("还没填模型密钥，先去「我」里填一下。写好的幕还留着。")
        } else {
            // 开演失败不清空自定义幕表单，改完或直接再点一次即可。
            showMessage(friendlyError(e, "没能开演，再试一次。"))
        }
    }

    fun personaReady(): Boolean {
        if (selectedPersonaId == -1L && newPersonaName.isBlank()) {
            showMessage("先给这个身份起个名字，或者选「我自己」。")
            return false
        }
        return true
    }

    fun startPreset(scene: TheaterScene) {
        if (starting || !personaReady()) return
        if (scene.locked) {
            showMessage(
                chineseErrorText(scene.lockReason, "这一幕还锁着，暂时演不了。")
            )
            return
        }
        starting = true
        // 先跳转演出页显示加载态，开场准备不阻塞切页。
        startCancelled = false
        pendingStage = TheaterStart(0, scene.title, scene.level, "", emptyList())
        stageLoading = true
        lines.clear(); choices = emptyList(); statusFields = emptyList()
        scope.launch {
            runCatching {
                Api.theaterStart(
                    character.id, sceneId = scene.id,
                    personaId = selectedPersonaId.takeIf { it > 0 },
                    personaName = if (selectedPersonaId == -1L) newPersonaName else null,
                    personaDesc = if (selectedPersonaId == -1L) newPersonaDesc else null,
                    greetingIndex = if (scene.isCardOpening) greetingIndex else 0,
                )
            }
                .onSuccess { enterSession(it) }
                .onFailure { startFailed(it) }
            starting = false
        }
    }

    fun startCustom() {
        if (starting || !personaReady()) return
        if (customTitle.isBlank()) { showMessage("先给这一幕起个名字。"); return }
        if (customPrompt.isBlank()) { showMessage("写一句场景描述，幕才能拉开。"); return }
        val level = when (customLevel) {
            "暧昧" -> "L1"
            "只在剧场" -> "L2"
            else -> "L0"
        }
        starting = true
        startCancelled = false
        pendingStage = TheaterStart(0, customTitle.trim(), level, "", emptyList())
        stageLoading = true
        lines.clear(); choices = emptyList(); statusFields = emptyList()
        scope.launch {
            runCatching {
                Api.theaterStart(
                    character.id,
                    title = customTitle.trim(),
                    prompt = customPrompt.trim(),
                    level = level,
                    personaId = selectedPersonaId.takeIf { it > 0 },
                    personaName = if (selectedPersonaId == -1L) newPersonaName else null,
                    personaDesc = if (selectedPersonaId == -1L) newPersonaDesc else null,
                )
            }.onSuccess { enterSession(it) }
                .onFailure { startFailed(it) }
            starting = false
        }
    }

    fun resumeActive() {
        val active = activeSession ?: return
        if (starting) return
        starting = true
        startCancelled = false
        pendingStage = TheaterStart(active.sessionId, active.title, active.level, "", emptyList())
        stageLoading = true
        lines.clear(); choices = emptyList(); statusFields = emptyList()
        scope.launch {
            runCatching { Api.theaterResume(character.id, active.sessionId) }
                .onSuccess { enterSession(it) }
                .onFailure {
                    stageLoading = false
                    pendingStage = null
                    showMessage(friendlyError(it, "续演没接上，再试一次。"))
                }
            starting = false
        }
    }

    fun send(text: String, retry: Boolean = false) {
        val s = session ?: return
        val trimmed = if (retry) failedText?.trim().orEmpty() else text.trim()
        if (trimmed.isEmpty() || sending || ending) return
        val previousChoices = choices
        // 重试或手动重发同一句时，先撤掉上次失败的台词行，避免重复。
        if (failedText == trimmed) {
            failedLineId?.let { id -> lines.removeAll { it.id == id } }
            failedText = null
            failedLineId = null
        }
        val fromInput = input.trim() == trimmed
        // 点发送立即清空输入框（失败再回填），不等回复。
        if (fromInput) input = ""
        choices = emptyList()
        val lineId = System.nanoTime()
        lines.add(TheaterLine(lineId, "user", trimmed))
        sending = true
        scope.launch {
            runCatching { Api.theaterChat(character.id, s.sessionId, trimmed) }
                .onSuccess { reply ->
                    if (reply.reply.isBlank() && reply.choices.isEmpty()) {
                        // 空回复按失败处理：选项恢复、输入保留，可重试。
                        failedText = trimmed
                        failedLineId = lineId
                        choices = previousChoices
                        if (fromInput && input.isBlank()) input = trimmed
                        showMessage("${character.pronoun}这次没接上话。你的台词还留着，再试一次。")
                    } else {
                        if (reply.reply.isNotBlank()) {
                            lines.add(
                                TheaterLine(System.nanoTime(), "assistant", reply.reply)
                            )
                        }
                        choices = reply.choices
                        // 有新状态就刷新面板；这轮没产出状态时保留上一轮的，不闪没。
                        if (reply.status.isNotEmpty()) statusFields = reply.status
                        // 成功才清空输入，且只清刚发出去的那句。
                        if (fromInput && input.trim() == trimmed) input = ""
                    }
                }
                .onFailure { e ->
                    failedText = trimmed
                    failedLineId = lineId
                    choices = previousChoices
                    // 失败不清空：手写的台词回到输入框，选项也恢复。
                    if (fromInput && input.isBlank()) input = trimmed
                    if (e is ApiException && e.code == "no_api_key") {
                        showMessage("还没填模型密钥，先去「我」里填一下。你的台词还留着。")
                    } else {
                        showMessage(friendlyError(e, "这一句没接上，再试一次。"))
                    }
                }
            sending = false
        }
    }

    fun endShow(carryToDaily: Boolean) {
        val s = session ?: return
        if (ending || sending) return
        ending = true
        scope.launch {
            runCatching { Api.theaterEnd(character.id, s.sessionId, carryToDaily) }
                .onSuccess { glow ->
                    afterglow = glow.ifBlank { "这一幕落下了，余韵还在心里慢慢散。" }
                }
                .onFailure { showMessage(friendlyError(it, "落幕没成功，再点一次结束演出。")) }
            ending = false
        }
    }


    // 0.0.22：选幕/演出/弹窗拆为独立 Composable。原 TheaterScreen 一个方法
    // 260 寄存器、9371 条 dex 指令，荣耀机 ART 验证器直接拒绝（VerifyError
    // 进剧场闪退）。状态与逻辑仍全在这里，子函数只收参数与回调，行为不变。
    val current = session ?: pendingStage
    if (current == null) {
        TheaterScenePicker(
            character = character,
            scenes = scenes,
            theaterLevelAvailable = theaterLevelAvailable,
            hiddenPresetCount = hiddenPresetCount,
            loadingScenes = loadingScenes,
            starting = starting,
            customTitle = customTitle,
            onCustomTitleChange = { customTitle = it },
            customPrompt = customPrompt,
            onCustomPromptChange = { customPrompt = it },
            customLevel = customLevel,
            onCustomLevelChange = { customLevel = it },
            presetsExpanded = presetsExpanded,
            onTogglePresets = { presetsExpanded = !presetsExpanded },
            sceneToDelete = sceneToDelete,
            onSceneToDeleteChange = { sceneToDelete = it },
            personas = personas,
            greetings = greetings,
            activeSession = activeSession,
            selectedPersonaId = selectedPersonaId,
            onSelectPersona = { selectedPersonaId = it },
            newPersonaName = newPersonaName,
            onNewPersonaNameChange = { newPersonaName = it },
            newPersonaDesc = newPersonaDesc,
            onNewPersonaDescChange = { newPersonaDesc = it },
            greetingIndex = greetingIndex,
            onSelectGreeting = { greetingIndex = it },
            onEditGreeting = { idx -> loadOpeningsThen { editingGreeting = idx } },
            onDeleteGreeting = { idx -> loadOpeningsThen { deletingGreeting = idx } },
            onResume = { resumeActive() },
            onBack = onBack,
            onStartPreset = { startPreset(it) },
            onStartCustom = { startCustom() },
            onDeletePreset = { scene ->
                scope.launch {
                    runCatching { Api.deletePresetScene(character.id, scene.id) }
                        .onSuccess { count ->
                            scenes = scenes.filterNot { it.id == scene.id }
                            hiddenPresetCount = count
                            showMessage("已删除「" + scene.title + "」。")
                        }
                        .onFailure {
                            showMessage(friendlyError(it, "删除没成功，再试一次。"))
                        }
                }
            },
        )
    } else {
        TheaterStage(
            character = character,
            current = current,
            palette = if (warmPaper) TheaterWarmPalette else TheaterDarkPalette,
            warmPaper = warmPaper,
            stageLoading = stageLoading,
            onTogglePalette = {
                warmPaper = !warmPaper
                context.getSharedPreferences("tazai_ui", Context.MODE_PRIVATE)
                    .edit().putBoolean("theater_warm_paper", warmPaper).apply()
            },
            lines = lines,
            choices = choices,
            statusFields = statusFields,
            statusExpanded = statusExpanded,
            onToggleStatus = { statusExpanded = !statusExpanded },
            input = input,
            onInputChange = { input = it },
            sending = sending,
            ending = ending,
            failedText = failedText,
            listState = listState,
            onConfirmEnd = { confirmEnd = true },
            onLeave = {
                if (stageLoading) startCancelled = true
                session = null
                stageLoading = false
                pendingStage = null
                scope.launch {
                    runCatching { Api.theaterScenes(character.id) }.onSuccess {
                        scenes = it.scenes; personas = it.personas
                        greetings = it.greetings; activeSession = it.activeSession
                        hiddenPresetCount = it.hiddenPresetCount
                        theaterLevelAvailable = it.theaterLevelAvailable
                    }
                }
                showMessage("这一幕先留着，回来点「继续这一幕」就能续演。")
            },
            onSend = { send(it) },
            onRetry = { send("", retry = true) },
        )
    }

    GreetingEditDeleteDialogs(
        openings = openingsFull,
        editingIndex = editingGreeting,
        deletingIndex = deletingGreeting,
        saving = greetingSaving,
        onDismissEdit = { editingGreeting = null },
        onDismissDelete = { deletingGreeting = null },
        onSaveEdit = { idx, text ->
            saveOpenings(replaceOpening(openingsFull, idx, text), null) { ok ->
                if (ok) editingGreeting = null
            }
        },
        onConfirmDelete = { idx ->
            saveOpenings(removeOpening(openingsFull, idx), idx) { ok ->
                if (ok) deletingGreeting = null
            }
        },
    )

    TheaterDialogs(
        confirmEnd = confirmEnd,
        afterglow = afterglow,
        onDismissConfirmEnd = { confirmEnd = false },
        onEndShow = { carry -> confirmEnd = false; endShow(carry) },
        onCloseAfterglow = { afterglow = null; onBack() },
    )
}

/** 选幕页（0.0.22 从 TheaterScreen 拆出，纯 UI，状态与逻辑在上层）。 */
@Composable
private fun TheaterScenePicker(
    character: CharacterItem,
    scenes: List<TheaterScene>,
    theaterLevelAvailable: Boolean,
    hiddenPresetCount: Int,
    loadingScenes: Boolean,
    starting: Boolean,
    customTitle: String,
    onCustomTitleChange: (String) -> Unit,
    customPrompt: String,
    onCustomPromptChange: (String) -> Unit,
    customLevel: String,
    onCustomLevelChange: (String) -> Unit,
    presetsExpanded: Boolean,
    onTogglePresets: () -> Unit,
    sceneToDelete: TheaterScene?,
    onSceneToDeleteChange: (TheaterScene?) -> Unit,
    personas: List<TheaterPersona>,
    greetings: List<TheaterGreeting>,
    activeSession: TheaterActiveSession?,
    selectedPersonaId: Long,
    onSelectPersona: (Long) -> Unit,
    newPersonaName: String,
    onNewPersonaNameChange: (String) -> Unit,
    newPersonaDesc: String,
    onNewPersonaDescChange: (String) -> Unit,
    greetingIndex: Int,
    onSelectGreeting: (Int) -> Unit,
    onEditGreeting: (Int) -> Unit = {},
    onDeleteGreeting: (Int) -> Unit = {},
    onResume: () -> Unit,
    onBack: () -> Unit,
    onStartPreset: (TheaterScene) -> Unit,
    onStartCustom: () -> Unit,
    onDeletePreset: (TheaterScene) -> Unit,
) {
    // ---- 选幕页：卡片开场置顶突出，自己写一幕其次，预设幕折叠次要 ----
    val cardOpenings = scenes.filter { it.isCardOpening }
    val presetScenes = scenes.filterNot { it.isCardOpening }
    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "theater-header") {
            ScreenHeader(
                "小剧场",
                "和${character.name}共同演出，日常之外的一幕",
                onBack,
            )
            if (starting) {
                LoadingRow("${character.pronoun}在入戏…")
            } else if (loadingScenes) {
                LoadingRow("正在翻幕单…")
            }
        }
        if (activeSession != null) {
            item(key = "theater-resume") {
                TheaterResumeCard(activeSession, starting, onResume)
            }
        }
        item(key = "theater-persona") {
            TheaterPersonaPicker(
                personas, selectedPersonaId, newPersonaName, onNewPersonaNameChange,
                newPersonaDesc, onNewPersonaDescChange, onSelectPersona,
            )
        }
        if (greetings.isNotEmpty()) {
            item(key = "theater-greetings") {
                TheaterGreetingPicker(
                    greetings, greetingIndex, onSelectGreeting,
                    onEditGreeting, onDeleteGreeting,
                )
            }
        }
        if (!loadingScenes && scenes.isEmpty()) {
            item(key = "theater-empty") {
                EmptyState("幕单还是空的", "可以在下面自己写一幕，马上开演。")
            }
        }
        // 卡片开场：导入卡的开场白，置顶、大卡、主按钮。
        itemsIndexed(
            cardOpenings,
            key = { index, scene -> "card-${scene.id}#$index" },
        ) { _, scene ->
            TheaterCardOpeningCard(
                character = character,
                scene = scene,
                greetings = greetings,
                greetingIndex = greetingIndex,
                starting = starting,
                onStartPreset = onStartPreset,
            )
        }
        item(key = "theater-custom") {
            TheaterCustomSceneForm(
                character = character,
                customTitle = customTitle,
                onCustomTitleChange = onCustomTitleChange,
                customPrompt = customPrompt,
                onCustomPromptChange = onCustomPromptChange,
                customLevel = customLevel,
                onCustomLevelChange = onCustomLevelChange,
                theaterLevelAvailable = theaterLevelAvailable,
                starting = starting,
                onStartCustom = onStartCustom,
            )
        }
        if (presetScenes.isNotEmpty()) {
            item(key = "theater-presets-toggle") {
                Row(
                    Modifier.fillMaxWidth()
                        .clickable { onTogglePresets() }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "预设幕（${presetScenes.size}）",
                            style = MaterialTheme.typography.titleMedium,
                            color = Palette.Muted,
                        )
                        Text(
                            "不想自己写时，再展开挑一幕",
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.Muted,
                        )
                    }
                    Text(
                        if (presetsExpanded) "收起 ▴" else "展开 ▾",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.Accent,
                    )
                }
            }
            if (presetsExpanded) {
                itemsIndexed(
                    presetScenes,
                    key = { index, scene -> "preset-${scene.id}#$index" },
                ) { _, scene ->
                    TheaterPresetSceneRow(
                        scene = scene,
                        onStartPreset = onStartPreset,
                        onDelete = { onSceneToDeleteChange(it) },
                    )
                }
            }
        }
        item(key = "theater-bottom-spacer") { Spacer(Modifier.height(32.dp)) }
    }
    // 删除预设幕确认（防误触）：删了就没了，不可恢复。
    sceneToDelete?.let { scene ->
        ConfirmDialog(
            title = "删除这一幕？",
            text = "「" + scene.title + "」将从预设幕里移除，删了就没了，不能恢复。",
            confirmLabel = "删除",
            danger = true,
            onDismiss = { onSceneToDeleteChange(null) },
            onConfirm = {
                        onSceneToDeleteChange(null)
                        onDeletePreset(scene)
                    },
        )
    }
}


/** 演出页（0.0.22 从 TheaterScreen 拆出，纯 UI，状态与逻辑在上层）。 */
@Composable
private fun TheaterStage(
    character: CharacterItem,
    current: TheaterStart,
    palette: TheaterPalette,
    warmPaper: Boolean,
    stageLoading: Boolean,
    onTogglePalette: () -> Unit,
    lines: List<TheaterLine>,
    choices: List<String>,
    statusFields: List<StatusField>,
    statusExpanded: Boolean,
    onToggleStatus: () -> Unit,
    input: String,
    onInputChange: (String) -> Unit,
    sending: Boolean,
    ending: Boolean,
    failedText: String?,
    listState: LazyListState,
    onConfirmEnd: () -> Unit,
    onLeave: () -> Unit,
    onSend: (String) -> Unit,
    onRetry: () -> Unit,
) {
    // ---- 演出页：全屏深色，衬线小说排版 ----
    Column(
        Modifier.fillMaxSize().background(palette.bg).imePadding()
    ) {
        TheaterStageHeader(
            character = character,
            current = current,
            palette = palette,
            warmPaper = warmPaper,
            onTogglePalette = onTogglePalette,
            sending = sending || stageLoading,
            ending = ending,
            onConfirmEnd = onConfirmEnd,
            onLeave = onLeave,
        )

        // 状态栏面板：正则规则产出的最新状态，可折叠；没有状态就不占地方。
        TheaterStatusPanel(
            palette = palette,
            statusFields = statusFields,
            statusExpanded = statusExpanded,
            onToggleStatus = onToggleStatus,
        )

        TheaterStageLines(
            character = character,
            palette = palette,
            stageLoading = stageLoading,
            lines = lines,
            sending = sending,
            ending = ending,
            listState = listState,
            modifier = Modifier.weight(1f),
        )

        TheaterStageBottom(
            palette = palette,
            character = character,
            choices = choices,
            input = input,
            onInputChange = onInputChange,
            sending = sending,
            ending = ending || stageLoading,
            failedText = failedText,
            onSend = onSend,
            onRetry = onRetry,
        )
    }
}


/** 结束确认与余韵弹窗（0.0.22 从 TheaterScreen 拆出）。 */
@Composable
private fun TheaterDialogs(
    confirmEnd: Boolean,
    afterglow: String?,
    onDismissConfirmEnd: () -> Unit,
    onEndShow: (Boolean) -> Unit,
    onCloseAfterglow: () -> Unit,
) {
    if (confirmEnd) {
        ThemedDialog(
            title = "结束这一幕吗？",
            onDismiss = onDismissConfirmEnd,
            dark = true,
            content = {
                Text(
                    "落幕后这一幕就收尾了。余韵可以带回日常，也可以就留在剧场、日常不提。误触的话，继续演就好。",
                    color = Palette.TheaterText.copy(alpha = 0.75f),
                    fontSize = 15.sp,
                    lineHeight = 23.sp,
                )
            },
            // 安全选项放主按钮位（右），结束放次位，防顺手误点。
            buttons = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onDismissConfirmEnd,
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Palette.Accent, contentColor = Color.White,
                        ),
                    ) { Text("继续演") }
                    OutlinedButton(
                        onClick = { onEndShow(true) },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(16.dp),
                    ) { Text("结束，余韵带入日常") }
                    OutlinedButton(
                        onClick = { onEndShow(false) },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(16.dp),
                    ) { Text("结束，就留在剧场") }
                }
            },
        )
    }

    afterglow?.let { glow ->
        ThemedDialog(
            title = "余韵",
            onDismiss = onCloseAfterglow,
            dark = true,
            content = {
                Text(
                    glow,
                    color = Palette.TheaterText,
                    fontFamily = FontFamily.Serif,
                    fontSize = 16.sp,
                    lineHeight = 27.sp,
                )
            },
            buttons = {
                Button(
                    onClick = onCloseAfterglow,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Palette.Accent,
                        contentColor = Color.White,
                    ),
                ) { Text("回到日常") }
            },
        )
    }
}

/** 卡片开场大卡（0.0.22 拆分）。 */
@Composable
private fun TheaterCardOpeningCard(
    character: CharacterItem,
    scene: TheaterScene,
    greetings: List<TheaterGreeting>,
    greetingIndex: Int,
    starting: Boolean,
    onStartPreset: (TheaterScene) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Palette.AccentSoft)
            .clickable { onStartPreset(scene) }
            .padding(20.dp)
    ) {
        Text(
            "卡片开场",
            style = MaterialTheme.typography.labelMedium,
            color = Palette.Accent,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            scene.title.ifBlank { "从${character.pronoun}的开场白演起" },
            style = MaterialTheme.typography.titleLarge,
            color = Palette.Ink,
        )
        // 预览跟随所选开场（B批）；锁定开场只显示遮蔽文案。
        val subtitle = greetingPreviewText(
            greetings, greetingIndex,
            scene.subtitle.ifBlank { "导入卡里的开场白，从这里演起" },
        )
        Spacer(Modifier.height(6.dp))
        Text(
            subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = Palette.Muted,
            maxLines = 3,
        )
        Spacer(Modifier.height(14.dp))
        Button(
            onClick = { onStartPreset(scene) },
            enabled = !starting && !scene.locked,
            // 锁定原因可能两行：最小高度 50dp、允许长高，不截断第二行。
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Palette.Accent,
            ),
        ) {
            Text(
                if (scene.locked) {
                    chineseErrorText(scene.lockReason, "这一幕还锁着")
                } else if (starting) {
                    "${character.pronoun}在入戏…"
                } else {
                    "从开场白开始演"
                }
            )
        }
    }
}

/** 自己写一幕表单（0.0.22 拆分）。 */
@Composable
private fun TheaterCustomSceneForm(
    character: CharacterItem,
    customTitle: String,
    onCustomTitleChange: (String) -> Unit,
    customPrompt: String,
    onCustomPromptChange: (String) -> Unit,
    customLevel: String,
    onCustomLevelChange: (String) -> Unit,
    theaterLevelAvailable: Boolean,
    starting: Boolean,
    onStartCustom: () -> Unit,
) {
    SectionTitle("自己写一幕")
    PaperCard {
        LabeledField(
            "幕名", customTitle, { onCustomTitleChange(it) },
            "比如：雨夜的便利店",
        )
        LabeledField(
            "场景描述", customPrompt, { onCustomPromptChange(it) },
            "比如：深夜下雨，你们在便利店门口躲雨，只剩一把伞",
            singleLine = false, minLines = 3,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "分寸",
            style = MaterialTheme.typography.labelMedium,
            color = Palette.Muted,
        )
        Spacer(Modifier.height(8.dp))
        ChoiceChips(
            listOf("日常", "暧昧", "只在剧场"),
            customLevel,
        ) {
            onCustomLevelChange(it)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            "「只在剧场」的分寸只进小剧场，日常聊天不会带。选了即可开演。",
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = { onStartCustom() },
            enabled = !starting,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
        ) { Text(if (starting) "${character.pronoun}在入戏…" else "拉开帷幕") }
    }
}

/** 预设幕紧凑行（0.0.22 拆分）。 */
@Composable
private fun TheaterPresetSceneRow(
    scene: TheaterScene,
    onStartPreset: (TheaterScene) -> Unit,
    onDelete: (TheaterScene) -> Unit,
) {
    // 次要样式：小字、弱色、紧凑行，不和卡片开场抢注意力。
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Palette.Card)
            .clickable { onStartPreset(scene) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                scene.title.ifBlank { "无名的一幕" },
                style = MaterialTheme.typography.bodyLarge,
                color = if (scene.locked) {
                    Palette.Muted
                } else {
                    Palette.Ink
                },
            )
            if (scene.subtitle.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    scene.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Muted,
                    maxLines = 2,
                )
            }
            Spacer(Modifier.height(3.dp))
            Text(
                if (scene.locked) {
                    "🔒 " + chineseErrorText(
                        scene.lockReason, "这一幕还锁着",
                    )
                } else {
                    when (scene.category) {
                        "date" -> "小剧场 · 约会 · 分寸 ${levelLabel(scene.level)}"
                        "unlocked" -> "关系到了才有的幕 · 分寸 ${levelLabel(scene.level)}"
                        else -> "分寸 · ${levelLabel(scene.level)}"
                    }
                },
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
            )
        }
        // 预设幕与插件幕可删除（0.0.19 起）；约会/解锁幕不给删除入口。
        if (scene.category == "preset" || scene.category == "plugin") {
            TextButton(onClick = { onDelete(scene) }) {
                Text("删除", color = Palette.Muted)
            }
        }
        if (!scene.locked) {
            Text(
                "›", color = Palette.Muted,
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

/** 演出页顶栏（0.0.22 拆分）。 */
@Composable
private fun TheaterStageHeader(
    character: CharacterItem,
    current: TheaterStart,
    palette: TheaterPalette,
    warmPaper: Boolean,
    onTogglePalette: () -> Unit,
    sending: Boolean,
    ending: Boolean,
    onConfirmEnd: () -> Unit,
    onLeave: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "${character.name} · ${current.title.ifBlank { "小剧场" }}",
                style = MaterialTheme.typography.titleMedium,
                color = palette.text,
                maxLines = 1,
            )
            Text(
                "分寸 · ${levelLabel(current.level)}" +
                    if (current.personaName.isNotBlank()) " · 我是${current.personaName}" else "",
                style = MaterialTheme.typography.bodySmall,
                color = palette.text.copy(alpha = 0.6f),
            )
        }
        TextButton(onClick = { onTogglePalette() }) {
            Text(
                if (warmPaper) "深茶墨" else "暖纸",
                color = palette.text.copy(alpha = 0.7f),
            )
        }
        TextButton(onClick = { onLeave() }, enabled = !ending) {
            Text("先离开", color = palette.text.copy(alpha = 0.7f))
        }
        TextButton(onClick = { onConfirmEnd() }, enabled = !ending && !sending) {
            Text(
                if (ending) "正在落幕…" else "结束演出",
                color = Palette.Accent,
            )
        }
    }
}

/** 演出状态栏面板（0.0.22 拆分）。 */
@Composable
private fun TheaterStatusPanel(
    palette: TheaterPalette,
    statusFields: List<StatusField>,
    statusExpanded: Boolean,
    onToggleStatus: () -> Unit,
) {
    if (statusFields.isNotEmpty()) {
        Column(
            Modifier.fillMaxWidth()
                .padding(horizontal = 20.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(palette.card)
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().clickable { onToggleStatus() },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (statusExpanded) "状态栏" else
                        statusFields.take(3).joinToString(" · ") { "${it.label} ${it.value}" },
                    color = Palette.Accent,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                Text(
                    if (statusExpanded) "收起 ▴" else "展开 ▾",
                    color = palette.text.copy(alpha = 0.6f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (statusExpanded) {
                Spacer(Modifier.height(6.dp))
                // 展开限高可滚动（B批）：不占大半屏挤压正文；收起只点标题行。
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 240.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    statusFields.forEach { field -> TheaterStatusRow(palette, field) }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}

/** 状态栏单行：数值成条、文字成行、字号压小（0.0.23）。 */
@Composable
private fun TheaterStatusRow(palette: TheaterPalette, field: StatusField) {
    // 0.1.1：条定宽（110dp），尾注备注下行，不再挤压数值条错位。
    val parsed = parseStatusNumeric(field.value)
    val numeric = parsed?.first
    val note = parsed?.second.orEmpty()
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                field.label.ifBlank { "状态" },
                color = palette.text.copy(alpha = 0.6f),
                fontSize = 12.sp,
                modifier = Modifier.width(72.dp),
                maxLines = 1,
            )
            if (numeric != null) {
                Box(
                    Modifier.width(110.dp).height(6.dp).clip(RoundedCornerShape(3.dp))
                        .background(palette.text.copy(alpha = 0.18f))
                ) {
                    Box(
                        Modifier.fillMaxWidth(numeric.coerceIn(0, 100) / 100f).height(6.dp)
                            .clip(RoundedCornerShape(3.dp)).background(Palette.Accent)
                    )
                }
                Text(
                    "  " + if (note.firstOrNull()?.isDigit() == true && note.contains("/"))
                        note.substringBefore(" ") else "$numeric/100",
                    color = palette.text, fontSize = 12.sp, maxLines = 1,
                )
            } else {
                Text(
                    field.value, color = palette.text, fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (numeric != null) {
            val remark = if (note.firstOrNull()?.isDigit() == true && note.contains("/")) {
                note.substringAfter(" ", "").trim()
            } else {
                note.trim()
            }
            if (remark.isNotBlank()) {
                Text(
                    remark,
                    color = palette.text.copy(alpha = 0.65f),
                    fontSize = 11.sp,
                    modifier = Modifier.padding(start = 72.dp, top = 1.dp),
                )
            }
        }
    }
}

/** 演出台词列表（0.0.22 拆分）。 */
@Composable
private fun TheaterStageLines(
    character: CharacterItem,
    palette: TheaterPalette,
    stageLoading: Boolean,
    lines: List<TheaterLine>,
    sending: Boolean,
    ending: Boolean,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth()
            .padding(horizontal = 22.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "stage-top-spacer") { Spacer(Modifier.height(4.dp)) }
        if (stageLoading && lines.isEmpty()) {
            item(key = "stage-loading") {
                Text(
                    "幕布正在拉开，${character.pronoun}在入戏…",
                    color = palette.text.copy(alpha = 0.65f),
                    fontFamily = FontFamily.Serif,
                    fontSize = 15.sp,
                    lineHeight = 25.sp,
                )
            }
        }
        if (lines.isEmpty() && !sending && !ending && !stageLoading) {
            item(key = "stage-empty-hint") {
                Text(
                    "幕布拉开了。${character.pronoun}还没开口——选一个选项，或者写下你的第一句台词。",
                    color = palette.text.copy(alpha = 0.65f),
                    fontFamily = FontFamily.Serif,
                    fontSize = 15.sp,
                    lineHeight = 25.sp,
                )
            }
        }
        itemsIndexed(lines, key = { _, line -> line.id }) { index, line ->
            TheaterLineItem(
                palette = palette,
                character = character,
                line = line,
                prevAtMillis = lines.getOrNull(index - 1)?.atMillis,
            )
        }
        if (sending || ending) {
            item(key = "stage-sending") {
                Text(
                    if (ending) "正在落幕…" else "${character.pronoun}在入戏…",
                    color = palette.text.copy(alpha = 0.6f),
                    fontFamily = FontFamily.Serif,
                    fontSize = 15.sp,
                )
            }
        }
        item(key = "stage-bottom-spacer") { Spacer(Modifier.height(4.dp)) }
    }
}

/** 演出单行台词（0.0.22 拆分）。 */
@Composable
private fun TheaterLineItem(
    palette: TheaterPalette,
    character: CharacterItem,
    line: TheaterLine,
    prevAtMillis: Long?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // 时间分隔（0.0.19）：与聊天同一规则，看清这一幕几点开始。
        val timeLabel = timeSeparatorLabel(
            prevAtMillis,
            line.atMillis,
            System.currentTimeMillis(),
        )
        if (timeLabel != null) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    timeLabel,
                    color = palette.text.copy(alpha = 0.55f),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    if (line.role == "user") {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Box(
                Modifier.widthIn(max = 300.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Palette.Accent)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(
                    line.content,
                    color = Color.White,
                    fontFamily = FontFamily.Serif,
                    fontSize = 16.sp,
                    lineHeight = 27.sp,
                )
            }
        }
    } else {
        // 旁白与台词段内切分（0.0.24 定版）：旁白 15sp 灰褐斜体、
        // 台词 18sp 暖白正体；同段（动作）「台词」分别排，不再误认。
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            line.content.split(Regex("\n+"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { paragraph ->
                    splitTheaterParagraph(paragraph).forEach { segment ->
                        TheaterSegmentText(palette, segment)
                    }
                }
        }
    }
    }
}


/** 演出片段排版（0.0.24）：旁白灰褐斜体 15sp、台词暖白正体 18sp、正文 16sp。 */
@Composable
private fun TheaterSegmentText(palette: TheaterPalette, segment: TheaterSegment) {
    val narration = segment.kind == TheaterSegmentKind.NARRATION
    val dialogue = segment.kind == TheaterSegmentKind.DIALOGUE
    Text(
        if (segment.kind == TheaterSegmentKind.PLAIN) "　　${segment.text}" else segment.text,
        color = if (narration) palette.narration else palette.text,
        fontFamily = FontFamily.Serif,
        fontStyle = if (narration) {
            androidx.compose.ui.text.font.FontStyle.Italic
        } else androidx.compose.ui.text.font.FontStyle.Normal,
        fontSize = when {
            dialogue -> 18.sp
            narration -> 15.sp
            else -> 16.sp
        },
        lineHeight = when {
            dialogue -> 29.sp
            narration -> 25.sp
            else -> 27.sp
        },
    )
}

/** 演出底部选项与输入区（0.0.22 拆分）。 */
@Composable
private fun TheaterStageBottom(
    palette: TheaterPalette,
    character: CharacterItem,
    choices: List<String>,
    input: String,
    onInputChange: (String) -> Unit,
    sending: Boolean,
    ending: Boolean,
    failedText: String?,
    onSend: (String) -> Unit,
    onRetry: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth()
            .background(palette.bg)
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 10.dp)
    ) {
        // 顶分隔线：正文列表滚到边缘时最后一行会被视口切掉半截，
        // 有明确边界才看得出是滚动边缘，不是文字重叠错位。
        androidx.compose.material3.HorizontalDivider(
            color = palette.text.copy(alpha = 0.18f),
            modifier = Modifier.padding(bottom = 10.dp),
        )
        TheaterFailedRetry(palette, failedText, sending, ending, onRetry)
        TheaterChoices(palette, choices, sending, ending, onSend)
        TheaterInputRow(palette, input, onInputChange, sending, ending, onSend)
    }
}

/** 演出失败重试行（0.0.22 拆分）。 */
@Composable
private fun TheaterFailedRetry(palette: TheaterPalette, failedText: String?, sending: Boolean, ending: Boolean, onRetry: () -> Unit) {
    if (failedText != null && !sending && !ending) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "上一句没接上，台词还留着。",
                color = palette.text.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(
                onClick = { onRetry() },
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, Palette.Accent.copy(alpha = 0.7f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = palette.text,
                    containerColor = palette.card,
                ),
            ) { Text("重试发送") }
        }
    }
}

/** 演出选项区（0.0.22 拆分）。 */
@Composable
private fun TheaterChoices(palette: TheaterPalette, choices: List<String>, sending: Boolean, ending: Boolean, onSend: (String) -> Unit) {
    if (!sending && !ending && choices.isNotEmpty()) {
        Text(
            "你可以这样说，或这样做",
            color = palette.text.copy(alpha = 0.6f),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        // 后端按当前剧情生成的具体台词/动作，原样显示，点选即说出口。
        choices.forEach { choice ->
            OutlinedButton(
                onClick = { onSend(choice) },
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, Palette.Accent.copy(alpha = 0.7f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = palette.text,
                    containerColor = palette.card,
                ),
            ) {
                Text(
                    choice,
                    modifier = Modifier.fillMaxWidth(),
                    fontFamily = FontFamily.Serif,
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 演出输入行（0.0.22 拆分）。 */
@Composable
private fun TheaterInputRow(
    palette: TheaterPalette,
    input: String,
    onInputChange: (String) -> Unit,
    sending: Boolean,
    ending: Boolean,
    onSend: (String) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = input,
            onValueChange = { onInputChange(it) },
            modifier = Modifier.weight(1f),
            placeholder = {
                Text(
                    "写你的台词或动作…",
                    color = palette.text.copy(alpha = 0.45f),
                )
            },
            shape = RoundedCornerShape(22.dp),
            maxLines = 4,
            enabled = !ending,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = palette.text,
                unfocusedTextColor = palette.text,
                disabledTextColor = palette.text.copy(alpha = 0.5f),
                focusedBorderColor = Palette.Accent,
                unfocusedBorderColor = palette.text.copy(alpha = 0.35f),
                focusedContainerColor = palette.bg,
                unfocusedContainerColor = palette.bg,
                disabledContainerColor = palette.bg,
                cursorColor = Palette.Accent,
            ),
        )
        Spacer(Modifier.width(10.dp))
        Button(
            onClick = { onSend(input) },
            enabled = input.isNotBlank() && !sending && !ending,
            colors = ButtonDefaults.buttonColors(
                containerColor = Palette.Accent,
                contentColor = Color.White,
                disabledContainerColor = palette.sendDisabledContainer,
                disabledContentColor = palette.sendDisabledContent,
            ),
            shape = RoundedCornerShape(22.dp),
        ) { Text("发送") }
    }
}
