package com.tazai.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.tazai.app.core.AppLock
import com.tazai.app.core.LocalServer
import com.tazai.app.data.Api
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.friendlyError
import com.tazai.app.data.Tts
import com.tazai.app.data.modelProfilesReady
import com.tazai.app.data.shouldAutoVoice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private sealed interface Route {
    data object Tabs : Route
    data class Chat(val character: CharacterItem) : Route
    data class Theater(val character: CharacterItem) : Route
    data class Journal(val character: CharacterItem) : Route
    data class Memory(val character: CharacterItem) : Route
    data class World(val character: CharacterItem) : Route
    data class Profile(val character: CharacterItem) : Route
    data class Regex(val character: CharacterItem) : Route
    data class Diary(val character: CharacterItem) : Route
    data class StatusFields(val character: CharacterItem) : Route
    data class Anniversaries(val character: CharacterItem) : Route
    data class Unlock(val character: CharacterItem) : Route
    data class Heart(val character: CharacterItem) : Route
    data object Create : Route
    data object Import : Route
    data class Settings(val page: SettingsPage, val section: String = "") : Route
    // 隐私政策（0.3.0）：「我」页关于组入口，内嵌离线页，返回弹栈回「我」。
    data object Privacy : Route
}

private enum class Tab(val label: String, val icon: String) {
    Chat("对话", "💬"),
    Journal("手账", "📖"),
    Me("我", "👤"),
}

