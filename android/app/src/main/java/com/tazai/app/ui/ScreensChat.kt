package com.tazai.app.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.Dialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.unit.dp
import com.tazai.app.data.Api
import com.tazai.app.data.ApiException
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.AppSettings
import com.tazai.app.data.ChatMessage
import com.tazai.app.data.Tts
import com.tazai.app.data.shouldAutoVoice
import com.tazai.app.data.friendlyError
import com.tazai.app.data.parseMessageTimeMillis
import com.tazai.app.data.stripAsteriskMarkers
import com.tazai.app.data.timeSeparatorLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val PAGE_SIZE = 60

/** 聊天行：时间分隔或一条消息（倒序布局渲染，key 稳定防整表重组）。 */
private data class ChatRow(val key: String, val timeLabel: String?, val msg: ChatMessage?)

/**
 * 流式缓冲（0.1.17）：delta 到达只写这里（IO 线程），界面按
 * 固定节拍把最新累计文本刷上屏。以前每个 delta 直接写状态，
 * 一秒几十次重组+滚动动画，是流式卡顿主因。
 */
private class StreamBuffer {
    @Volatile
    var latest: String = ""
}

/** 流式上屏节拍：约 20 帧/秒，逐字感还在，重组次数封顶。 */
private const val STREAM_FLUSH_INTERVAL_MS = 50L

/**
 * 聊天瞬时状态持有者（0.1.17 寄存器拆分）：流式文本/键盘高度/
 * 贴底/首屏标记收进一个对象，ChatScreen 只留一个局部变量，
 * 不再每加一个 `var x by remember` 多占一个贯穿全函数的寄存器。
 * 字段仍是 snapshot state，读写语义与原来逐个 remember 一致。
 */
private class ChatStreamGate {
    /** 流式上屏文本（节拍协程从 StreamBuffer 刷进来）。 */
    var streamingText by mutableStateOf("")
    /** 键盘高度：emoji 面板占键盘位时按这个高度占位，切换不跳。 */
    var keyboardHeightPx by mutableStateOf(0)
    /** 是否贴底：贴底才跟随新消息/流式增长，上滑看历史不拽回。 */
    var stickToBottom by mutableStateOf(true)
    /** 首屏标记：进屏靠倒序布局停在最新消息，第一次不滚。 */
    var firstBottom by mutableStateOf(true)
}

/**
 * 语音消息状态持有者（0.4.0，寄存器拆分同 ChatStreamGate）：
 * 设置、正在合成/播放的消息 id、已带语音标记的刷新计数。
 */
private class ChatTtsGate {
    var settings by mutableStateOf<AppSettings?>(null)
    var busyId by mutableStateOf<Long?>(null)
    var playingId by mutableStateOf<Long?>(null)
    var voicedTick by mutableStateOf(0)
}

/**
 * 是否贴着底部（倒序布局 index 0 是最底）：只有贴底时新消息/
 * 流式增长才跟随滚动；用户上滑看历史时绝不把人拽回去。
 */
fun isChatNearBottom(firstVisibleIndex: Int, firstVisibleOffsetPx: Int): Boolean =
    firstVisibleIndex <= 1 && firstVisibleOffsetPx <= 48


