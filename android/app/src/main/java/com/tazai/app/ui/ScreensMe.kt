package com.tazai.app.ui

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tazai.app.core.AppLock
import com.tazai.app.core.AppUpdate
import com.tazai.app.data.Api
import com.tazai.app.data.AppSettings
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.InstalledPluginInfo
import com.tazai.app.data.ModelProfile
import com.tazai.app.data.friendlyError
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 「我」页重设计（0.1.13 界面批，照已批准设计稿）：
 * 用户信息卡 → 常用双卡（模型与密钥｜扩展包，互斥展开）→
 * 偏好（聊天偏好、外观）→ 数据 → 安全 → 关于，低频沉底；
 * 每行右侧先显示当前状态（接真实数据）。子行复用既有页面。
 * 本件独立文件+独立提交，可单独回滚（恢复旧 SettingsHubScreen）。
 */
@Composable
fun SettingsHubScreen(
    characters: List<CharacterItem>,
    showMessage: (String) -> Unit,
    onOpen: (SettingsPage, String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 0.1.14：展开状态 rememberSaveable，进二级页返回不丢失；
    // 数据用进程内缓存打底，返回时先显示旧值再后台刷新，不闪不卡。
    var settings by remember { mutableStateOf(meCacheSettings) }
    var profiles by remember { mutableStateOf(meCacheProfiles) }
    var plugins by remember { mutableStateOf(meCachePlugins) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    fun toggle(key: String) { expanded = if (expanded == key) null else key }

    LaunchedEffect(Unit) {
        runCatching { Api.settings() }.onSuccess { settings = it; meCacheSettings = it }
        runCatching { Api.modelProfiles() }.onSuccess { profiles = it; meCacheProfiles = it }
        runCatching { Api.plugins() }.onSuccess { plugins = it; meCachePlugins = it }
    }
    val primary = profiles.firstOrNull { it.isPrimary } ?: profiles.firstOrNull()
    val background = profiles.firstOrNull { it.isBackground }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Text("我", style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.weight(1f))
                Text("设置与资料", style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
            }
            Spacer(Modifier.height(14.dp))
            // 用户信息卡（无「几位 TA」一行，用户已删）
            PaperCard(onClick = { toggle("identity") }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        Avatar(settings?.userName?.ifBlank { "我" } ?: "我", "", size = 56)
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
                            settings?.userName?.ifBlank { "你的名字" } ?: "你的名字",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            listOf(
                                settings?.userCity?.ifBlank { "所在城市" } ?: "所在城市",
                                if (settings?.weatherStatus?.any { it.ok } == true) "天气已开启"
                                else "天气未查询",
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                        )
                    }
                    Text(if (expanded == "identity") "⌄" else "›",
                        color = Palette.Muted, style = MaterialTheme.typography.titleLarge)
                }
            }
            if (expanded == "identity") {
                MeExpandPanel {
                    IdentityManager(characters = characters, showMessage = showMessage)
                    Spacer(Modifier.height(6.dp))
                    MeSubRow("编辑名字与城市", "TA 这样称呼你，天气按城市查", "去编辑") {
                        onOpen(SettingsPage.ChatPrefs, "identity")
                    }
                }
            }
            MeSection("常用", "天天会碰的，放最前面")
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MeCommonCard(
                    icon = "▦", title = "模型与密钥", subtitle = "聊天、后台与深度思考",
                    status = primary?.model?.ifBlank { "未设置" } ?: "未设置",
                    note = if (primary?.thinkingMode == "off" || primary == null)
                        "深度思考已关 · 入戏更快" else "深度思考已开 · 回复更慢",
                    expanded = expanded == "model",
                    modifier = Modifier.weight(1f),
                ) { toggle("model") }
                MeCommonCard(
                    icon = "▣", title = "扩展包", subtitle = "角色 / 剧情 / 生活 / 功能",
                    status = "已装 ${plugins.size} 个",
                    note = "同一入口导入",
                    expanded = expanded == "plugins",
                    modifier = Modifier.weight(1f),
                ) { toggle("plugins") }
            }
            if (expanded == "model") {
                MeExpandPanel {
                    MeSubRow("聊天模型", "日常聊天与小剧场共用这一套",
                        primary?.model ?: "未设置") { onOpen(SettingsPage.Model, "chat") }
                    MeSubRow("后台模型", "摘要、选项补生成、记忆提取走它",
                        background?.model ?: "跟随聊天模型") { onOpen(SettingsPage.Model, "background") }
                    MeSubRow("深度思考", "默认关；开着每轮先想很久，入戏明显变慢",
                        when (primary?.thinkingMode) { "low" -> "低"; "high" -> "高"; else -> "关" }
                    ) { onOpen(SettingsPage.Model, "thinking") }
                    MeSubRow("密钥", "只保存在本机，不随备份导出",
                        if (primary?.apiKeySet == true) "已保存 ····" else "未填写",
                    ) { onOpen(SettingsPage.Model, "key") }
                }
            }
            if (expanded == "plugins") {
                MeExpandPanel {
                    MeSubRow("剧情扩展", "连载剧情、场景、世界书",
                        "${plugins.count { it.sceneCount > 0 || it.worldCount > 0 }} 个",
                    ) { onOpen(SettingsPage.Plugins, "story") }
                    MeSubRow("生活扩展", "生活事件、作息、节日仪式",
                        "${plugins.count { it.lifeEventCount + it.routineCount + it.festivalCount > 0 }} 个",
                    ) { onOpen(SettingsPage.Plugins, "life") }
                    MeSubRow("角色扩展", "新 TA 入住，整包人设与日常", "导入入住") {
                        onOpen(SettingsPage.Plugins, "character")
                    }
                    MeSubRow("功能扩展", "语音、语言包等，装后才出现设置", "见扩展包页") {
                        onOpen(SettingsPage.Plugins, "function")
                    }
                    Spacer(Modifier.height(8.dp))
                    Box(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                            .border(1.dp, Palette.Accent, RoundedCornerShape(12.dp))
                            .clickable { onOpen(SettingsPage.Plugins, "import") }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text("导入扩展包", color = Palette.Accent, fontWeight = FontWeight.SemiBold) }
                }
            }

            MeSection("偏好", "聊天与外观")
            PaperCard {
                MeRow("💬", "聊天偏好", "名字、天气、剧场与主动频率",
                    if (settings?.weatherStatus?.any { it.ok } == true) "天气开" else "天气未查",
                    expanded == "chat") { toggle("chat") }
                if (expanded == "chat") {
                    MeSubRow("你的名字", "TA 日常这样称呼你",
                        settings?.userName?.ifBlank { "未填" } ?: "未填") {
                        onOpen(SettingsPage.ChatPrefs, "identity")
                    }
                    MeSubRow("天气查询", "按所在城市，TA 会自然带进对话",
                        settings?.userCity?.ifBlank { "未填城市" } ?: "未填城市") {
                        onOpen(SettingsPage.ChatPrefs, "weather")
                    }
                    MeSwitchRow("小剧场选项", "每轮给出可点的剧情选项",
                        settings?.theaterChoicesEnabled ?: true) { on ->
                        scope.launch {
                            runCatching {
                                Api.putSettings(JSONObject().put("theater_choices_enabled", on))
                            }.onSuccess { settings = it; meCacheSettings = it }
                                .onFailure { showMessage(friendlyError(it, "保存失败。")) }
                        }
                    }
                    MeSwitchRow("流式输出", "回复逐字出现；关掉等整段",
                        settings?.streamingEnabled ?: true) { on ->
                        scope.launch {
                            runCatching {
                                Api.putSettings(JSONObject().put("streaming_enabled", on))
                            }.onSuccess { settings = it; meCacheSettings = it }
                                .onFailure { showMessage(friendlyError(it, "保存失败。")) }
                        }
                    }
                    MeSubRow("主动频率", "TA 主动找你的节奏", "按角色单独设置") {
                        onOpen(SettingsPage.ChatPrefs, "proactive")
                    }
                }
                HorizontalDivider(color = Palette.Line)
                MeRow("◐", "外观", "整页配色，剧场里也可临时切换",
                    if (Palette.isDark) "深茶墨" else "暖纸",
                    expanded == "appearance") { toggle("appearance") }
                if (expanded == "appearance") {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MeAppearanceOption("暖纸", "浅色 · 白天", !Palette.isDark,
                            Color(0xFFF7F1E6), Modifier.weight(1f)) {
                            Palette.applyAppearance(false)
                            context.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
                                .edit().putBoolean("appearance_dark", false).apply()
                        }
                        MeAppearanceOption("深茶墨", "深色 · 夜里", Palette.isDark,
                            Color(0xFF241D16), Modifier.weight(1f)) {
                            Palette.applyAppearance(true)
                            context.getSharedPreferences("tazai_ui", android.content.Context.MODE_PRIVATE)
                                .edit().putBoolean("appearance_dark", true).apply()
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "点一下整页即时切换，全局生效；剧场底部的「暖纸」按钮只是本场临时切换。",
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
            }

            MeSection("数据", "备份与迁移")
            PaperCard {
                MeRow("⛁", "数据与备份", "全量备份、分角色与加密",
                    "${characters.size} 位 TA", expanded == "data") { toggle("data") }
                if (expanded == "data") {
                    MeSubRow("全量备份", "全部 TA、记忆与设置打包导出", "导出 / 导入") {
                        onOpen(SettingsPage.Data, "full")
                    }
                    MeSubRow("分角色导出/导入", "只搬一位 TA 的全部资料",
                        "${characters.size} 位 TA") { onOpen(SettingsPage.Data, "character") }
                    MeSubRow("加密备份", "导出时可选设口令，导入时需输口令", "导出时选择") {
                        onOpen(SettingsPage.Data, "encryption")
                    }
                }
            }

            MeSection("安全", "打开应用时验证")
            PaperCard {
                val lockOn = AppLock.hasPin(context)
                MeRow("🔒", "应用锁", "指纹与密码",
                    if (lockOn) "已开启" else "未开启",
                    expanded == "lock") { toggle("lock") }
                if (expanded == "lock") {
                    MeSubRow("指纹与密码", "打开应用先确认是你",
                        if (lockOn) "已设置" else "未设置") { onOpen(SettingsPage.AppLock, "") }
                }
            }

            MeSection("关于", "低频项沉底")
            PaperCard {
                val version = AppUpdate.currentVersionName(context)
                MeRow("↻", "检查更新", "当前版本 v$version", "查看",
                    expanded == "update") { toggle("update") }
                if (expanded == "update") {
                    MeSubRow("v$version", "覆盖安装不丢数据", "检查更新") {
                        onOpen(SettingsPage.Update, "")
                    }
                    Text(
                        "有新版时这里会显示版本号与更新内容，点开即可下载安装包。",
                        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                    )
                }
                HorizontalDivider(color = Palette.Line)
                MeRow("▤", "运行日志", "排查回复失败等问题", "查看",
                    expanded == "logs") { toggle("logs") }
                if (expanded == "logs") {
                    MeSubRow("最近记录", "回复失败会自动重试并记在这里", "今天") {
                        onOpen(SettingsPage.Logs, "view")
                    }
                    MeSubRow("导出日志", "出问题时发一份即可定位", "导出") {
                        onOpen(SettingsPage.Logs, "export")
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
            Text(
                "TA在 v${AppUpdate.currentVersionName(context)} · 数据保存在本机",
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                modifier = Modifier.fillMaxWidth(),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Spacer(Modifier.height(28.dp))
        }
    }
}

@Composable
private fun MeSection(title: String, note: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 9.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Text(note, style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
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
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(10.dp))
            Text(status, color = Palette.Accent, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(note, style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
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
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(status, color = Palette.Accent, fontWeight = FontWeight.Bold,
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
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
        }
        Text(value, style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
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
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
    HorizontalDivider(color = Palette.Line.copy(alpha = 0.6f))
}

@Composable
private fun MeAppearanceOption(
    name: String, note: String, selected: Boolean, swatch: Color,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    Row(
        modifier.clip(RoundedCornerShape(13.dp))
            .background(if (selected) Palette.AccentSoft else Palette.Card)
            .border(1.dp, if (selected) Palette.Accent else Palette.Line, RoundedCornerShape(13.dp))
            .clickable { onClick() }.padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(24.dp).clip(CircleShape).background(swatch)
            .border(1.dp, Palette.Line, CircleShape))
        Spacer(Modifier.width(10.dp))
        Column {
            Text(name, fontWeight = FontWeight.SemiBold)
            Text(note, style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
        }
    }
}

// 「我」页进程内缓存（0.1.14）：返回时先显示、后台刷新，避免整页重载卡顿。
private var meCacheSettings: AppSettings? = null
private var meCacheProfiles: List<ModelProfile> = emptyList()
private var meCachePlugins: List<InstalledPluginInfo> = emptyList()
