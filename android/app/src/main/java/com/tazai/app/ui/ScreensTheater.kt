package com.tazai.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.snapshotFlow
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
import com.tazai.app.data.SerialProgress
import com.tazai.app.data.TheaterSettlement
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

/** 段落切分正则提为常量（0.1.17）：流式每帧重组不再反复编译。 */
private val TheaterParagraphSplit = Regex("\n+")

/** 列表是否贴底（最后一项可见）；流式跟随只在贴底时发生。 */
private fun LazyListState.isAtBottom(): Boolean {
    val info = layoutInfo
    val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: return true
    return lastVisible >= info.totalItemsCount - 2
}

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
 * 演出瞬时状态持有者（0.1.17 寄存器拆分）：代次/贴底/流式文本收进
 * 一个对象，TheaterScreen 只留一个局部变量。以前每加一个
 * `var x by remember` 就多一个贯穿全函数的寄存器，182 基线余量
 * 18，0.1.17 新加状态+effect 有超 200 门禁之险。字段仍是
 * snapshot state，读写语义与原来逐个 remember 完全一致。
 */
private class TheaterStageGate {
    /** 异步 generation 隔离：开演/换场/离开都递增，旧场次结果对不上就丢弃。 */
    var generation by mutableStateOf(0)
    /** 流式贴底跟随：用户往上翻看历史时不抢滚动，贴底才跟。 */
    var stickToBottom by mutableStateOf(true)
    /** 流式累计文本（delta 写入，演出页渲染）。 */
    var streamingText by mutableStateOf("")
}