@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(
    character: CharacterItem,
    onBack: () -> Unit,
    onOpenJournal: () -> Unit,
    onOpenTheater: () -> Unit,
    onNeedModelSettings: () -> Unit,
    showMessage: (String) -> Unit,
    onOpenHeart: () -> Unit = {},
    onOpenProfile: () -> Unit = {},
) {
    val messages = remember { mutableStateListOf<ChatMessage>() }
    var loading by remember { mutableStateOf(true) }
    // 分页（0.0.19）：先取最近一窗，上滑再往前取，不一次全量渲染。
    var hasMore by remember { mutableStateOf(false) }
    var loadingOlder by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val streamBuffer = remember { StreamBuffer() }
    // 流式文本/键盘高度/贴底/首屏标记在持有者里（见 ChatStreamGate）。
    val chatGate = remember { ChatStreamGate() }
    val ttsGate = remember { ChatTtsGate() }
    val chatContext = androidx.compose.ui.platform.LocalContext.current
    var menuOpen by remember { mutableStateOf(false) }
    var clearDialog by remember { mutableStateOf(false) }
    var emojiOpen by remember { mutableStateOf(false) }
    var loadFailed by remember { mutableStateOf(false) }
    // 上一句没发出去时的原文和气泡 id：输入保留、可以一键重试且不重复气泡。
    var failedText by remember { mutableStateOf<String?>(null) }
    var failedBubbleId by remember { mutableStateOf<Long?>(null) }
    var failedQuoteId by remember { mutableStateOf<Long?>(null) }
    // 发送幂等键（0.1.9）：每次新发送生成 UUID，失败重试/手动重发
    // 同一句复用同一键，后端查重不重复落消息；成功后清空。
    var pendingClientMsgId by remember { mutableStateOf("") }
    var pendingClientMsgText by remember { mutableStateOf("") }
    // 0.0.20 长按菜单与引用回复。
    var quoteTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var menuTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var deleteTarget by remember { mutableStateOf<ChatMessage?>(null) }
    var regenerating by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    suspend fun loadMessages() {
        loading = true
        loadFailed = false
        runCatching { Api.messages(character.id, limit = PAGE_SIZE) }
            .onSuccess { loaded ->
                messages.clear()
                // 开场白只进小剧场：日常永远不渲染 msg_type=opening，
                // 旧数据里已落库的开场白同样隐藏，不再显示场景引子卡。
                messages.addAll(loaded.filter { it.msgType != "opening" })
                hasMore = loaded.size >= PAGE_SIZE
            }
            .onFailure {
                loadFailed = true
                showMessage(friendlyError(it, t("消息加载失败。")))
            }
        loading = false
    }

    // 上滑到顶附近时取更早一页，拼到最前面；游标是最旧一条的 id。
    suspend fun loadOlder() {
        if (loadingOlder || !hasMore) return
        val cursor = messages.firstOrNull { it.id > 0 }?.id ?: return
        loadingOlder = true
        runCatching { Api.messages(character.id, limit = PAGE_SIZE, beforeId = cursor) }
            .onSuccess { older ->
                val fresh = older.filter { it.msgType != "opening" }
                messages.addAll(0, fresh)
                hasMore = older.size >= PAGE_SIZE
            }
            .onFailure { showMessage(friendlyError(it, t("更早的消息没加载出来，再上滑试试。"))) }
        loadingOlder = false
    }

    LaunchedEffect(character.id) {
        runCatching { Api.settings() }.onSuccess { ttsGate.settings = it }
        loadMessages()
        // 进对话也检查自动日记（后端保证每天最多一篇、失败不重试），静默后台跑。
        launch { runCatching { Api.diariesAutoCheck() } }
        // 0.1.0：后台预加载场景单，点进小剧场秒开。
        Api.prefetchTheaterScenes(character.id)
    }
    // 倒序布局下 index 越大越靠上（越旧）：滑到接近最旧处就预取上一页。
    LaunchedEffect(listState, hasMore, loadingOlder) {
        snapshotFlow {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= info.totalItemsCount - 5 && info.totalItemsCount > 0
        }.collect { nearTop ->
            if (nearTop) loadOlder()
        }
    }
    // 键盘高度/贴底/流式上屏/新消息滚动 effect 抽到
    // ChatScrollEffects（0.1.17 寄存器拆分）。
    val lastMessageId = messages.lastOrNull()?.id
    ChatScrollEffects(
        listState = listState,
        gate = chatGate,
        streamBuffer = streamBuffer,
        sending = sending,
        lastMessageId = lastMessageId,
    )

    fun send(retry: Boolean = false) {
        val text = if (retry) failedText?.trim().orEmpty() else input.trim()
        if (text.isEmpty() || sending) return
        // 重试或手动重发同一句时，先撤掉上次失败的气泡，避免重复两条。
        if (failedText == text) {
            failedBubbleId?.let { id -> messages.removeAll { it.id == id } }
            failedText = null
            failedBubbleId = null
        }
        // 0.1.13：发送后 emoji 面板不收起，可连发。
        // 0.1.1：点发送立即清空输入框、消息立即上屏；失败再回填。
        if (!retry) input = ""
        val bubbleId = -System.nanoTime()
        val quote = if (retry) {
            messages.firstOrNull { it.id == failedQuoteId } ?: quoteTarget
        } else {
            quoteTarget
        }
        quoteTarget = null
        messages.add(
            ChatMessage(
                id = bubbleId, kind = "daily", role = "user",
                content = text, level = "L0", createdAt = java.time.Instant.now().toString(),
                quoteContent = quote?.content.orEmpty(),
                quoteRole = quote?.role.orEmpty(),
            )
        )
        val clientMsgId = if (pendingClientMsgText == text && pendingClientMsgId.isNotBlank()) {
            pendingClientMsgId
        } else {
            java.util.UUID.randomUUID().toString().also {
                pendingClientMsgId = it
                pendingClientMsgText = text
            }
        }
        sending = true
        chatGate.streamingText = ""
        streamBuffer.latest = ""
        scope.launch {
            runCatching {
                Api.chat(character.id, text, quote?.id?.takeIf { it > 0 }, clientMsgId) {
                    // delta 只进缓冲，上屏由节拍协程合并刷（0.1.17）。
                    streamBuffer.latest = it
                }
            }
                .onSuccess { result ->
                    val reply = result.reply
                    if (reply.isBlank()) {
                        // 空回复按失败处理：不加空气泡，输入保留可重试。
                        failedText = text
                        failedBubbleId = bubbleId
                        failedQuoteId = quote?.id
                        if (input.isBlank()) input = text
                        showMessage("${character.name}这次没说出话来。你的话还留着，再试一次。")
                    } else {
                        // 用后端真实 id 回填气泡，长按菜单才能操作刚发的消息。
                        val idx = messages.indexOfFirst { it.id == bubbleId }
                        if (idx >= 0 && result.userMessageId > 0) {
                            messages[idx] = messages[idx].copy(id = result.userMessageId)
                        }
                        quoteTarget = null
                        failedQuoteId = null
                        pendingClientMsgId = ""
                        pendingClientMsgText = "" 
                        messages.add(
                            ChatMessage(
                                id = if (result.replyMessageId > 0) {
                                    result.replyMessageId
                                } else {
                                    -System.nanoTime()
                                },
                                kind = "daily", role = "assistant",
                                content = reply, level = "L0", createdAt = java.time.Instant.now().toString(),
                            )
                        )
                        // 多语音档：每条回复自动备好语音（偶尔档只给主动消息，
                        // 在启动/唤醒检查里备）。失败静默，文字始终在。
                        val replyId = messages.lastOrNull()?.id ?: -1L
                        val ttsSettings = ttsGate.settings
                        if (ttsSettings != null && ttsSettings.ttsApiKeySet &&
                            replyId > 0 &&
                            shouldAutoVoice(ttsSettings.ttsFrequency, proactive = false)
                        ) {
                            scope.launch {
                                runCatching {
                                    Tts.ensureAudio(
                                        chatContext, ttsSettings,
                                        character.id, character.voiceId, reply,
                                    )
                                    Tts.markVoiced(chatContext, replyId)
                                    ttsGate.voicedTick++
                                }
                            }
                        }
                        // 成功才清空，而且只清刚发出去的那句；
                        // 发送期间新打的字保留不动。
                        if (input.trim() == text) input = ""
                        if (result.streamTruncated) {
                            showMessage(t("回复中途断了，已保留出到的部分；长按这条可以重新生成。"))
                        }
                    }
                }
                .onFailure { e ->
                    failedText = text
                    failedBubbleId = bubbleId
                    failedQuoteId = quote?.id
                    // 失败不清空输入：原文留着，点重试或直接再发都可以。
                    if (input.isBlank()) input = text
                    if (e is ApiException && e.code == "no_api_key") {
                        showMessage(t("还没填模型密钥，先去「我」里填一下。你的话还留着。"))
                        onNeedModelSettings()
                    } else {
                        showMessage(friendlyError(e, "${character.name}没回上，再试一次。"))
                    }
                }
            sending = false
            chatGate.streamingText = ""
            streamBuffer.latest = ""
        }
    }

    // emoji 面板与键盘二选一（0.1.17）：面板开着时不吃 imePadding，
    // 面板自己占键盘位（在输入框下方）；面板关着才 imePadding
    // 让输入框骑在键盘上方。以前面板在输入框上方+imePadding，
    // 面板和键盘同时显示、输入框被夹在中间（验收问题）。
    Column(
        if (emojiOpen) Modifier.fillMaxSize()
        else Modifier.fillMaxSize().imePadding()
    ) {
        // 0.0.22：顶栏/气泡行/底部输入区拆为独立 Composable，
        // ChatScreen 原 177 寄存器，防同类 VerifyError 风险。
        ChatHeader(
            character = character,
            menuOpen = menuOpen,
            onMenuOpenChange = { menuOpen = it },
            onBack = onBack,
            // 0.1.0：闪退根因是寄存器越界（0.0.22 已拆分治根），
            // 菜单 180ms 人为延迟去掉，点完立刻导航。
            onOpenJournal = { onOpenJournal() },
            onOpenTheater = { onOpenTheater() },
            onClearMessages = { clearDialog = true },
            onOpenHeart = onOpenHeart,
            onOpenProfile = onOpenProfile,
        )

        Box(Modifier.weight(1f)) {
            // 沉浸底：角色名字的柔光圆
            Box(
                Modifier.align(Alignment.TopCenter).padding(top = 40.dp)
                    .size(240.dp).clip(CircleShape)
                    .background(Palette.AccentSoft.copy(alpha = 0.45f))
            )
            if (loading) {
                LoadingRow(t("正在翻你们的聊天…"))
            } else if (loadFailed && messages.isEmpty()) {
                Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        t("聊天没能打开。"),
                        style = MaterialTheme.typography.bodyLarge, color = Palette.Muted,
                    )
                    Spacer(Modifier.height(14.dp))
                    OutlinedButton(onClick = { scope.launch { loadMessages() } }) {
                        Text(t("重新加载"))
                    }
                }
            } else if (messages.isEmpty()) {
                Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Avatar(character.name, character.avatarPath, size = 72)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        t("和${character.name}的第一句话，从你开始。"),
                        style = MaterialTheme.typography.bodyLarge, color = Palette.Muted,
                    )
                }
            } else {
                // 行构建：时间分隔按相邻消息判断，分页拼接后整表重算，
                // 边界处不重复不丢失。只在消息集合变化时重算。
                // B批：derivedStateOf 只在 messages 本身变化时重算行，
                // 打字触发的重组不再每键全量 fold 哈希；重新生成原地换
                // content 也会触发重算，不再显示旧气泡（0.0.21 根因）。
                val rows by remember {
                    derivedStateOf {
                    val now = System.currentTimeMillis()
                    val out = mutableListOf<ChatRow>()
                    var prevMillis: Long? = null
                    for (msg in messages) {
                        val millis = parseMessageTimeMillis(msg.createdAt)
                        val label = timeSeparatorLabel(prevMillis, millis, now)
                        if (label != null) {
                            out.add(ChatRow("time-" + msg.id, label, null))
                        }
                        out.add(ChatRow("msg-" + msg.id, null, msg))
                        if (millis != null) prevMillis = millis
                    }
                    out.asReversed()
                    }
                }
                LazyColumn(
                    state = listState,
                    // 倒序布局：进屏直接停在最新消息，不动画滚过历史（0.0.19）。
                    reverseLayout = true,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item(key = "bottom-spacer") { Spacer(Modifier.height(6.dp)) }
                    if (sending) {
                        item(key = "sending") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                BubbleAvatar(character)
                                Spacer(Modifier.width(8.dp))
                                Box(
                                    Modifier.clip(RoundedCornerShape(18.dp))
                                        .background(Palette.Card)
                                        .padding(horizontal = 14.dp, vertical = 10.dp)
                                ) {
                                    Text(chatGate.streamingText.ifBlank { t("${character.name}正在想…") }, color = if (chatGate.streamingText.isBlank()) Palette.Muted else Palette.Ink,
                                        style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                    itemsIndexed(rows, key = { _, row -> row.key }) { _, row ->
                        ChatRowItem(
                            character = character,
                            row = row,
                            onLongClick = { menuTarget = it },
                            voiced = row.msg?.let {
                                ttsGate.voicedTick
                                Tts.isVoiced(chatContext, it.id)
                            } ?: false,
                            voiceBusy = ttsGate.busyId == row.msg?.id,
                            voicePlaying = ttsGate.playingId == row.msg?.id,
                            onVoiceClick = { msg ->
                                val s = ttsGate.settings
                                if (s == null || !s.ttsApiKeySet) {
                                    showMessage(
                                        t("还没配语音。去「我 → 聊天偏好 → TA 的声音」填好服务商和密钥，文字不受影响。"),
                                    )
                                } else if (ttsGate.busyId == null) {
                                    ttsGate.busyId = msg.id
                                    scope.launch {
                                        runCatching {
                                            Tts.ensureAudio(
                                                chatContext, s, character.id,
                                                character.voiceId, msg.content,
                                            )
                                        }.onSuccess { file ->
                                            Tts.markVoiced(chatContext, msg.id)
                                            ttsGate.voicedTick++
                                            ttsGate.playingId = msg.id
                                            runCatching {
                                                Tts.togglePlay(file, "msg-${msg.id}") {
                                                    if (ttsGate.playingId == msg.id) {
                                                        ttsGate.playingId = null
                                                    }
                                                }
                                            }.onFailure {
                                                ttsGate.playingId = null
                                                showMessage(t("语音播放失败，文字还在。"))
                                            }
                                            if (Tts.playingKey.isEmpty()) {
                                                ttsGate.playingId = null
                                            }
                                        }.onFailure { e ->
                                            showMessage(
                                                friendlyError(
                                                    e,
                                                    t("语音合成失败，文字还在，稍后再点一次。"),
                                                ),
                                            )
                                        }
                                        ttsGate.busyId = null
                                    }
                                }
                            },
                        )
                    }
                    if (loadingOlder || hasMore) {
                        item(key = "older-hint") {
                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Text(
                                    if (loadingOlder) t("正在翻更早的聊天…") else t("上滑看更早的聊天"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Palette.Muted,
                                )
                            }
                        }
                    }
                }
            }
        }

        ChatBottomBar(
            character = character,
            emojiOpen = emojiOpen,
            keyboardHeightPx = chatGate.keyboardHeightPx,
            input = input,
            onInputChange = { input = it },
            onToggleEmoji = { emojiOpen = !emojiOpen },
            onAppendEmoji = { input += it },
            onBackspace = {
                // 按码点退格，组合 emoji 不劈一半（简化：删末尾码点）。
                if (input.isNotEmpty()) {
                    val end = input.offsetByCodePoints(input.length, -1)
                    input = input.substring(0, end)
                }
            },
            onInputFocused = { emojiOpen = false },
            failedText = failedText,
            sending = sending,
            onRetry = { send(retry = true) },
            quoteTarget = quoteTarget,
            onClearQuote = { quoteTarget = null },
            onSend = { send() },
        )
    }


    if (clearDialog) {
        ClearMessagesDialog(
            character = character,
            onDismiss = { clearDialog = false },
            onCleared = { deleted ->
                clearDialog = false
                scope.launch { loadMessages() }
                showMessage("已清理 $deleted 条聊天记录。")
            },
            showMessage = showMessage,
        )
    }

    // 长按消息菜单（0.0.20）：引用 / 让TA记住这句 / 重新生成 / 删除 / 复制。
    menuTarget?.let { target ->
        val isAssistant = target.role == "assistant"
        val items = buildList {
            add(ThemedMenuItem("↩", t("引用")) {
                menuTarget = null
                quoteTarget = target
            })
            add(ThemedMenuItem("📌", "让${character.pronoun}记住这句") {
                menuTarget = null
                if (target.id <= 0) {
                    showMessage(t("这条还没存好，稍后再试。"))
                } else {
                    scope.launch {
                        runCatching { Api.rememberMessage(character.id, target.id) }
                            .onSuccess { showMessage(t("记住了，这句不会淡忘。")) }
                            .onFailure { showMessage(friendlyError(it, t("没能记住，再试一次。"))) }
                    }
                }
            })
            if (isAssistant) {
                add(ThemedMenuItem("↻", if (regenerating) t("重新生成中…") else t("重新生成")) {
                    if (regenerating) return@ThemedMenuItem
                    menuTarget = null
                    if (target.id <= 0) {
                        showMessage(t("这条还没存好，稍后再试。"))
                    } else {
                        regenerating = true
                        scope.launch {
                            runCatching { Api.regenerateMessage(character.id, target.id) }
                                .onSuccess { newReply ->
                                    val idx = messages.indexOfFirst { it.id == target.id }
                                    when {
                                        idx >= 0 && newReply.isNotBlank() -> {
                                            messages[idx] =
                                                messages[idx].copy(content = newReply)
                                            showMessage(t("换了一句。"))
                                        }
                                        // 没真换上就不报喜，原文保留。
                                        else -> showMessage(t("重新生成没成功，原来的还在。"))
                                    }
                                }
                                .onFailure {
                                    showMessage(friendlyError(it, t("重新生成没成功，原来的还在。")))
                                }
                            regenerating = false
                        }
                    }
                })
            }
            add(ThemedMenuItem("🗑", t("删除")) {
                menuTarget = null
                deleteTarget = target
            })
            add(ThemedMenuItem("⧉", t("复制")) {
                menuTarget = null
                clipboard.setText(AnnotatedString(target.content))
                showMessage(t("已复制。"))
            })
        }
        ChatLongPressMenu(items = items, onDismiss = { menuTarget = null })
    }

    deleteTarget?.let { target ->
        ConfirmDialog(
            title = t("删除这条消息？"),
            text = t("删掉后聊天记录里就看不到了。"),
            confirmLabel = t("删除"),
            danger = true,
            onDismiss = { deleteTarget = null },
            onConfirm = {
                deleteTarget = null
                if (target.id <= 0) {
                    messages.removeAll { it.id == target.id }
                } else {
                    scope.launch {
                        runCatching { Api.deleteMessage(character.id, target.id) }
                            .onSuccess { messages.removeAll { it.id == target.id } }
                            .onFailure { showMessage(friendlyError(it, t("删除没成功，再试一次。"))) }
                    }
                }
            },
        )
    }
}

