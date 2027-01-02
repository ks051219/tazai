package com.tazai.app.ui

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tazai.app.core.AppLock
import com.tazai.app.core.KeepAlive
import com.tazai.app.core.AppUpdate
import com.tazai.app.data.Api
import com.tazai.app.data.AppSettings
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.InstalledPluginInfo
import com.tazai.app.data.ModelProfile
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 「我」页重设计（0.1.13 界面批，照已批准设计稿）：
 * 用户信息卡 → 常用双卡（模型与密钥｜扩展包，互斥展开）→
 * 偏好（聊天偏好、外观）→ 数据 → 安全 → 关于，低频沉底；
 * 每行右侧先显示当前状态（接真实数据）。子行复用既有页面。
 * 本件独立文件+独立提交，可单独回滚（恢复旧 SettingsHubScreen）。
 *
 * 0.1.17 流畅度：整页单 Lazy item 拆成多 item 带 key；展开走
 * AnimatedVisibility；展开/滚动/数据状态上提到进程级持有者
 * （见 MeUiState，根因说明在那里）；进入刷新三路并行+去重+
 * 新鲜度门。布局分组与视觉不变（item 间距全靠原有 Spacer/
 * 分区内边距，LazyColumn 本身 spacedBy 0，避免拆分后多出间距）。
 */
@Composable
fun SettingsHubScreen(
    characters: List<CharacterItem>,
    showMessage: (String) -> Unit,
    // 隐私政策（0.3.0）不走 SettingsPage 枚举，由 App 导航单独接线。
    onOpenPrivacy: () -> Unit = {},
    onOpen: (SettingsPage, String) -> Unit,
) {
    val context = LocalContext.current
    val listState = remember { MeUiState.ensureInitialized(context) }
    // 进二级页前标记数据可能被改：返回时绕过新鲜度门刷新一轮，
    // 同时把滚动位置落盘（进程被杀也能回到原处）。
    val open: (SettingsPage, String) -> Unit = { page, section ->
        MeUiState.dirty = true
        MeUiState.saveScroll()
        onOpen(page, section)
    }
    val openPrivacy: () -> Unit = {
        MeUiState.saveScroll()
        onOpenPrivacy()
    }
    LaunchedEffect(Unit) { refreshMeData() }
    DisposableEffect(Unit) {
        onDispose { MeUiState.saveScroll() }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        item(key = "me-header") { MeHeader() }
        item(key = "me-identity") {
            MeIdentityCard(characters = characters, showMessage = showMessage, onOpen = open)
        }
        item(key = "me-common-title") { MeSection(t("常用"), t("天天会碰的，放最前面")) }
        item(key = "me-common-cards") { MeCommonCards() }
        item(key = "me-model-panel") {
            AnimatedVisibility(visible = MeUiState.expanded == "model") {
                MeModelPanel(onOpen = open)
            }
        }
        item(key = "me-plugins-panel") {
            AnimatedVisibility(visible = MeUiState.expanded == "plugins") {
                MePluginsPanel(onOpen = open)
            }
        }
        item(key = "me-preference-title") { MeSection(t("偏好"), t("聊天与外观")) }
        item(key = "me-preference-card") {
            MePreferenceCard(
                characters = characters, showMessage = showMessage, onOpen = open,
            )
        }
        item(key = "me-data-title") { MeSection(t("数据"), t("备份与迁移")) }
        item(key = "me-data-card") { MeDataCard(characters = characters, onOpen = open) }
        item(key = "me-safety-title") { MeSection(t("安全"), t("应用锁与后台守护")) }
        item(key = "me-safety-card") {
            MeSafetyCard(showMessage = showMessage, onOpen = open)
        }
        item(key = "me-about-title") { MeSection(t("关于"), t("低频项沉底")) }
        item(key = "me-about-card") {
            MeAboutCard(onOpen = open, onOpenPrivacy = openPrivacy)
        }
        item(key = "me-footer") { MeFooter() }
    }
}