/**
 * 小剧场：先选场景（预设场景 + 自定义场景），再进入全屏深色演出页。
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
    // 选场景页开场编辑/删除（0.1.7）：全文从资料详情取，保存后刷新场景单。
    var openingsFull by remember(character.id) { mutableStateOf<List<String>>(emptyList()) }
    var editingGreeting by remember(character.id) { mutableStateOf<Int?>(null) }
    var deletingGreeting by remember(character.id) { mutableStateOf<Int?>(null) }
    var greetingSaving by remember(character.id) { mutableStateOf(false) }
    var addingGreeting by remember(character.id) { mutableStateOf(false) }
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
    // 选项开关（0.1.9）：全局值为初值，演出页「选项」只管本场，
    // 离开后恢复全局。连载进度与结算卡状态一并在这里。
    var globalChoicesEnabled by remember(character.id) { mutableStateOf(true) }
    var choicesOn by remember(character.id) { mutableStateOf(true) }
    var serialProgress by remember(character.id) {
        mutableStateOf<List<SerialProgress>>(emptyList())
    }
    var settlement by remember(character.id) { mutableStateOf<TheaterSettlement?>(null) }
    var pendingClientMsgId by remember(character.id) { mutableStateOf("") }
    var pendingClientMsgText by remember(character.id) { mutableStateOf("") }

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
    // 0.1.1 选场景先跳转演出页再加载：pending 为占位场景，加载态在演出页内显示。
    var stageLoading by remember(character.id) { mutableStateOf(false) }
    var pendingStage by remember(character.id) { mutableStateOf<TheaterStart?>(null) }
    var startCancelled by remember(character.id) { mutableStateOf(false) }
    // 代次/贴底/流式文本在持有者里（见 TheaterStageGate），
    // startCancelled 保留作离开加载页的双保险。
    val stageGate = remember(character.id) { TheaterStageGate() }

    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    LaunchedEffect(character.id) {
        // 0.1.0：先用预加载缓存秒开选场景页，再后台刷新最新场景单。
        Api.cachedTheaterScenes(character.id)?.let { cached ->
            scenes = cached.scenes
            hiddenPresetCount = cached.hiddenPresetCount
            personas = cached.personas
            greetings = cached.greetings
            activeSession = cached.activeSession
            theaterLevelAvailable = cached.theaterLevelAvailable
            globalChoicesEnabled = cached.choicesEnabled
            serialProgress = cached.serialProgress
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
                globalChoicesEnabled = it.choicesEnabled
                serialProgress = it.serialProgress
                Api.logEventAsync(
                    "theater_enter",
                    "进入小剧场，场景单 ${it.scenes.size} 场景，已删预设 ${it.hiddenPresetCount} 场景。",
                )
            }
            .onFailure {
                Api.logEventAsync(
                    "theater_enter_failed",
                    "场景单加载失败：${it.javaClass.simpleName} ${it.message?.take(200)}",
                )
                showMessage(friendlyError(it, t("场景单加载失败，退出重进再试。")))
            }
        loadingScenes = false
    }
    // 绑定当前角色的身份默认选中（只在还没选过时）。
    var personaTouched by remember(character.id) { mutableStateOf(false) }
    LaunchedEffect(personas) {
        if (!personaTouched && selectedPersonaId == 0L) {
            personas.firstOrNull { it.boundCharacterId == character.id }
                ?.let { selectedPersonaId = it.id }
        }
    }
    // 滚动/流式跟随 effect 抽到 TheaterScrollEffects（0.1.17 寄存器拆分）。
    TheaterScrollEffects(
        listState = listState,
        gate = stageGate,
        hasSession = session != null,
        sessionId = session?.sessionId,
        lineCount = lines.size,
        sending = sending,
        ending = ending,
        streamingBucket = stageGate.streamingText.length / 48,
    )

    fun loadOpeningsThen(action: (List<String>) -> Unit) {
        scope.launch {
            runCatching { Api.character(character.id) }
                .onSuccess {
                    openingsFull = mergeOpenings(it.theaterOpening, it.alternateGreetings)
                    action(openingsFull)
                }
                .onFailure { showMessage(friendlyError(it, t("开场白加载失败。"))) }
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
                globalChoicesEnabled = result.choicesEnabled
                serialProgress = result.serialProgress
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
                showMessage(if (deletedIndex != null) t("开场白删掉了。") else t("开场白保存好了。"))
                done(true)
            }.onFailure {
                showMessage(friendlyError(it, t("开场白保存失败。")))
                done(false)
            }
            greetingSaving = false
        }
    }

    fun enterSession(start: TheaterStart) {
        if (startCancelled) {
            // 加载中先离开：不强行跳回演出页，这一个场景已建好可续演。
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
        // 进新场即换代次：上一场还在飞的回复/delta 回来会被丢弃。
        stageGate.generation++
        sending = false
        ending = false
        stageGate.streamingText = ""
        stageGate.stickToBottom = true
        // 本场临时开关以全局为初值；结算与幂等键清掉重来。
        choicesOn = start.choicesEnabled
        settlement = null
        pendingClientMsgId = ""
        pendingClientMsgText = "" 
        stageLoading = false
        pendingStage = null
        session = start
        if (start.opening.isBlank()) {
            showMessage("场景开始了，${character.pronoun}还没开口，你先来一句。")
        }
    }

    fun startFailed(e: Throwable) {
        stageLoading = false
        pendingStage = null
        if (e is ApiException && e.code == "theater_level_locked") {
            showMessage(
                chineseErrorText(
                    e.message,
                    t("这一个场景的分寸当前不可用。"),
                )
            )
        } else if (e is ApiException && e.code == "no_api_key") {
            showMessage(t("还没填模型密钥，先去「我」里填一下。写好的场景还留着。"))
        } else {
            // 开演失败不清空自定义场景表单，改完或直接再点一次即可。
            showMessage(friendlyError(e, t("没能开演，再试一次。")))
        }
    }

    fun personaReady(): Boolean {
        if (selectedPersonaId == -1L && newPersonaName.isBlank()) {
            showMessage(t("先给这个身份起个名字，或者选「我自己」。"))
            return false
        }
        return true
    }

    fun startPreset(scene: TheaterScene) {
        if (starting || !personaReady()) return
        if (scene.locked) {
            showMessage(
                chineseErrorText(scene.lockReason, t("这一个场景还锁着，暂时演不了。"))
            )
            return
        }
        starting = true
        // 先跳转演出页显示加载态，开场准备不阻塞切页。
        startCancelled = false
        val generation = ++stageGate.generation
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
                    personaTemporary = selectedPersonaId == -1L,
                    greetingIndex = if (scene.isCardOpening) greetingIndex else 0,
                    choicesEnabled = globalChoicesEnabled,
                )
            }
                .onSuccess { if (generation == stageGate.generation) enterSession(it) }
                .onFailure { if (generation == stageGate.generation) startFailed(it) }
            if (generation == stageGate.generation) starting = false
        }
    }

    /** 结算卡「进入下一个场景」：直接开演下一章，身份与本场选项开关延续。 */
    fun startNextChapter(next: TheaterSettlement) {
        if (starting || next.nextSceneId.isBlank()) return
        starting = true
        startCancelled = false
        val generation = ++stageGate.generation
        // 下一章开演成功前不动结算卡与台词（0.1.17）：失败就原样留在
        // 本章结算卡上，点「进入下一个场景」可重试，也可先休息；
        // 加载期间本章舞台照常显示，stageLoading 只禁用落幕/发送。
        pendingStage = TheaterStart(0, next.nextTitle, session?.level ?: "L0", "", emptyList())
        stageLoading = true
        scope.launch {
            runCatching {
                Api.theaterStart(
                    character.id, sceneId = next.nextSceneId,
                    personaId = selectedPersonaId.takeIf { it > 0 },
                    personaName = if (selectedPersonaId == -1L) newPersonaName else null,
                    personaDesc = if (selectedPersonaId == -1L) newPersonaDesc else null,
                    personaTemporary = selectedPersonaId == -1L,
                    choicesEnabled = choicesOn,
                )
            }
                .onSuccess { if (generation == stageGate.generation) enterSession(it) }
                .onFailure { if (generation == stageGate.generation) startFailed(it) }
            if (generation == stageGate.generation) starting = false
        }
    }

    /** 结算卡「先休息」：回选场景页并刷新场景单/进度。 */
    fun restAfterSettlement() {
        stageGate.generation++
        settlement = null
        session = null
        // 下一章还在加载时点先休息也一样：瞬时状态全复位，
        // 在飞的开演回来对不上代次会被丢弃，不卡在加载页。
        starting = false
        stageLoading = false
        pendingStage = null
        sending = false
        ending = false
        stageGate.streamingText = ""
        choicesOn = globalChoicesEnabled
        scope.launch {
            runCatching { Api.theaterScenes(character.id) }.onSuccess {
                scenes = it.scenes; personas = it.personas
                greetings = it.greetings; activeSession = it.activeSession
                hiddenPresetCount = it.hiddenPresetCount
                theaterLevelAvailable = it.theaterLevelAvailable
                globalChoicesEnabled = it.choicesEnabled
                serialProgress = it.serialProgress
            }
        }
    }

    fun resumeActive() {
        val active = activeSession ?: return
        if (starting) return
        starting = true
        startCancelled = false
        val generation = ++stageGate.generation
        pendingStage = TheaterStart(active.sessionId, active.title, active.level, "", emptyList())
        stageLoading = true
        lines.clear(); choices = emptyList(); statusFields = emptyList()
        scope.launch {
            runCatching { Api.theaterResume(character.id, active.sessionId) }
                .onSuccess { if (generation == stageGate.generation) enterSession(it) }
                .onFailure {
                    if (generation == stageGate.generation) {
                        stageLoading = false
                        pendingStage = null
                        showMessage(friendlyError(it, t("续演没接上，再试一次。")))
                    }
                }
            if (generation == stageGate.generation) starting = false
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
        val clientMsgId = if (pendingClientMsgText == trimmed &&
            pendingClientMsgId.isNotBlank()
        ) {
            pendingClientMsgId
        } else {
            java.util.UUID.randomUUID().toString().also {
                pendingClientMsgId = it
                pendingClientMsgText = trimmed
            }
        }
        sending = true
        stageGate.streamingText = ""
        stageGate.stickToBottom = true
        // 本轮回复只认当前代次+当前场次：离开/换场后回来整份丢弃，
        // delta 也不往新场写（回复本身已落后端，续演能看到）。
        val generation = stageGate.generation
        fun stillCurrent() =
            generation == stageGate.generation && session?.sessionId == s.sessionId
        scope.launch {
            runCatching {
                Api.theaterChat(
                    character.id, s.sessionId, trimmed,
                    clientMsgId = clientMsgId, choicesEnabled = choicesOn,
                ) { if (stillCurrent()) stageGate.streamingText = it }
            }
                .onSuccess { reply ->
                    if (!stillCurrent()) return@onSuccess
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
                        pendingClientMsgId = ""
                        pendingClientMsgText = ""
                        // 连载结算：本场景完成，弹结算卡（进入下一个场景/先休息）。
                        if (reply.settlement != null) settlement = reply.settlement
                        // 有新状态就刷新面板；这轮没产出状态时保留上一轮的，不闪没。
                        if (reply.status.isNotEmpty()) statusFields = reply.status
                        // 成功才清空输入，且只清刚发出去的那句。
                        if (fromInput && input.trim() == trimmed) input = ""
                        if (reply.streamTruncated) {
                            showMessage(t("这一段中途断了，已保留出到的部分；可以接着演，或重发上一句。"))
                        }
                    }
                }
                .onFailure { e ->
                    if (!stillCurrent()) return@onFailure
                    failedText = trimmed
                    failedLineId = lineId
                    choices = previousChoices
                    // 失败不清空：手写的台词回到输入框，选项也恢复。
                    if (fromInput && input.isBlank()) input = trimmed
                    if (e is ApiException && e.code == "no_api_key") {
                        showMessage(t("还没填模型密钥，先去「我」里填一下。你的台词还留着。"))
                    } else {
                        showMessage(friendlyError(e, t("这一句没接上，再试一次。")))
                    }
                }
            if (stillCurrent()) {
                sending = false
                stageGate.streamingText = ""
            }
        }
    }

    fun endShow(carryToDaily: Boolean) {
        val s = session ?: return
        if (ending || sending) return
        ending = true
        val generation = stageGate.generation
        fun stillCurrent() =
            generation == stageGate.generation && session?.sessionId == s.sessionId
        scope.launch {
            runCatching { Api.theaterEnd(character.id, s.sessionId, carryToDaily) }
                .onSuccess { glow ->
                    if (stillCurrent()) {
                        afterglow = glow.ifBlank { t("这一个场景落下了，余韵还在心里慢慢散。") }
                    }
                }
                .onFailure {
                    if (stillCurrent()) {
                        showMessage(friendlyError(it, t("落幕没成功，再点一次落场景。")))
                    }
                }
            if (stillCurrent()) ending = false
        }
    }


    // 0.0.22：选场景/演出/弹窗拆为独立 Composable。原 TheaterScreen 一个方法
    // 260 寄存器、9371 条 dex 指令，荣耀机 ART 验证器直接拒绝（VerifyError
    // 进剧场闪退）。状态与逻辑仍全在这里，子函数只收参数与回调，行为不变。
    val current = session ?: pendingStage
    if (current == null) {
        TheaterPickerScreen(
            character = character,
            scenes = scenes,
            greetings = greetings,
            personas = personas,
            activeSession = activeSession,
            theaterLevelAvailable = theaterLevelAvailable,
            serialProgress = serialProgress,
            loadingScenes = loadingScenes,
            starting = starting,
            greetingIndex = greetingIndex,
            onSelectGreeting = { greetingIndex = it },
            selectedPersonaId = selectedPersonaId,
            onSelectPersona = { personaTouched = true; selectedPersonaId = it },
            newPersonaName = newPersonaName,
            onNewPersonaNameChange = { newPersonaName = it },
            newPersonaDesc = newPersonaDesc,
            onNewPersonaDescChange = { newPersonaDesc = it },
            onDeletePersona = { persona ->
                scope.launch {
                    runCatching { Api.deletePersona(persona.id) }
                        .onSuccess {
                            personas = personas.filterNot { it.id == persona.id }
                            if (selectedPersonaId == persona.id) selectedPersonaId = 0L
                            showMessage(t("已删除身份「") + persona.name + "」。")
                        }
                        .onFailure { showMessage(friendlyError(it, t("删除没成功，再试一次。"))) }
                }
            },
            onResume = { resumeActive() },
            onBack = onBack,
            onStart = { startPreset(it) },
            onSaveScene = { sceneId, title, subtitle, prompt, level ->
                scope.launch {
                    runCatching {
                        Api.saveUserScene(character.id, sceneId, title, subtitle, prompt, level)
                        Api.theaterScenes(character.id)
                    }.onSuccess { result ->
                        scenes = result.scenes; personas = result.personas
                        greetings = result.greetings; activeSession = result.activeSession
                        hiddenPresetCount = result.hiddenPresetCount
                        theaterLevelAvailable = result.theaterLevelAvailable
                        globalChoicesEnabled = result.choicesEnabled
                        serialProgress = result.serialProgress
                        showMessage(t("这一个场景保存好了。"))
                    }.onFailure { showMessage(friendlyError(it, t("保存没成功，再试一次。"))) }
                }
            },
            onDeleteScene = { scene ->
                scope.launch {
                    runCatching {
                        val count = Api.deletePresetScene(character.id, scene.id)
                        count to Api.theaterScenes(character.id)
                    }.onSuccess { (count, result) ->
                        scenes = result.scenes; personas = result.personas
                        greetings = result.greetings; activeSession = result.activeSession
                        hiddenPresetCount = count
                        theaterLevelAvailable = result.theaterLevelAvailable
                        globalChoicesEnabled = result.choicesEnabled
                        serialProgress = result.serialProgress
                        showMessage(t("已删除「") + scene.title + "」。")
                    }.onFailure { showMessage(friendlyError(it, t("删除没成功，再试一次。"))) }
                }
            },
            onAddGreeting = { loadOpeningsThen { addingGreeting = true } },
            onEditGreeting = { idx -> loadOpeningsThen { editingGreeting = idx } },
            onDeleteGreeting = { idx -> loadOpeningsThen { deletingGreeting = idx } },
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
            choicesOn = choicesOn,
            onToggleChoices = { choicesOn = !choicesOn },
            settlement = settlement,
            onNextChapter = { settlement?.let { startNextChapter(it) } },
            onRest = { restAfterSettlement() },
            statusFields = statusFields,
            statusExpanded = statusExpanded,
            onToggleStatus = { statusExpanded = !statusExpanded },
            input = input,
            onInputChange = { input = it },
            sending = sending,
            ending = ending,
            streamingText = stageGate.streamingText,
            failedText = failedText,
            listState = listState,
            onConfirmEnd = { confirmEnd = true },
            onLeave = {
                if (stageLoading) startCancelled = true
                // 离开即换代次：在飞的开演/回复/落幕回来全部丢弃，
                // 本地瞬时状态一并复位，免得新场被旧 sending 卡住。
                stageGate.generation++
                starting = false
                sending = false
                ending = false
                stageGate.streamingText = ""
                session = null
                settlement = null
                // 离开恢复全局选项开关，本场临时状态丢弃。
                choicesOn = globalChoicesEnabled
                stageLoading = false
                pendingStage = null
                scope.launch {
                    runCatching { Api.theaterScenes(character.id) }.onSuccess {
                        scenes = it.scenes; personas = it.personas
                        greetings = it.greetings; activeSession = it.activeSession
                        hiddenPresetCount = it.hiddenPresetCount
                        theaterLevelAvailable = it.theaterLevelAvailable
                        globalChoicesEnabled = it.choicesEnabled
                        serialProgress = it.serialProgress
                    }
                }
                showMessage(t("这一个场景先留着，回来点「继续这一个场景」就能续演。"))
            },
            onSend = { send(it) },
            onRetry = { send("", retry = true) },
        )
    }

    if (addingGreeting) {
        OpeningEditorDialog(
            title = t("新增开场白"),
            initial = "",
            saving = greetingSaving,
            onDismiss = { if (!greetingSaving) addingGreeting = false },
            onSave = { text ->
                saveOpenings(openingsFull + text, null) { ok ->
                    if (ok) {
                        addingGreeting = false
                        greetingIndex = openingsFull.size - 1
                    }
                }
            },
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

/**
 * 演出滚动/流式跟随（0.1.17 从 TheaterScreen 抽出，寄存器拆分）：
 * 三个 effect 的 key 与判断与抽出前逐字一致，只把状态读写换成
 * gate 字段、把 session/lines 换成入参快照（key 变化时入参同步刷新）。
 */
@Composable
private fun TheaterScrollEffects(
    listState: LazyListState,
    gate: TheaterStageGate,
    hasSession: Boolean,
    sessionId: Long?,
    lineCount: Int,
    sending: Boolean,
    ending: Boolean,
    streamingBucket: Int,
) {
    // 用户手动滚动时更新贴底状态：翻上去看历史就停跟随，滚回底部恢复。
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.isAtBottom() }
            .collect { (scrolling, atBottom) ->
                if (scrolling) gate.stickToBottom = atBottom
            }
    }
    // 新台词/入戏提示出现：贴底才瞬时跟到底，不动画、不抢用户滚动。
    LaunchedEffect(lineCount, sending, ending, sessionId) {
        if (!hasSession || !gate.stickToBottom) return@LaunchedEffect
        // 演出列表 item 数：顶部留白 + 台词行 + （入戏/落幕提示）+ 底部留白。
        val itemCount = 2 + lineCount + if (sending || ending) 1 else 0
        val target = (itemCount - 1).coerceAtLeast(0)
        runCatching { listState.scrollToItem(target, Int.MAX_VALUE) }
    }
    // 流式 delta 与滚动解耦（0.1.17）：不逐 delta 动画滚，
    // 每涨约 48 字瞬时贴一次底（且仅贴底时），长段落也不会被甩下。
    LaunchedEffect(streamingBucket, sessionId) {
        if (!hasSession || !sending || !gate.stickToBottom) return@LaunchedEffect
        val itemCount = 2 + lineCount + 1
        runCatching {
            listState.scrollToItem((itemCount - 1).coerceAtLeast(0), Int.MAX_VALUE)
        }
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
    choicesOn: Boolean,
    onToggleChoices: () -> Unit,
    settlement: TheaterSettlement?,
    onNextChapter: () -> Unit,
    onRest: () -> Unit,
    statusFields: List<StatusField>,
    statusExpanded: Boolean,
    onToggleStatus: () -> Unit,
    input: String,
    onInputChange: (String) -> Unit,
    sending: Boolean,
    ending: Boolean,
    streamingText: String = "",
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
            sending = sending || stageLoading,
            ending = ending,
            onConfirmEnd = onConfirmEnd,
            onLeave = onLeave,
        )
        // 场景图（zip 附件）：有图才显示一条横幅。
        PluginSceneImage(
            pluginId = current.pluginId,
            imagePath = current.imagePath,
            modifier = Modifier.fillMaxWidth().height(140.dp),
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
            streamingText = streamingText,
            listState = listState,
            modifier = Modifier.weight(1f),
        )

        TheaterStageBottom(
            palette = palette,
            character = character,
            choices = choices,
            choicesOn = choicesOn,
            onToggleChoices = onToggleChoices,
            warmPaper = warmPaper,
            onTogglePalette = onTogglePalette,
            settlement = settlement,
            onNextChapter = onNextChapter,
            onRest = onRest,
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
            title = t("落幕吗？"),
            onDismiss = onDismissConfirmEnd,
            dark = true,
            content = {
                Text(
                    t("落场景后这一个场景就收尾了。余韵可以带回日常，也可以就留在剧场、日常不提。误触的话，继续演就好。"),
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
                    ) { Text(t("继续演")) }
                    OutlinedButton(
                        onClick = { onEndShow(true) },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(16.dp),
                    ) { Text(t("结束，余韵带入日常")) }
                    OutlinedButton(
                        onClick = { onEndShow(false) },
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                        shape = RoundedCornerShape(16.dp),
                    ) { Text(t("结束，就留在剧场")) }
                }
            },
        )
    }

    afterglow?.let { glow ->
        ThemedDialog(
            title = t("余韵"),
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
                ) { Text(t("回到日常")) }
            },
        )
    }
}