/**
 * 聊天滚动/流式 effect（0.1.17 从 ChatScreen 抽出，寄存器拆分）：
 * 四个 effect 的 key 与判断与抽出前逐字一致，状态读写换成 gate 字段。
 */
@Composable
private fun ChatScrollEffects(
    listState: LazyListState,
    gate: ChatStreamGate,
    streamBuffer: StreamBuffer,
    sending: Boolean,
    lastMessageId: Long?,
) {
    // 键盘高度记一份：emoji 面板占键盘位时按这个高度占位，
    // 键盘↔面板切换输入框不上下跳（0.1.17）。
    val density = LocalDensity.current
    // WindowInsets.ime 是 @Composable 属性，必须在组合上下文先取好，
    // 不能在 snapshotFlow lambda 里读（0.1.17 构建修复）。
    val imeInsets = WindowInsets.ime
    LaunchedEffect(Unit) {
        snapshotFlow { imeInsets.getBottom(density) }.collect { bottom ->
            if (bottom > 0) gate.keyboardHeightPx = bottom
        }
    }
    // 滚动与流式解耦（0.1.17）：贴底才跟随，上滑看历史不拽回。
    // 以前每个 delta 都 animateScrollToItem(0)，动画互相打架，
    // 用户上滑也会被一帧帧拽回底部。
    LaunchedEffect(listState) {
        snapshotFlow {
            isChatNearBottom(
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
            )
        }.collect { near -> gate.stickToBottom = near }
    }
    // 流式上屏节拍：缓冲里的最新累计文本每 50ms 刷一次上屏，
    // delta 多密都只重组这么多次；贴底时顺手钉住底部（瞬时滚动，
    // 不用动画，免得和气泡长高打架）。
    LaunchedEffect(sending) {
        if (!sending) return@LaunchedEffect
        while (true) {
            delay(STREAM_FLUSH_INTERVAL_MS)
            val latest = streamBuffer.latest
            if (latest != gate.streamingText) {
                gate.streamingText = latest
                if (gate.stickToBottom) {
                    runCatching { listState.scrollToItem(0) }
                }
            }
        }
    }
    // 只有底部来了新消息（自己发的/她回的）才滚到底；
    // 进屏靠倒序布局直接停在最新消息，绝不动画滚过整段历史。
    // 自己发送（sending 变 true）永远滚到底；回复到达只在贴底时跟。
    LaunchedEffect(lastMessageId, sending) {
        if (gate.firstBottom) {
            gate.firstBottom = false
            return@LaunchedEffect
        }
        if (sending || gate.stickToBottom) {
            runCatching { listState.animateScrollToItem(0) }
        }
    }
}