@Composable
fun TazaiApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var serverReady by remember { mutableStateOf(false) }
    var serverError by remember { mutableStateOf<String?>(null) }
    var retryingServer by remember { mutableStateOf(false) }
    var characters by remember { mutableStateOf<List<CharacterItem>>(emptyList()) }
    var loadingCharacters by remember { mutableStateOf(true) }
    // 角色加载失败的明确报错：失败绝不能装成「还没有角色」的空列表。
    var charactersError by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableStateOf(Tab.Chat) }
    var route by remember { mutableStateOf<Route>(Route.Tabs) }
    // 返回栈（0.0.19）：记住从哪来，返回就回哪去。
    // 聊天→手账返回回聊天；底部导航→手账返回回列表；手账→剧场返回回手账。
    // 例外：聊天页本身返回只回对话列表（见 goBack），不按来源栈退。
    var backStack by remember { mutableStateOf<List<Route>>(emptyList()) }
    // 应用锁：设过 PIN 且超过自动锁定宽限才锁屏（0.1.17：切后台时刻
    // 落盘，进程被杀冷启动也按真实后台时长判断，未满宽限不重锁）。
    var locked by remember { mutableStateOf(AppLock.shouldLockNow(context)) }
    // 0.1.13 全局外观 + 0.1.15 字号/主题：启动先读本机选择上色，
    // 主题列表等本地服务起来后再拉（见下方 LaunchedEffect）。
    remember {
        ThemeStore.initFromPrefs(context)
        LangStore.init(context)
        true
    }
    var proactiveChecked by remember { mutableStateOf(false) }
    // 0.1.16 首次引导：存量用户（已有角色或已配模型）直接标记完成不打扰；
    // 全新安装走四步引导。0.2.2：没密钥也能先导入/看手账/逛场景，
    // 补配提醒只在真需要模型时（发送消息）出现，关掉后不再反复弹。
    var showOnboarding by remember { mutableStateOf(false) }
    var onboardingChecked by remember { mutableStateOf(false) }
    var modelReady by remember { mutableStateOf<Boolean?>(null) }
    var showModelPrompt by remember { mutableStateOf(false) }

    fun showMessage(text: String) {
        scope.launch { snackbar.showSnackbar(t(text)) }
    }

    // 刷新代次：切 tab、回前台、导入后都会触发刷新，多个请求可能
    // 同时在飞。只认最后发起的那次结果，先发起后回来的旧结果
    // （比如导入前那次）绝不能盖掉新列表，这就是导入后列表
    // 「闪回旧样子」的竞态根源。
    var reloadGeneration by remember { mutableStateOf(0) }
    // 刷新节流去重（0.1.17）：切 tab / 回前台这类环境刷新，
    // 上次刚刷完（4 秒内）就不再重复请求；已有一次在飞时环境刷新
    // 直接合并掉。force=true 的是数据刚变过的明确刷新（导入/新建/
    // 删除/重试/启动检查发了消息），不受节流影响；force 撞上在飞的
    // 旧刷新时排队补刷一次，保证不拿变更前的数据当最新。
    var reloadInFlight by remember { mutableStateOf(false) }
    var reloadQueuedForce by remember { mutableStateOf(false) }
    var lastReloadFinishedAt by remember { mutableStateOf(0L) }

    suspend fun reloadCharacters(force: Boolean = false) {
        if (reloadInFlight) {
            if (force) reloadQueuedForce = true
            return
        }
        if (!force && !loadingCharacters && charactersError == null &&
            System.currentTimeMillis() - lastReloadFinishedAt < 4_000L
        ) {
            return
        }
        reloadInFlight = true
        try {
            do {
                reloadQueuedForce = false
                val generation = ++reloadGeneration
                var failureMessage: String? = null
                runCatching { Api.characters() }
                    .onSuccess {
                        if (generation != reloadGeneration) return@onSuccess
                        characters = it
                        charactersError = null
                    }
                    .onFailure {
                        if (generation != reloadGeneration) return@onFailure
                        // 已有列表时保留列表只提示；列表为空时把错误摆到页面上，
                        // 和真正的空列表明确区分，免得误以为角色没了。
                        val message = friendlyError(it, t("角色加载失败。"))
                        failureMessage = message
                        if (characters.isEmpty()) {
                            charactersError = message
                        } else {
                            showMessage(message)
                        }
                    }
                if (generation == reloadGeneration) {
                    loadingCharacters = false
                    lastReloadFinishedAt = System.currentTimeMillis()
                    // 加载失败记一笔运行日志方便排查；后台记，不拖住页面，
                    // 记不上也不叠加报错（logEventAsync 内部吞错并脱敏）。
                    failureMessage?.let {
                        Api.logEventAsync("characters_load_failed", "角色加载失败：$it")
                    }
                }
            } while (reloadQueuedForce)
        } finally {
            reloadInFlight = false
        }
    }

    suspend fun startLocalServer() {
        val code = withContext(Dispatchers.IO) {
            runCatching { LocalServer.ensureStarted(context) }.getOrElse { -99 }
        }
        if (code != 0) {
            serverError = "本地服务没能启动（错误码 $code）。"
            return
        }
        if (!Api.waitHealthy()) {
            serverError = t("本地服务启动超时。")
            return
        }
        serverError = null
        serverReady = true
        // 上次闪退的堆栈上报到运行日志（脱敏在 logEvent 内），报完删文件。
        runCatching {
            val crashFile = java.io.File(context.filesDir, "crash.log")
            if (crashFile.exists()) {
                val trace = crashFile.readText().take(4000)
                // 等日志真写进后端再删文件：旧写法先删再异步记，
                // 若紧接着又闪退（如启动自动检查更新弹窗崩溃环），
                // 堆栈可能还没落库就丢了。记失败保留文件下次启动再报。
                if (trace.isBlank() ||
                    Api.logEvent("app_crash", "上次闪退堆栈：$trace", maxLength = 4_200)
                ) {
                    crashFile.delete()
                }
            }
        }
        reloadCharacters(force = true)
    }

    LaunchedEffect(Unit) { startLocalServer() }

    // 首次引导判定：服务就绪、角色加载完后查一次。
    LaunchedEffect(serverReady, loadingCharacters) {
        if (!serverReady || loadingCharacters || onboardingChecked) return@LaunchedEffect
        onboardingChecked = true
        val prefs = context.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
        val profiles = runCatching { Api.modelProfiles() }.getOrDefault(emptyList())
        modelReady = modelProfilesReady(profiles)
        if (prefs.getBoolean("onboarding_done", false)) return@LaunchedEffect
        if (characters.isNotEmpty() || modelReady == true) {
            prefs.edit().putBoolean("onboarding_done", true).apply()
        } else {
            showOnboarding = true
        }
    }

    // 回到对话/列表时刷新模型就绪状态（补配完回来提醒自动消失）。
    LaunchedEffect(route) {
        if (serverReady && (route == Route.Tabs || route is Route.Chat)) {
            runCatching { Api.modelProfiles() }
                .onSuccess { modelReady = modelProfilesReady(it) }
        }
    }

    // 打开聊天即已读：游标推到最新日常消息，本地列表先清红点
    // （回列表刷新节流时也不会闪回旧未读）；失败静默，下次打开再推。
    LaunchedEffect(route) {
        val chat = route as? Route.Chat ?: return@LaunchedEffect
        if (characters.any { it.id == chat.character.id && it.unreadCount > 0 }) {
            characters = characters.map {
                if (it.id == chat.character.id) it.copy(unreadCount = 0) else it
            }
        }
        runCatching { Api.markChatSeen(chat.character.id) }
    }

    // 0.1.15 主题包：服务就绪后拉已装扩展包主题并生效（节日/绑定/全局）。
    LaunchedEffect(serverReady) {
        if (serverReady) ThemeStore.refresh(context)
    }

    // 路由切换按角色绑定换主题：进 TA 的页面用绑定主题，离开换回全局/节日。
    LaunchedEffect(route) {
        val characterId = when (val r = route) {
            is Route.Chat -> r.character.id
            is Route.Theater -> r.character.id
            is Route.Journal -> r.character.id
            is Route.Memory -> r.character.id
            is Route.World -> r.character.id
            is Route.Profile -> r.character.id
            is Route.Regex -> r.character.id
            is Route.Diary -> r.character.id
            is Route.StatusFields -> r.character.id
            is Route.Anniversaries -> r.character.id
            is Route.Unlock -> r.character.id
            is Route.Heart -> r.character.id
            else -> null
        }
        ThemeStore.applyFor(context, characterId)
    }

    // 回到前台刷新角色列表：切出去选文件导入、从别的页面回来、
    // 后台期间数据有变化，列表都要跟上，不能停在旧样子。
    // 首次 ON_RESUME 是启动流程（上面已加载），跳过免得重复请求；
    // 锁屏时不刷，解锁时会单独刷一次（见 LockScreen 回调）。
    val currentServerReady by rememberUpdatedState(serverReady)
    val currentLocked by rememberUpdatedState(locked)
    var hasResumedOnce by remember { mutableStateOf(false) }
    DisposableEffect(context) {
        val lifecycle = (context as? LifecycleOwner)?.lifecycle
        if (lifecycle == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    // 切后台时刻落盘：进程随后被系统杀掉也不丢计时。
                    Lifecycle.Event.ON_STOP -> AppLock.markBackgrounded(context)
                    Lifecycle.Event.ON_RESUME -> {
                        // 自动锁定：后台时长满宽限才锁，未满直接回来。
                        if (AppLock.shouldLockNow(context)) {
                            locked = true
                            AppLock.markLocked(context)
                        } else if (AppLock.hasPin(context)) {
                            AppLock.markUnlocked(context)
                        }
                        if (!hasResumedOnce) {
                            hasResumedOnce = true
                        } else if (currentServerReady && !currentLocked) {
                            scope.launch { reloadCharacters() }
                            // 回前台重算节日主题（跨天/节日窗开始结束都跟上）。
                            ThemeStore.applyFor(context, ThemeStore.currentCharacterId)
                        }
                    }
                    else -> {}
                }
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
    }

    // 启动主动消息：角色加载完、已解锁后逐个非 force 问一次后端，
    // 发了就提醒；失败静默，绝不打扰。只问一轮。
    // D批小优化：不再串行长链逐个等，并发限流 2（见 runStartupChecks），
    // 日记检查仍在主动消息全部问完之后。
    LaunchedEffect(serverReady, locked, loadingCharacters) {
        if (!serverReady || locked || loadingCharacters || proactiveChecked) {
            return@LaunchedEffect
        }
        proactiveChecked = true
        runStartupChecks(
            context = context.applicationContext,
            snapshot = characters,
            showMessage = ::showMessage,
            reloadCharacters = { reloadCharacters(force = true) },
        )
    }

    // 前进：当前页入栈，返回时原路退回（栈深封顶，防来回跳转无限涨）。
    fun navigate(next: Route) {
        if (next == route) return
        backStack = (backStack + route).takeLast(30)
        route = next
    }

    // 返回：弹栈回来源页；栈空回底部导航并刷新角色列表。
    // 聊天页例外：系统返回键与顶栏返回都走这里，统一只回对话列表
    // （底部导航的「对话」tab），不管是从手账页点进聊天、还是新建/
    // 导入后直达聊天、还是聊天→手账→再进聊天，都不退回手账等来源页，
    // 也不因栈空退桌面；清栈防之后返回又跳回旧链路。
    // 剧场/手账/设置等子页不在此列，仍弹栈回来源页（如剧场回聊天、
    // 手账回聊天），原返回链路不变。
    fun goBack() {
        if (route is Route.Chat) {
            backStack = emptyList()
            tab = Tab.Chat
            route = Route.Tabs
            scope.launch { reloadCharacters() }
            return
        }
        val prev = backStack.lastOrNull()
        backStack = backStack.dropLast(1)
        route = prev ?: Route.Tabs
        if (route == Route.Tabs) scope.launch { reloadCharacters() }
    }

    // 重置回底部导航（删角色等场景）：清栈，避免返回到已不存在的页面。
    fun resetToTabs() {
        backStack = emptyList()
        route = Route.Tabs
        scope.launch { reloadCharacters(force = true) }
    }

    BackHandler(enabled = route != Route.Tabs && !locked) { goBack() }

    TazaiTheme {
      // 全局文件选择宿主：根部常驻、稳定 key，全应用只注册两个 launcher。
      FilePickerHost {
        if (locked) {
            TimeBackdrop {
                LockScreen(onUnlocked = {
                    locked = false
                    AppLock.markUnlocked(context)
                    // 锁屏期间回前台不刷新，解锁这一刻补上。
                    if (serverReady) scope.launch { reloadCharacters(force = true) }
                })
            }
            return@FilePickerHost
        }
        if (showOnboarding) {
            fun finishOnboarding() {
                // 引导走完清草稿；角色/手账等数据都在库里，不受影响。
                context.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
                    .edit().putBoolean("onboarding_done", true)
                    .remove("onboarding_step")
                    .remove("onboarding_model_ready")
                    .remove("onboarding_model_advanced")
                    .remove("onboarding_model_preset")
                    .remove("onboarding_model_base")
                    .remove("onboarding_model_name")
                    .remove("onboarding_model_thinking")
                    .remove("onboarding_model_profile_id")
                    .apply()
                showOnboarding = false
            }
            TimeBackdrop {
                OnboardingScreen(
                    onFinish = { ready ->
                        modelReady = ready
                        finishOnboarding()
                    },
                    onCreate = { finishOnboarding(); navigate(Route.Create) },
                    onImportCard = { finishOnboarding(); navigate(Route.Import) },
                    onImportPackage = {
                        finishOnboarding()
                        navigate(Route.Settings(SettingsPage.Plugins))
                    },
                    showMessage = ::showMessage,
                )
            }
            return@FilePickerHost
        }
        // 补配提醒（0.2.2）：只在真需要模型时出现——用户发了消息、
        // 后端报没密钥时才弹（见 ChatScreen onNeedModelSettings）。
        // 进聊天、看手账、逛场景都不弹；点过「先看看」就记下来，
        // 之后再发只给一句提示，不反复弹窗。
        if (showModelPrompt) {
            fun dismissModelPrompt() {
                showModelPrompt = false
                context.getSharedPreferences(
                    "tazai_ui", android.content.Context.MODE_PRIVATE
                ).edit().putBoolean("model_prompt_dismissed", true).apply()
            }
            ThemedDialog(
                title = t("还差一步：添加大模型"),
                onDismiss = { dismissModelPrompt() },
                content = {
                    Text(
                        t("TA 的回复需要大模型才能生成，你的话还留着，没丢。") +
                            t("花一分钟粘贴密钥就能开始聊；先看看也行，") +
                            t("已导入的角色和手账都在，回来填不用重来。"),
                    )
                },
                buttons = {
                    DialogButtons(
                        confirmLabel = t("去添加"),
                        dismissLabel = t("先看看"),
                        onDismiss = { dismissModelPrompt() },
                        onConfirm = {
                            dismissModelPrompt()
                            navigate(Route.Settings(SettingsPage.Model))
                        },
                    )
                },
            )
        }
        // 启动检查更新：解锁且本地服务起来后查一轮，有新版才弹窗，失败静默。
        StartupUpdateCheck(
            enabled = serverReady && context.getSharedPreferences(
                "tazai_ui", android.content.Context.MODE_PRIVATE
            ).getBoolean("auto_update_check", true)
        )
        // 后台守护 + 通知权限正规申请（0.1.18）：解锁进主界面后才触发，
        // 不在锁屏/引导时打扰；应用锁宽限逻辑不受影响。
        KeepAliveHost(enabled = serverReady, showMessage = ::showMessage)
        Scaffold(
            containerColor = Palette.Paper,
            snackbarHost = {
                SnackbarHost(snackbar) { data ->
                    Snackbar(
                        snackbarData = data,
                        containerColor = Palette.Ink,
                        contentColor = Palette.Paper,
                        shape = RoundedCornerShape(16.dp),
                    )
                }
            },
            bottomBar = {
                if (route == Route.Tabs && serverReady) {
                    NavigationBar(containerColor = Palette.Card) {
                        Tab.entries.forEach { t ->
                            NavigationBarItem(
                                selected = tab == t,
                                onClick = {
                                    tab = t
                                    // 切 tab（含重点当前 tab）都刷新角色列表：
                                    // 在「我」里导入备份后切回对话/手账，
                                    // 新角色要立刻在列表里，不等重启。
                                    // 并发刷新由 reloadGeneration 兜底，
                                    // 旧结果不会盖掉这次的新结果。
                                    if (serverReady) {
                                        scope.launch { reloadCharacters() }
                                    }
                                },
                                icon = { Text(t.icon) },
                                label = { Text(LangStore.translate(t.label)) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Palette.Accent,
                                    selectedTextColor = Palette.Accent,
                                    indicatorColor = Palette.AccentSoft,
                                    unselectedIconColor = Palette.Muted,
                                    unselectedTextColor = Palette.Muted,
                                ),
                            )
                        }
                    }
                }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                TimeBackdrop {
                    when {
                        serverError != null -> Column(
                            Modifier.fillMaxSize().padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Spacer(Modifier.height(120.dp))
                            Text(t("没能醒来"), style = MaterialTheme.typography.headlineMedium)
                            Spacer(Modifier.height(12.dp))
                            Text(
                                t(serverError!!),
                                style = MaterialTheme.typography.bodyMedium, color = Palette.Muted,
                            )
                            Spacer(Modifier.height(20.dp))
                            Button(
                                onClick = {
                                    if (!retryingServer) {
                                        retryingServer = true
                                        scope.launch {
                                            try {
                                                startLocalServer()
                                            } finally {
                                                retryingServer = false
                                            }
                                        }
                                    }
                                },
                                enabled = !retryingServer,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Palette.Accent),
                            ) {
                                Text(if (retryingServer) t("正在重试…") else t("再试一次"))
                            }
                        }

                        !serverReady -> Column(
                            Modifier.fillMaxSize().padding(32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Spacer(Modifier.height(140.dp))
                            ChaoshouLogo(72.dp)
                            Spacer(Modifier.height(16.dp))
                            Text(t("朝守暮候"), style = MaterialTheme.typography.headlineMedium)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                t("守晨昏，候归来"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = Palette.Muted,
                            )
                            Spacer(Modifier.height(16.dp))
                            LoadingRow(t("正在打开…"))
                        }

                        else -> when (val r = route) {
                            Route.Tabs -> when (tab) {
                                Tab.Chat -> CharacterListScreen(
                                    title = t("对话"),
                                    subtitle = t("都在这里，慢慢聊"),
                                    characters = characters,
                                    loading = loadingCharacters,
                                    loadError = charactersError,
                                    onRetry = { scope.launch { reloadCharacters(force = true) } },
                                    onOpen = { navigate(Route.Chat(it)) },
                                    onCreate = { navigate(Route.Create) },
                                    onImport = { navigate(Route.Import) },
                                )
                                Tab.Journal -> CharacterListScreen(
                                    title = t("手账"),
                                    subtitle = t("翻翻谁的手账"),
                                    journalMode = true,
                                    characters = characters,
                                    loading = loadingCharacters,
                                    loadError = charactersError,
                                    onRetry = { scope.launch { reloadCharacters(force = true) } },
                                    onOpen = { navigate(Route.Journal(it)) },
                                    onCreate = { navigate(Route.Create) },
                                    onImport = { navigate(Route.Import) },
                                )
                                Tab.Me -> SettingsHubScreen(
                                    characters = characters,
                                    showMessage = ::showMessage,
                                    onOpenPrivacy = { navigate(Route.Privacy) },
                                ) { page, section -> navigate(Route.Settings(page, section)) }
                            }

                            is Route.Chat -> ChatScreen(
                                character = r.character,
                                onBack = { goBack() },
                                onOpenJournal = { navigate(Route.Journal(r.character)) },
                                onOpenTheater = { navigate(Route.Theater(r.character)) },
                                onNeedModelSettings = {
                                    val dismissed = context.getSharedPreferences(
                                        "tazai_ui",
                                        android.content.Context.MODE_PRIVATE,
                                    ).getBoolean("model_prompt_dismissed", false)
                                    if (!dismissed) showModelPrompt = true
                                },
                                showMessage = ::showMessage,
                                onOpenHeart = { navigate(Route.Heart(r.character)) },
                                onOpenProfile = { navigate(Route.Profile(r.character)) },
                            )

                            is Route.Theater -> TheaterScreen(
                                character = r.character,
                                onBack = { goBack() },
                                showMessage = ::showMessage,
                            )

                            is Route.Journal -> JournalScreen(
                                character = r.character,
                                onBack = { goBack() },
                                onOpenChat = { navigate(Route.Chat(r.character)) },
                                onOpenMemory = { navigate(Route.Memory(r.character)) },
                                onOpenWorld = { navigate(Route.World(r.character)) },
                                onOpenRegex = { navigate(Route.Regex(r.character)) },
                                onOpenDiary = { navigate(Route.Diary(r.character)) },
                                onOpenStatusFields = {
                                    navigate(Route.StatusFields(r.character))
                                },
                                onOpenAnniversaries = {
                                    navigate(Route.Anniversaries(r.character))
                                },
                                onOpenTheater = { navigate(Route.Theater(r.character)) },
                                onOpenUnlock = { navigate(Route.Unlock(r.character)) },
                                showMessage = ::showMessage,
                                onOpenHeart = { navigate(Route.Heart(r.character)) },
                            )

                            is Route.Heart -> HeartScreen(
                                character = r.character,
                                onBack = { goBack() },
                                showMessage = ::showMessage,
                            )

                            is Route.Unlock -> UnlockScreen(
                                character = r.character,
                                onBack = { goBack() },
                                showMessage = ::showMessage,
                            )

                            is Route.Memory -> MemoryScreen(
                                character = r.character,
                                onBack = { goBack() },
                                showMessage = ::showMessage,
                            )

                            is Route.World -> WorldBookScreen(
                                character = r.character,
                                onBack = { goBack() },
                                showMessage = ::showMessage,
                            )

                            is Route.Profile -> ProfileScreen(
                                character = r.character,
                                onBack = { goBack() },
                                onDeleted = { resetToTabs() },
                                onSaved = {
                                    scope.launch { reloadCharacters(force = true) }
                                    goBack()
                                },
                                showMessage = ::showMessage,
                            )

                            is Route.Regex -> RegexRulesScreen(
                                character = r.character,
                                onBack = { goBack() },
                                showMessage = ::showMessage,
                            )

                            is Route.Diary -> DiaryScreen(
                                character = r.character,
                                onBack = { goBack() },
                                showMessage = ::showMessage,
                            )

                            is Route.Anniversaries -> AnniversaryScreen(
                                character = r.character,
                                onBack = { goBack() },
                                showMessage = ::showMessage,
                            )

                            is Route.StatusFields -> StatusFieldsScreen(
                                character = r.character,
                                onBack = { goBack() },
                                showMessage = ::showMessage,
                            )

                            Route.Create -> CreateCharacterScreen(
                                onBack = { goBack() },
                                onDone = { detail ->
                                    scope.launch { reloadCharacters(force = true) }
                                    route = Route.Chat(
                                        CharacterItem(
                                            id = detail.id, name = detail.name, age = detail.age,
                                            summary = detail.summary, avatarPath = detail.avatarPath,
                                            relationship = detail.relationship,
                                            addressTerm = detail.addressTerm,
                                            statusLine = detail.statusLine,
                                            // 0.1.18：直达聊天必须带性别，漏传会误显示「她」。
                                            gender = detail.gender,
                                            mode = detail.mode,
                                        )
                                    )
                                },
                                showMessage = ::showMessage,
                            )

                            Route.Import -> ImportCharacterScreen(
                                onBack = { goBack() },
                                onDone = { detail ->
                                    scope.launch { reloadCharacters(force = true) }
                                    route = Route.Chat(
                                        CharacterItem(
                                            id = detail.id, name = detail.name, age = detail.age,
                                            summary = detail.summary, avatarPath = detail.avatarPath,
                                            relationship = detail.relationship,
                                            addressTerm = detail.addressTerm,
                                            statusLine = detail.statusLine,
                                            // 0.1.18：直达聊天必须带性别，漏传会误显示「她」。
                                            gender = detail.gender,
                                            mode = detail.mode,
                                        )
                                    )
                                },
                                showMessage = ::showMessage,
                            )

                            is Route.Settings -> when (r.page) {
                                SettingsPage.Hub -> SettingsHubScreen(
                                    characters = characters,
                                    showMessage = ::showMessage,
                                    onOpenPrivacy = { navigate(Route.Privacy) },
                                ) { page, section -> navigate(Route.Settings(page, section)) }
                                SettingsPage.ChatPrefs -> ChatPrefsScreen(
                                    section = r.section,
                                    characters = characters,
                                    onBack = { goBack() },
                                    showMessage = ::showMessage,
                                )
                                SettingsPage.Plugins -> PluginsScreen(
                                    section = r.section,
                                    onBack = { goBack() },
                                    showMessage = ::showMessage,
                                )
                                SettingsPage.Model -> ModelSettingsScreen(
                                    section = r.section,
                                    onBack = { goBack() },
                                    showMessage = ::showMessage,
                                )
                                SettingsPage.Tts -> TtsSettingsScreen(
                                    onBack = { goBack() },
                                    showMessage = ::showMessage,
                                )
                                SettingsPage.AppLock -> AppLockSettingsScreen(
                                    onBack = { goBack() },
                                    showMessage = ::showMessage,
                                )
                                SettingsPage.Data -> DataScreen(
                                    section = r.section,
                                    characters = characters,
                                    onBack = { goBack() },
                                    showMessage = ::showMessage,
                                    onImported = { scope.launch { reloadCharacters(force = true) } },
                                )
                                SettingsPage.Logs -> LogsScreen(
                                    section = r.section,
                                    onBack = { goBack() },
                                    showMessage = ::showMessage,
                                )
                            }

                            Route.Privacy -> PrivacyPolicyScreen(
                                onBack = { goBack() },
                                showMessage = ::showMessage,
                            )
                        }
                    }
                }
            }
        }
      }
    }
}