/** 卡片开场大卡（0.0.22 拆分）。 */
@Composable
private fun TheaterStageHeader(
    character: CharacterItem,
    current: TheaterStart,
    palette: TheaterPalette,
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
            // 标题不再截断，长标题换行完整显示。
            Text(
                "${character.name} · ${current.title.ifBlank { t("小剧场") }}",
                style = MaterialTheme.typography.titleMedium,
                color = palette.text,
            )
            Text(
                t(
                    "分寸 · ${levelLabel(current.level)}" +
                        if (current.chapter > 0) " · 第${current.chapter}章" else "" +
                            if (current.personaName.isNotBlank()) " · 我是${current.personaName}" else ""
                ),
                style = MaterialTheme.typography.bodySmall,
                color = palette.text.copy(alpha = 0.6f),
            )
        }
        // 顶部只留「离开 / 落幕」：离开保留续演，落场景走确认。
        TextButton(onClick = { onLeave() }, enabled = !ending) {
            Text(t("离开"), color = palette.text.copy(alpha = 0.7f))
        }
        TextButton(onClick = { onConfirmEnd() }, enabled = !ending && !sending) {
            Text(
                if (ending) t("正在落幕…") else t("落幕"),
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
                    if (statusExpanded) t("状态栏") else
                        statusFields.take(3).joinToString(" · ") { "${it.label} ${it.value}" },
                    color = Palette.Accent,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                Text(
                    if (statusExpanded) t("收起 ▴") else t("展开 ▾"),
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
                field.label.ifBlank { t("状态") },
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
    streamingText: String = "",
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
                    t("幕布正在拉开，${character.pronoun}在入戏…"),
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
                    t("幕布拉开了。${character.pronoun}还没开口——选一个选项，或者写下你的第一句台词。"),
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
                if (!ending && streamingText.isNotBlank()) {
                    // 0.1.14：流式正文与 final 用同一套旁白/台词排版，
                    // 整段到达时不再突然重排跳变。
                    // 切分结果 remember（0.1.17）：同一段流式文本重组不重切，
                    // Regex 用文件级常量不再每帧编译。
                    val segments = remember(streamingText) {
                        streamingText.split(TheaterParagraphSplit)
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .flatMap { splitTheaterParagraph(it) }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        segments.forEach { segment ->
                            TheaterSegmentText(palette, segment)
                        }
                    }
                } else {
                    Text(
                        if (ending) t("正在落幕…") else t("${character.pronoun}在入戏…"),
                        color = palette.text.copy(alpha = 0.6f),
                        fontFamily = FontFamily.Serif,
                        fontSize = 15.sp,
                    )
                }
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
        // 时间分隔（0.0.19）：与聊天同一规则，看清这一个场景几点开始。
        val timeLabel = timeSeparatorLabel(
            prevAtMillis,
            line.atMillis,
            System.currentTimeMillis(),
        )
        if (timeLabel != null) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    t(timeLabel),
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
        val segments = remember(line.id, line.content) {
            line.content.split(TheaterParagraphSplit)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .flatMap { splitTheaterParagraph(it) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            segments.forEach { segment ->
                TheaterSegmentText(palette, segment)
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
    choicesOn: Boolean,
    onToggleChoices: () -> Unit,
    warmPaper: Boolean,
    onTogglePalette: () -> Unit,
    settlement: TheaterSettlement?,
    onNextChapter: () -> Unit,
    onRest: () -> Unit,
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
        if (settlement != null) {
            TheaterSettlementCard(
                settlement = settlement,
                textColor = palette.text,
                cardColor = palette.card,
                onNextChapter = onNextChapter,
                onRest = onRest,
            )
        } else {
            // 选项关时收起选项区，底部「选项」按钮保留可再打开。
            if (choicesOn) TheaterChoices(palette, choices, sending, ending, onSend)
            TheaterInputRow(
                palette, input, onInputChange, sending, ending, onSend,
                choicesOn = choicesOn,
                onToggleChoices = onToggleChoices,
                warmPaper = warmPaper,
                onTogglePalette = onTogglePalette,
            )
        }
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
                t("上一句没接上，台词还留着。"),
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
            ) { Text(t("重试发送")) }
        }
    }
}

/** 演出选项区（0.0.22 拆分）。 */
@Composable
private fun TheaterChoices(palette: TheaterPalette, choices: List<String>, sending: Boolean, ending: Boolean, onSend: (String) -> Unit) {
    if (sending && !ending) {
        // 0.1.14：正文出完、选项还没到时先占位，不让底部突然多出一截。
        Text(
            t("你可以这样说，或这样做"),
            color = palette.text.copy(alpha = 0.6f),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        repeat(3) {
            Box(
                Modifier.fillMaxWidth().padding(bottom = 8.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.card)
                    .border(
                        1.dp, Palette.Accent.copy(alpha = 0.25f),
                        RoundedCornerShape(16.dp),
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                Text(
                    if (it == 0) t("选项正在生成…") else "　",
                    color = palette.text.copy(alpha = 0.45f),
                    fontFamily = FontFamily.Serif,
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    maxLines = 1,
                )
            }
        }
    }
    if (!sending && !ending && choices.isNotEmpty()) {
        Text(
            t("你可以这样说，或这样做"),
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
    choicesOn: Boolean = true,
    onToggleChoices: () -> Unit = {},
    warmPaper: Boolean = false,
    onTogglePalette: () -> Unit = {},
) {
    // 输入框左侧小按钮区：「选项」本场临时开关 + 「暖纸/深茶墨」。
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TheaterSmallButton(
            label = if (choicesOn) t("选项 · 开") else t("选项 · 关"),
            active = choicesOn,
            textColor = palette.text,
            cardColor = palette.card,
            onClick = onToggleChoices,
        )
        TheaterSmallButton(
            label = if (warmPaper) t("深茶墨") else t("暖纸"),
            active = warmPaper,
            textColor = palette.text,
            cardColor = palette.card,
            onClick = onTogglePalette,
        )
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = input,
            onValueChange = { onInputChange(it) },
            modifier = Modifier.weight(1f),
            placeholder = {
                Text(
                    t("写你的台词或动作…"),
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
        ) { Text(t("发送")) }
    }
}