/** 聊天顶栏（0.0.22 从 ChatScreen 拆出，纯 UI）。 */
@Composable
private fun ChatHeader(
    character: CharacterItem,
    menuOpen: Boolean,
    onMenuOpenChange: (Boolean) -> Unit,
    onBack: () -> Unit,
    onOpenJournal: () -> Unit,
    onOpenTheater: () -> Unit,
    onClearMessages: () -> Unit = {},
    onOpenHeart: () -> Unit = {},
    onOpenProfile: () -> Unit = {},
) {
    var heartOpen by remember(character.id) { mutableStateOf(0) }
    LaunchedEffect(character.id) {
        runCatching { Api.hearts(character.id) }
            .onSuccess { list -> heartOpen = list.count { it.status == "open" } }
    }
    // 顶部（设计稿）：名字居中、无头像，副标题状态居中；
    // 返回在左，心事/菜单在右，功能不变。中间列左右对称留白
    // （右侧两个图标更宽），名字长也不会钻到图标底下、仍真居中。
    val subtitle = listOfNotNull(
        character.statusLine.ifBlank { character.relationship }
            .takeIf { it.isNotBlank() },
        character.routineStatus.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
        Text(
            "‹", style = MaterialTheme.typography.headlineMedium, color = Palette.Accent,
            modifier = Modifier.align(Alignment.CenterStart)
                .clickable { onBack() }.padding(end = 10.dp),
        )
        Column(
            Modifier.align(Alignment.Center).padding(horizontal = 76.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                character.name,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(
                    t(subtitle),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically) {
          Box {
            Text(
                "✉", style = MaterialTheme.typography.titleLarge, color = Palette.Muted,
                modifier = Modifier.clickable { onOpenHeart() }.padding(6.dp),
            )
            if (heartOpen > 0) {
                Box(
                    Modifier.align(Alignment.TopEnd).size(8.dp).clip(CircleShape)
                        .background(Color(0xFFD95F4B))
                )
            }
          }
          Box {
            Text(
                "···", style = MaterialTheme.typography.titleLarge, color = Palette.Muted,
                modifier = Modifier.clickable { onMenuOpenChange(true) }.padding(6.dp),
            )
            ThemedMenu(
                expanded = menuOpen,
                onDismiss = { onMenuOpenChange(false) },
                items = listOf(
                    // 0.0.21：先关菜单、等弹窗退出动画走完再导航。
                    // 同一帧关菜单+切页会让弹窗锚点随聊天页一起被
                    // 销毁，荣耀机上点「进入小剧场」直接闪退。
                    ThemedMenuItem("📖", "${character.name}的手账") {
                        onMenuOpenChange(false)
                        onOpenJournal()
                    },
                    ThemedMenuItem("👤", t("角色资料")) {
                        onMenuOpenChange(false)
                        onOpenProfile()
                    },
                    ThemedMenuItem("🎭", t("进入小剧场")) {
                        onMenuOpenChange(false)
                        onOpenTheater()
                    },
                    ThemedMenuItem("🗑", t("清理聊天记录")) {
                        onMenuOpenChange(false)
                        onClearMessages()
                    },
                ),
            )
          }
        }
    }
}

/**
 * 气泡旁头像（设计稿）：复用现有 Avatar，外圈加一圈细边，
 * 不改 Components。36dp 外框含 1dp 细边，头像仍 34dp。
 */
@Composable
private fun BubbleAvatar(character: CharacterItem) {
    // Avatar 本体已带细边+内环（0.2.6 对话页批），这里不再叠第二圈。
    Avatar(character.name, character.avatarPath, size = 36)
}

/** 聊天单行：时间分隔或一条气泡（0.0.22 从 ChatScreen 拆出）。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatRowItem(
    character: CharacterItem,
    row: ChatRow,
    onLongClick: (ChatMessage) -> Unit,
    voiced: Boolean = false,
    voiceBusy: Boolean = false,
    voicePlaying: Boolean = false,
    onVoiceClick: (ChatMessage) -> Unit = {},
) {
    val msg = row.msg
    if (msg == null) {
        // 时间分隔轻量化（设计稿）：居中小字浅色，不再套胶囊底，
        // 只留一点上下留白，看清上次聊到几点、这次几点开始即可。
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(
                t(row.timeLabel.orEmpty()),
                style = MaterialTheme.typography.labelSmall,
                color = Palette.Muted.copy(alpha = 0.75f),
                modifier = Modifier.padding(vertical = 2.dp),
            )
        }
    } else {
        val mine = msg.role == "user"
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
            verticalAlignment = Alignment.Top,
        ) {
            if (!mine) {
                BubbleAvatar(character)
                Spacer(Modifier.width(8.dp))
            }
            Box(
                Modifier.widthIn(max = 290.dp)
                    // 主题包气泡形状/颜色（默认 tail 18 + 现有配色）。
                    .clip(bubbleShape(mine))
                    .background(if (mine) Palette.OwnBubble else Palette.OtherBubble)
                    .combinedClickable(
                        onClick = {},
                        onLongClick = { onLongClick(msg) },
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Column {
                    if (msg.quoteContent.isNotBlank()) {
                        Box(
                            Modifier.clip(RoundedCornerShape(10.dp))
                                .background(Palette.AccentSoft.copy(alpha = 0.65f))
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                (if (msg.quoteRole == "assistant") {
                                    character.name
                                } else {
                                    t("我")
                                }) + "：" + msg.quoteContent,
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.Muted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                    // 星号兜底（B批）：TA 的消息剥残留标记，你自己打的原样保留。
                    Text(
                        if (mine) msg.content else stripAsteriskMarkers(msg.content),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    // 语音消息（0.4.0）：TA 的消息可点开听，文字始终保留；
                    // 已带语音的显示语音条，没带的点「听 TA 说」现合成（有缓存不重复计费）。
                    if (!mine && msg.content.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(Palette.AccentSoft.copy(alpha = 0.7f))
                                .clickable { onVoiceClick(msg) }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                when {
                                    voiceBusy -> "…"
                                    voicePlaying -> "⏸"
                                    else -> "▶"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = Palette.Accent,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                when {
                                    voiceBusy -> t("正在合成语音…")
                                    voicePlaying -> t("正在播放，点一下停")
                                    voiced -> t("语音 · 点开听")
                                    else -> t("听 TA 说")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = Palette.Accent,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 聊天底部：重试/引用条/输入框/emoji 面板（0.0.22 从 ChatScreen 拆出）。
 * 0.1.17：emoji 面板在输入框下方占键盘位，与键盘二选一——
 * 开面板收键盘并清焦点（清焦点后点输入框才会重新聚焦，
 * 触发切回键盘收面板；不清焦点时输入框一直是聚焦态，
 * 点它不触发 focus 变化，面板和键盘会同时在，验收问题根因）；
 * 发送不收面板，可连发。
 */
@Composable
private fun ChatBottomBar(
    character: CharacterItem,
    emojiOpen: Boolean,
    keyboardHeightPx: Int,
    input: String,
    onInputChange: (String) -> Unit,
    onToggleEmoji: () -> Unit,
    onAppendEmoji: (String) -> Unit,
    onBackspace: () -> Unit,
    onInputFocused: () -> Unit,
    failedText: String?,
    sending: Boolean,
    onRetry: () -> Unit,
    quoteTarget: ChatMessage?,
    onClearQuote: () -> Unit,
    onSend: () -> Unit,
) {
    if (failedText != null && !sending) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                t("上一句没发出去，输入还留着。"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = { onRetry() }) { Text(t("重试发送")) }
        }
    }

    quoteTarget?.let { quote ->
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Palette.AccentSoft)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                t("引用") + (if (quote.role == "assistant") character.name else t("我")) +
                    "：「" + quote.content + "」",
                style = MaterialTheme.typography.bodySmall,
                color = Palette.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                "✕", color = Palette.Muted,
                modifier = Modifier.clickable { onClearQuote() }.padding(start = 8.dp),
            )
        }
    }

    Row(
        Modifier.fillMaxWidth()
            // 面板开着时导航栏垫高归面板（在它下面），输入行不再垫，
            // 免得输入框和面板之间多一条空隙。
            .then(if (emojiOpen) Modifier else Modifier.navigationBarsPadding())
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val keyboard = LocalSoftwareKeyboardController.current
        val focusManager = LocalFocusManager.current
        Text(
            "☺", style = MaterialTheme.typography.titleLarge, color = Palette.Muted,
            modifier = Modifier.clickable {
                if (!emojiOpen) {
                    keyboard?.hide()
                    focusManager.clearFocus()
                }
                onToggleEmoji()
            }.padding(6.dp),
        )
        Spacer(Modifier.width(6.dp))
        OutlinedTextField(
            value = input,
            onValueChange = { onInputChange(it) },
            modifier = Modifier.weight(1f).onFocusChanged {
                // 微信式：点输入框切回输入法，收起 emoji 面板。
                if (it.isFocused) {
                    onInputFocused()
                    keyboard?.show()
                }
            },
            placeholder = { Text(t("和${character.name}说点什么…"), color = Palette.Muted) },
            shape = RoundedCornerShape(22.dp),
            maxLines = 4,
            colors = themedFieldColors(),
        )
        Spacer(Modifier.width(10.dp))
        Button(
            onClick = { onSend() },
            enabled = input.isNotBlank() && !sending,
            colors = ButtonDefaults.buttonColors(
                containerColor = Palette.WeChatGreen,
                contentColor = Color.White,
            ),
            shape = RoundedCornerShape(22.dp),
        ) { Text(t("发送")) }
    }

    if (emojiOpen) {
        // 面板占键盘位：高度至少与刚收起的键盘一样高（没开过键盘
        // 就用面板自然高度），切换时输入框位置不跳。
        val density = LocalDensity.current
        val minHeight = with(density) { keyboardHeightPx.toDp() }
        Box(
            Modifier.fillMaxWidth()
                .heightIn(min = minHeight)
                .background(Palette.Card)
                .navigationBarsPadding()
        ) {
            EmojiPanel(onPick = onAppendEmoji, onBackspace = onBackspace)
        }
    }
}

/** 长按菜单弹窗（0.0.22 从 ChatScreen 拆出）。 */
@Composable
private fun ChatLongPressMenu(items: List<ThemedMenuItem>, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = Palette.Card),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(vertical = 6.dp)) {
                items.forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider(color = Palette.Line)
                    Row(
                        Modifier.fillMaxWidth().clickable { item.onClick() }
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(item.icon, style = MaterialTheme.typography.bodyLarge)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            t(item.label),
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (item.label == "删除" || item.label == t("删除")) Palette.Danger else Palette.Ink,
                        )
                    }
                }
            }
        }
    }
}