/**
 * 启动检查（D批）：主动消息并发限流 2，不再逐个串行等长链；
 * 每个角色失败静默（主动消息是惊喜，不是报错的理由），
 * 全部问完后才做日记自动检查，顺序与旧版一致。
 * 拆成顶层函数也给 TazaiApp 大方法减寄存器压力。
 */
private suspend fun runStartupChecks(
    context: android.content.Context,
    snapshot: List<CharacterItem>,
    showMessage: (String) -> Unit,
    reloadCharacters: suspend () -> Unit,
) {
    val anySent = coroutineScope {
        val gate = Semaphore(2)
        snapshot.map { c ->
            async {
                gate.withPermit {
                    // 失败静默，但协程取消要透传，不能吞掉。
                    val sent = try {
                        val result = Api.proactive(c.id, force = false)
                        // 偶尔/多语音：主动消息自动带语音（先合成缓存）。
                        val msg = result.message
                        if (result.sent && msg != null) {
                            runCatching {
                                val s = Api.settings()
                                if (s.ttsApiKeySet &&
                                    shouldAutoVoice(s.ttsFrequency, proactive = true, messageId = msg.id)
                                ) {
                                    Tts.ensureAudio(context, s, c.id, c.voiceId, msg.content)
                                    Tts.markVoiced(context, msg.id)
                                }
                            }
                        }
                        result.sent
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    if (sent) showMessage("${c.name}主动找你了")
                    sent
                }
            }
        }.awaitAll().any { it }
    }
    if (anySent) reloadCharacters()
    // 日记自动写（0.0.20）：打开应用检查一轮，每天每角色最多一篇，
    // 失败静默（后端当天不重试）；写完刷新列表，手账卡红点提醒。
    val diaryCreated = runCatching { Api.diariesAutoCheck() }.getOrDefault(0)
    if (diaryCreated > 0) reloadCharacters()
}