@Composable
private fun MeHeader() {
    Spacer(Modifier.height(20.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
        Text(t("我"), style = MaterialTheme.typography.headlineMedium,
            modifier = Modifier.weight(1f))
        Text(t("设置与资料"), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
    }
    Spacer(Modifier.height(14.dp))
}

@Composable
private fun MeFooter() {
    val context = LocalContext.current
    Spacer(Modifier.height(18.dp))
    Text(
        t("朝守暮候 v${AppUpdate.currentVersionName(context)} · 数据保存在本机"),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        modifier = Modifier.fillMaxWidth(),
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
    Spacer(Modifier.height(28.dp))
}

/** 用户信息卡 + 身份展开区（无「几位 TA」一行，用户已删）。 */
@Composable
private fun MeIdentityCard(
    characters: List<CharacterItem>,
    showMessage: (String) -> Unit,
    onOpen: (SettingsPage, String) -> Unit,
) {
    val settings = MeUiState.settings
    val expanded = MeUiState.expanded == "identity"
    PaperCard(onClick = { MeUiState.toggle("identity") }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                Avatar(settings?.userName?.ifBlank { t("我") } ?: t("我"), "", size = 56)
                Box(
                    Modifier.size(11.dp).clip(CircleShape)
                        .background(Color(0xFF07C160))
                        .border(2.dp, Palette.Card, CircleShape)
                        .align(Alignment.BottomEnd)
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    settings?.userName?.ifBlank { t("你的名字") } ?: t("你的名字"),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    t(listOf(
                        settings?.userCity?.ifBlank { t("所在城市") } ?: t("所在城市"),
                        listOf(settings?.userGender.orEmpty(), settings?.userPronoun.orEmpty())
                            .filter { it.isNotBlank() }.joinToString(" · "),
                        settings?.userIntro.orEmpty(),
                        if (settings?.weatherStatus?.any { it.ok } == true) t("天气已开启")
                        else t("天气未查询"),
                    ).filter { it.isNotBlank() }.joinToString(" · ")),
                    style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            Text(if (expanded) "⌄" else "›",
                color = Palette.Muted, style = MaterialTheme.typography.titleLarge)
        }
    }
    // 身份面板保活展开：收起不销毁，数据与高度都留着，再展开不跳高。
    MeKeepAliveExpand(panelKey = "identity", visible = expanded) {
        MeExpandPanel {
            IdentityManager(characters = characters, showMessage = showMessage)
            Spacer(Modifier.height(6.dp))
            MeSubRow(t("编辑名字、性别与城市"), t("性别、代词、一句话设定也在那里填"), t("去编辑")) {
                onOpen(SettingsPage.ChatPrefs, "identity")
            }
        }
    }
}

@Composable
private fun MeCommonCards() {
    val profiles = MeUiState.profiles
    val plugins = MeUiState.plugins
    val primary = profiles.firstOrNull { it.isPrimary } ?: profiles.firstOrNull()
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        MeCommonCard(
            icon = "▦", title = t("模型配置"), subtitle = t("聊天、后台、深度思考与密钥"),
            status = primary?.model?.ifBlank { t("未设置") } ?: t("未设置"),
            note = if (primary?.thinkingMode == "off" || primary == null)
                t("深度思考已关 · 入戏更快") else t("深度思考已开 · 回复更慢"),
            expanded = MeUiState.expanded == "model",
            modifier = Modifier.weight(1f),
        ) { MeUiState.toggle("model") }
        MeCommonCard(
            icon = "▣", title = t("扩展包"), subtitle = t("角色 / 剧情 / 生活 / 规则 / 功能"),
            status = "已装 ${plugins.size} 个",
            note = t("同一入口导入"),
            expanded = MeUiState.expanded == "plugins",
            modifier = Modifier.weight(1f),
        ) { MeUiState.toggle("plugins") }
    }
}

@Composable
private fun MeModelPanel(onOpen: (SettingsPage, String) -> Unit) {
    val profiles = MeUiState.profiles
    val primary = profiles.firstOrNull { it.isPrimary } ?: profiles.firstOrNull()
    val background = profiles.firstOrNull { it.isBackground }
    MeExpandPanel {
        MeSubRow(t("聊天模型"), t("日常聊天与小剧场共用这一套"),
            primary?.model ?: t("未设置")) { onOpen(SettingsPage.Model, "chat") }
        MeSubRow(t("后台模型"), t("摘要、选项补生成、记忆提取走它"),
            background?.model ?: t("跟随聊天模型")) { onOpen(SettingsPage.Model, "background") }
        MeSubRow(t("深度思考"), t("默认关；开着每轮先想很久，入戏明显变慢"),
            when (primary?.thinkingMode) { "low" -> t("低"); "high" -> t("高"); else -> t("关") }
        ) { onOpen(SettingsPage.Model, "thinking") }
    }
}

@Composable
private fun MePluginsPanel(onOpen: (SettingsPage, String) -> Unit) {
    val plugins = MeUiState.plugins
    MeExpandPanel {
        MeSubRow(t("剧情扩展"), t("连载剧情、场景、世界书"),
            "${plugins.count { it.sceneCount > 0 || it.worldCount > 0 }} 个",
        ) { onOpen(SettingsPage.Plugins, "story") }
        MeSubRow(t("生活扩展"), t("生活事件、随机事件、作息、节日仪式"),
            "${plugins.count { it.lifeEventCount + it.routineCount + it.festivalCount + it.randomEventCount > 0 }} 个",
        ) { onOpen(SettingsPage.Plugins, "life") }
        MeSubRow(t("规则扩展"), t("规则包单独管，不串进剧情和生活"),
            "${plugins.count { it.category == "rule" }} 个",
        ) { onOpen(SettingsPage.Plugins, "rule") }
        MeSubRow(t("角色扩展"), t("新 TA 入住，整包人设与日常"), t("导入入住")) {
            onOpen(SettingsPage.Plugins, "character")
        }
        MeSubRow(t("功能扩展"), t("主题包等，装后才出现设置"),
            "${plugins.count { it.themeCount > 0 }} 个主题包") {
            onOpen(SettingsPage.Plugins, "function")
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .border(1.dp, Palette.Accent, RoundedCornerShape(12.dp))
                .clickable { onOpen(SettingsPage.Plugins, "import") }
                .padding(vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) { Text(t("导入扩展包"), color = Palette.Accent, fontWeight = FontWeight.SemiBold) }
    }
}

@Composable
private fun MePreferenceCard(
    characters: List<CharacterItem>,
    showMessage: (String) -> Unit,
    onOpen: (SettingsPage, String) -> Unit,
) {
    val settings = MeUiState.settings
    val scope = rememberCoroutineScope()
    PaperCard {
        MeRow("💬", t("聊天偏好"), t("名字、天气、剧场与主动频率"),
            if (settings?.weatherStatus?.any { it.ok } == true) t("天气开") else t("天气未查"),
            MeUiState.expanded == "chat") { MeUiState.toggle("chat") }
        AnimatedVisibility(visible = MeUiState.expanded == "chat") {
            Column {
                MeSubRow(t("你的名字"), t("TA 日常这样称呼你"),
                    settings?.userName?.ifBlank { t("未填") } ?: t("未填")) {
                    onOpen(SettingsPage.ChatPrefs, "identity")
                }
                MeSubRow(t("天气查询"), t("按所在城市，TA 会自然带进对话"),
                    settings?.userCity?.ifBlank { t("未填城市") } ?: t("未填城市")) {
                    onOpen(SettingsPage.ChatPrefs, "weather")
                }
                MeSwitchRow(t("小剧场选项"), t("每轮给出可点的剧情选项"),
                    settings?.theaterChoicesEnabled ?: true) { on ->
                    scope.launch {
                        runCatching {
                            Api.putSettings(JSONObject().put("theater_choices_enabled", on))
                        }.onSuccess { MeUiState.settings = it }
                            .onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                    }
                }
                MeSwitchRow(t("流式输出"), t("回复逐字出现；关掉等整段"),
                    settings?.streamingEnabled ?: true) { on ->
                    scope.launch {
                        runCatching {
                            Api.putSettings(JSONObject().put("streaming_enabled", on))
                        }.onSuccess { MeUiState.settings = it }
                            .onFailure { showMessage(friendlyError(it, t("保存失败。"))) }
                    }
                }
                MeSubRow(t("主动频率"), t("TA 主动找你的节奏"), t("按角色单独设置")) {
                    onOpen(SettingsPage.ChatPrefs, "proactive")
                }
                MeSubRow(
                    t("TA 的声音"), t("语音服务商、音色与频率"),
                    if (settings?.ttsApiKeySet == true) t("已配好") else t("未配置"),
                ) {
                    onOpen(SettingsPage.Tts, "")
                }
            }
        }
        HorizontalDivider(color = Palette.Line)
        MeRow("◐", t("外观"), t("配色、主题包与字号，剧场里也可临时切换"),
            when {
                Palette.activeThemeName.isNotBlank() -> Palette.activeThemeName
                Palette.isDark -> t("深茶墨")
                else -> t("暖纸")
            } + t(" · 字号") + FONT_LEVEL_LABELS[Palette.fontScaleLevel],
            MeUiState.expanded == "appearance") { MeUiState.toggle("appearance") }
        // 外观面板保活展开：主题列表/字号状态不因收起重拉，再展开不跳高。
        MeKeepAliveExpand(
            panelKey = "appearance",
            visible = MeUiState.expanded == "appearance",
        ) {
            AppearancePanel(characters = characters, showMessage = showMessage)
        }
        HorizontalDivider(color = Palette.Line)
        MeRow("🌐", t("语言"), t("中文与英文内置，其他语言导入语言包"),
            when (LangStore.code.value) {
                "zh" -> "中文"
                "en" -> "English"
                else -> LangStore.packs.value[LangStore.code.value] ?: "中文"
            },
            MeUiState.expanded == "language") { MeUiState.toggle("language") }
        AnimatedVisibility(visible = MeUiState.expanded == "language") {
            LanguagePanel(showMessage = showMessage)
        }
    }
}

@Composable
private fun MeDataCard(
    characters: List<CharacterItem>,
    onOpen: (SettingsPage, String) -> Unit,
) {
    PaperCard {
        MeRow("⛁", t("数据与备份"), t("全量备份、分角色与加密"),
            "${characters.size} 位 TA", MeUiState.expanded == "data") {
            MeUiState.toggle("data")
        }
        AnimatedVisibility(visible = MeUiState.expanded == "data") {
            Column {
                MeSubRow(t("全量备份"), t("全部 TA、记忆与设置打包导出"), t("导出 / 导入")) {
                    onOpen(SettingsPage.Data, "full")
                }
                MeSubRow(t("分角色导出/导入"), t("只搬一位 TA 的全部资料"),
                    "${characters.size} 位 TA") { onOpen(SettingsPage.Data, "character") }
                MeSubRow(t("加密备份"), t("导出时可选设口令，导入时需输口令"), t("导出时选择")) {
                    onOpen(SettingsPage.Data, "encryption")
                }
            }
        }
    }
}

@Composable
private fun MeSafetyCard(
    showMessage: (String) -> Unit,
    onOpen: (SettingsPage, String) -> Unit,
) {
    val context = LocalContext.current
    PaperCard {
        val lockOn = AppLock.hasPin(context)
        MeRow("🔒", t("应用锁"), t("指纹与密码"),
            if (lockOn) t("已开启") else t("未开启"),
            MeUiState.expanded == "lock") { MeUiState.toggle("lock") }
        AnimatedVisibility(visible = MeUiState.expanded == "lock") {
            Column {
                MeSubRow(t("指纹与密码"), t("打开应用先确认是你"),
                    if (lockOn) t("已设置") else t("未设置")) { onOpen(SettingsPage.AppLock, "") }
            }
        }
        HorizontalDivider(color = Palette.Line)
        // 后台守护（0.2.0 从独立组挪进安全组）：默认折叠，
        // 展开状态走 MeUiState 记住，功能与原来一样。
        MeRow("🛡", t("后台守护"), t("让 TA 后台也能找你"),
            if (KeepAlive.isEnabled(context)) t("已开启") else t("未开启"),
            MeUiState.expanded == "keepalive") { MeUiState.toggle("keepalive") }
        AnimatedVisibility(visible = MeUiState.expanded == "keepalive") {
            KeepAliveCard(showMessage = showMessage)
        }
    }
}

@Composable
private fun MeAboutCard(
    onOpen: (SettingsPage, String) -> Unit,
    onOpenPrivacy: () -> Unit,
) {
    val context = LocalContext.current
    var showUpdateDialog by remember { mutableStateOf(false) }
    if (showUpdateDialog) {
        ManualUpdateCheckDialog(onDismiss = { showUpdateDialog = false })
    }
    PaperCard {
        val version = AppUpdate.currentVersionName(context)
        // 检查更新直接弹窗（0.1.18 照设计稿），不展开、不跳二级页。
        MeRow("↻", t("检查更新"), "当前版本 v$version", "查看",
            false) { showUpdateDialog = true }
        HorizontalDivider(color = Palette.Line)
        // 隐私政策（0.3.0）：内嵌离线页，中英跟随界面语言；
        // EnStrings 无此词条，按当前语言直接选文本（MeRow 内的
        // t() 对已选好的英文原样放行）。
        val privacyEnglish = privacyPolicyEnglish()
        MeRow(
            "📄",
            if (privacyEnglish) "Privacy Policy" else "隐私政策",
            if (privacyEnglish) "Your data stays on your phone"
            else "你的数据只留在你的手机上",
            if (privacyEnglish) "View" else "查看",
            false,
        ) { onOpenPrivacy() }
        HorizontalDivider(color = Palette.Line)
        MeRow("▤", t("运行日志"), t("排查回复失败等问题"), t("查看"),
            MeUiState.expanded == "logs") { MeUiState.toggle("logs") }
        AnimatedVisibility(visible = MeUiState.expanded == "logs") {
            Column {
                MeSubRow(t("最近记录"), t("回复失败会自动重试并记在这里"), t("今天")) {
                    onOpen(SettingsPage.Logs, "view")
                }
                MeSubRow(t("导出日志"), t("出问题时发一份即可定位"), t("导出")) {
                    onOpen(SettingsPage.Logs, "export")
                }
            }
        }
        // 天气数据署名（MET Norway 数据 CC BY 4.0 要求标明来源）。
        Text(
            t("天气数据来源：Open-Meteo；备源 MET Norway（挪威气象局，CC BY 4.0）"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        )
    }
}

/**
 * 保活展开（0.1.17 身份/外观面板）：展开过一次后收起只把高度
 * 动画到 0、内容不销毁，面板内部状态与已拉数据都留着，再展开
 * 直接是最终高度，不先塌后跳。量到的高度记进 MeUiState，
 * 进二级页返回（整页重组）时第一帧就按原高度占位。
 */
@Composable
private fun MeKeepAliveExpand(
    panelKey: String,
    visible: Boolean,
    content: @Composable () -> Unit,
) {
    var everVisible by remember(panelKey) { mutableStateOf(visible) }
    if (visible) everVisible = true
    if (!everVisible) return
    val density = LocalDensity.current
    var measuredPx by remember(panelKey) {
        mutableIntStateOf(MeUiState.panelHeightsPx[panelKey] ?: 0)
    }
    val target = if (visible) with(density) { measuredPx.toDp() } else 0.dp
    val height by animateDpAsState(target, label = "meKeepAliveExpand")
    Box(
        Modifier.fillMaxWidth().height(height).clipToBounds()
            // 收起时高度为 0 本就点不到，再清语义免得无障碍读到隐藏内容。
            .then(if (visible) Modifier else Modifier.clearAndSetSemantics { })
    ) {
        Column(
            Modifier.fillMaxWidth()
                .wrapContentHeight(Alignment.Top, unbounded = true)
                .onSizeChanged {
                    if (it.height > 0 && it.height != measuredPx) {
                        measuredPx = it.height
                        MeUiState.panelHeightsPx[panelKey] = it.height
                    }
                }
        ) { content() }
    }
}

/**
 * 「我」页进程级状态持有者（0.1.17，真修返回全折叠/回顶）：
 * 根因是导航切到二级页时整页离开组合，rememberSaveable 的保存键
 * 按组合位置生成，Tab「我」与设置 Hub 两处位置不同、返回时对不上
 * 键，展开与滚动就全丢了（0.1.14 的 rememberSaveable 因此没生效）。
 * 状态改放这里：进程内切页/切 Tab 都不丢；展开项与滚动位置再
 * 落一份 SharedPreferences，进程被杀后回来也恢复。数据缓存同理，
 * 返回先显示旧值、后台并行刷新，不闪不卡。
 */
private object MeUiState {
    private const val PREFS = "tazai_ui"
    private const val KEY_EXPANDED = "me_expanded"
    private const val KEY_SCROLL_INDEX = "me_scroll_index"
    private const val KEY_SCROLL_OFFSET = "me_scroll_offset"

    var expanded by mutableStateOf<String?>(null)
    var settings by mutableStateOf<AppSettings?>(null)
    var profiles by mutableStateOf<List<ModelProfile>>(emptyList())
    var plugins by mutableStateOf<List<InstalledPluginInfo>>(emptyList())

    /** 保活面板量到的高度（px），返回时第一帧按原高度占位。 */
    val panelHeightsPx = mutableMapOf<String, Int>()

    var lastRefreshMs: Long = 0L
    var refreshInFlight: Boolean = false

    /** 进过二级页（数据可能被改）或还没拉过：绕过新鲜度门。 */
    var dirty: Boolean = true

    private var appContext: Context? = null
    private var listState: LazyListState? = null
    private var initialized: Boolean = false

    fun ensureInitialized(context: Context): LazyListState {
        if (!initialized) {
            initialized = true
            appContext = context.applicationContext
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            expanded = prefs.getString(KEY_EXPANDED, null)
            listState = LazyListState(
                prefs.getInt(KEY_SCROLL_INDEX, 0).coerceAtLeast(0),
                prefs.getInt(KEY_SCROLL_OFFSET, 0).coerceAtLeast(0),
            )
        }
        return listState!!
    }

    fun toggle(key: String) {
        expanded = if (expanded == key) null else key
        val editor = appContext
            ?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit() ?: return
        if (expanded == null) editor.remove(KEY_EXPANDED)
        else editor.putString(KEY_EXPANDED, expanded)
        editor.apply()
    }

    fun saveScroll() {
        val state = listState ?: return
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()
            ?.putInt(KEY_SCROLL_INDEX, state.firstVisibleItemIndex)
            ?.putInt(KEY_SCROLL_OFFSET, state.firstVisibleItemScrollOffset)
            ?.apply()
    }
}

/**
 * 进入刷新是否需要拉（0.1.17 新鲜度门）：刚拉过且没进过二级页、
 * 又有缓存时，短时间重进（切 Tab 来回）不重复拉。
 */
fun meRefreshNeeded(
    nowMs: Long,
    lastRefreshMs: Long,
    dirty: Boolean,
    hasCache: Boolean,
    windowMs: Long = 15_000L,
): Boolean = dirty || !hasCache || lastRefreshMs <= 0L || nowMs - lastRefreshMs >= windowMs

/** 刷新跑在进程级作用域：切页不取消、回来不重拉，去重才成立。 */
private val meRefreshScope by lazy {
    CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
}

/** 三路并行刷新（0.1.17）：以前串行等三趟，状态行逐个跳。 */
private fun refreshMeData() {
    if (MeUiState.refreshInFlight) return
    val now = System.currentTimeMillis()
    if (!meRefreshNeeded(
            nowMs = now,
            lastRefreshMs = MeUiState.lastRefreshMs,
            dirty = MeUiState.dirty,
            hasCache = MeUiState.settings != null,
        )
    ) {
        return
    }
    MeUiState.refreshInFlight = true
    meRefreshScope.launch {
        try {
            val (settings, profiles, plugins) = coroutineScope {
                val settingsAsync = async { runCatching { Api.settings() }.getOrNull() }
                val profilesAsync = async { runCatching { Api.modelProfiles() }.getOrNull() }
                val pluginsAsync = async { runCatching { Api.plugins(summary = true) }.getOrNull() }
                Triple(settingsAsync.await(), profilesAsync.await(), pluginsAsync.await())
            }
            var anySuccess = false
            settings?.let { MeUiState.settings = it; anySuccess = true }
            profiles?.let { MeUiState.profiles = it; anySuccess = true }
            plugins?.let { MeUiState.plugins = it; anySuccess = true }
            // 全失败不记新鲜度，下次进入还会重试，不把旧缓存当新数据。
            if (anySuccess) {
                MeUiState.lastRefreshMs = System.currentTimeMillis()
                MeUiState.dirty = false
            }
        } finally {
            MeUiState.refreshInFlight = false
        }
    }
}

@Composable
private fun MeSection(title: String, note: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 9.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(t(title), style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Text(t(note), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
    }
}

@Composable
private fun MeCommonCard(
    icon: String, title: String, subtitle: String, status: String, note: String,
    expanded: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    Box(
        modifier.clip(RoundedCornerShape(18.dp)).background(Palette.Card)
            .border(
                1.dp, if (expanded) Palette.Accent else Palette.Line,
                RoundedCornerShape(18.dp),
            )
            .clickable { onClick() }.padding(14.dp)
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(38.dp).clip(RoundedCornerShape(12.dp))
                        .background(Palette.AccentSoft),
                    contentAlignment = Alignment.Center,
                ) { Text(icon, color = Palette.Accent) }
                Spacer(Modifier.weight(1f))
                Text(if (expanded) "⌄" else "›",
                    color = if (expanded) Palette.Accent else Palette.Muted)
            }
            Spacer(Modifier.height(10.dp))
            Text(t(title), style = MaterialTheme.typography.titleMedium)
            Text(t(subtitle), style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(10.dp))
            Text(t(status), color = Palette.Accent, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(t(note), style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun MeExpandPanel(content: @Composable () -> Unit) {
    Spacer(Modifier.height(10.dp))
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(Palette.AccentSoft.copy(alpha = 0.35f))
            .padding(horizontal = 14.dp, vertical = 6.dp)
    ) { content() }
}

@Composable
private fun MeRow(
    icon: String, title: String, subtitle: String, status: String,
    expanded: Boolean, onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable { onClick() }.padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(Palette.AccentSoft),
            contentAlignment = Alignment.Center,
        ) { Text(icon, color = Palette.Accent) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(t(title), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(t(subtitle), style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(t(status), color = Palette.Accent, fontWeight = FontWeight.Bold,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(4.dp))
        Text(if (expanded) "⌄" else "›",
            color = if (expanded) Palette.Accent else Palette.Muted)
    }
}

@Composable
private fun MeSubRow(title: String, hint: String, value: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onClick() }.padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(t(title), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(t(hint), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
        }
        Text(t(value), style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(" ›", color = Palette.Muted)
    }
    HorizontalDivider(color = Palette.Line.copy(alpha = 0.6f))
}

@Composable
private fun MeSwitchRow(title: String, hint: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(t(title), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(t(hint), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
    HorizontalDivider(color = Palette.Line.copy(alpha = 0.6f))
}

