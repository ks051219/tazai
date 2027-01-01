package com.tazai.app.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.tazai.app.data.Api
import com.tazai.app.data.CharacterItem
import com.tazai.app.data.ThemeSpec
import com.tazai.app.data.isFestivalThemeActiveToday
import com.tazai.app.data.pickEffectiveTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 主题包前端（0.1.15）：已装扩展包 manifest.contents.themes → 外观可选、
 * 可按角色绑定（本机持久化）、节日窗内自动换；无主题包保持暖纸/深茶墨。
 *
 * 生效优先级：节日主题（窗内）> 当前角色绑定 > 全局所选 > 暖纸/深茶墨。
 * 选择与绑定只存本机 SharedPreferences（tazai_ui），不进后端、不随备份走。
 */
object ThemeStore {
    private const val PREFS = "tazai_ui"
    private const val KEY_DARK = "appearance_dark"
    private const val KEY_GLOBAL = "theme_global_key"
    private const val KEY_BINDINGS = "theme_bindings_json"
    private const val KEY_FONT_LEVEL = "font_scale_level"

    /** 已装扩展包里的全部主题（后端列表刷新后更新）。 */
    var themes by mutableStateOf<List<ThemeSpec>>(emptyList())
    var loaded by mutableStateOf(false)

    /**
     * 按角色关闭的扩展包（0.1.17）：角色 id → 该角色名下已关闭的插件 id。
     * 主题判定要带上它，包对某位 TA 关了，主题就不能再对 TA 生效。
     */
    private var disabledPluginsByCharacter: Map<Long, Set<String>> = emptyMap()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun globalKey(context: Context): String = prefs(context).getString(KEY_GLOBAL, "") ?: ""

    fun bindings(context: Context): Map<Long, String> {
        val raw = prefs(context).getString(KEY_BINDINGS, "") ?: ""
        if (raw.isBlank()) return emptyMap()
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = mutableMapOf<Long, String>()
        o.keys().forEach { k ->
            val id = k.toLongOrNull() ?: return@forEach
            val v = o.optString(k).trim()
            if (v.isNotEmpty()) out[id] = v
        }
        return out
    }

    fun fontLevel(context: Context): Int =
        prefs(context).getInt(KEY_FONT_LEVEL, 1).coerceIn(0, 3)

    /** 启动时先按本机选择上色（字号+暖纸/深茶墨），主题列表回来再补主题。 */
    fun initFromPrefs(context: Context) {
        Palette.fontScaleLevel = fontLevel(context)
        Palette.applyAppearance(prefs(context).getBoolean(KEY_DARK, false))
    }

    fun setFontLevel(context: Context, level: Int) {
        Palette.fontScaleLevel = level.coerceIn(0, 3)
        prefs(context).edit().putInt(KEY_FONT_LEVEL, Palette.fontScaleLevel).apply()
    }

    /** 选暖纸/深茶墨 = 清掉全局主题（角色绑定与节日主题不受影响）。 */
    fun selectBaseAppearance(context: Context, dark: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_DARK, dark)
            .remove(KEY_GLOBAL)
            .apply()
        applyFor(context, currentCharacterId)
    }

    fun selectGlobalTheme(context: Context, spec: ThemeSpec) {
        prefs(context).edit().putString(KEY_GLOBAL, spec.key).apply()
        applyFor(context, currentCharacterId)
    }

    /** 绑定/解绑某角色主题；spec=null 为跟随全局。 */
    fun bindCharacter(context: Context, characterId: Long, spec: ThemeSpec?) {
        val next = bindings(context).toMutableMap()
        if (spec == null) next.remove(characterId) else next[characterId] = spec.key
        val o = JSONObject()
        next.forEach { (id, key) -> o.put(id.toString(), key) }
        prefs(context).edit().putString(KEY_BINDINGS, o.toString()).apply()
        applyFor(context, currentCharacterId)
    }

    /** 当前页面角色（App 路由变化时写入），决定绑定主题是否生效。 */
    var currentCharacterId: Long? = null

    /** 拉已装扩展包主题并按当前上下文生效；失败静默保持现状。 */
    suspend fun refresh(context: Context) {
        runCatching { Api.plugins() }.onSuccess { plugins ->
            themes = plugins.flatMap { it.themes }
            // 插件的 characters[] 带每位角色名下的 enabled；关掉的记下来，
            // applyFor 挑主题时逐档过滤。没列出的角色按开启处理。
            val disabled = mutableMapOf<Long, MutableSet<String>>()
            plugins.forEach { plugin ->
                plugin.characters.forEach { state ->
                    if (!state.enabled) {
                        disabled.getOrPut(state.characterId) { mutableSetOf() }
                            .add(plugin.id)
                    }
                }
            }
            disabledPluginsByCharacter = disabled
            loaded = true
            applyFor(context, currentCharacterId)
        }
    }

    /**
     * 按优先级算出生效主题并应用；节日窗、绑定、全局都对不上已装主题时
     * （包被卸了）自动退回暖纸/深茶墨，不留残色。
     */
    fun applyFor(context: Context, characterId: Long?) {
        currentCharacterId = characterId
        // 优先级节日 > 绑定 > 全局，每档先过按角色关闭判定（pickEffectiveTheme）。
        val spec = pickEffectiveTheme(
            themes = themes,
            boundKey = characterId?.let { bindings(context)[it] },
            globalKey = globalKey(context),
            characterId = characterId,
            disabledPluginIdsByCharacter = disabledPluginsByCharacter,
            isFestivalActive = { isFestivalThemeActiveToday(it) },
        )
        if (spec != null) {
            Palette.applyTheme(spec)
        } else {
            Palette.applyAppearance(prefs(context).getBoolean(KEY_DARK, false))
        }
    }
}

val FONT_LEVEL_LABELS = listOf("小", "标准", "大", "特大")

/**
 * 外观展开区（「我」页）：暖纸/深茶墨 + 主题包列表 + 按角色绑定 + 字号滑杆。
 * 拆成几个小 composable，避免大方法寄存器溢出。
 */
@Composable
fun AppearancePanel(characters: List<CharacterItem>, showMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { scope.launch { ThemeStore.refresh(context) } }
    val globalKey = remember(ThemeStore.themes, Palette.activeThemeKey) {
        ThemeStore.globalKey(context)
    }
    AppearanceBaseRow(globalKey, context)
    Spacer(Modifier.height(10.dp))
    ThemePackList(globalKey) { spec ->
        ThemeStore.selectGlobalTheme(context, spec)
        showMessage("已换上主题「${spec.name}」。")
    }
    if (ThemeStore.themes.isNotEmpty() && characters.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        CharacterThemeBindings(characters)
    }
    Spacer(Modifier.height(14.dp))
    FontScaleSlider()
    Spacer(Modifier.height(6.dp))
    Text(
        t("点一下整页即时切换，全局生效；剧场底部的「暖纸」按钮只是本场临时切换。") +
            t("节日主题到了日子会自动换上，过完自动换回。"),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
}

/** 暖纸/深茶墨二选一行（从 AppearancePanel 拆出，纯 UI）。 */
@Composable
private fun AppearanceBaseRow(globalKey: String, context: Context) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AppearanceBaseOption(
            t("暖纸"), t("浅色 · 白天"), globalKey.isEmpty() && !Palette.isDark,
            Color(0xFFF7F1E6), Modifier.weight(1f),
        ) { ThemeStore.selectBaseAppearance(context, dark = false) }
        AppearanceBaseOption(
            t("深茶墨"), t("深色 · 夜里"), globalKey.isEmpty() && Palette.isDark &&
                Palette.activeThemeKey.isEmpty(),
            Color(0xFF241D16), Modifier.weight(1f),
        ) { ThemeStore.selectBaseAppearance(context, dark = true) }
    }
}

@Composable
private fun AppearanceBaseOption(
    name: String, note: String, selected: Boolean, swatch: Color,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    Row(
        modifier.clip(RoundedCornerShape(Palette.cornerRadius.dp))
            .background(if (selected) Palette.AccentSoft else Palette.Card)
            .border(
                1.dp, if (selected) Palette.Accent else Palette.Line,
                RoundedCornerShape(Palette.cornerRadius.dp),
            )
            .clickable { onClick() }.padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(24.dp).clip(CircleShape).background(swatch)
                .border(1.dp, Palette.Line, CircleShape)
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(t(name), fontWeight = FontWeight.SemiBold)
            Text(t(note), style = MaterialTheme.typography.bodySmall, color = Palette.Muted)
        }
    }
}

@Composable
private fun ThemePackList(globalKey: String, onSelect: (ThemeSpec) -> Unit) {
    Text(t("主题包"), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(4.dp))
    if (ThemeStore.themes.isEmpty()) {
        Text(
            if (ThemeStore.loaded) {
                t("还没装带主题的扩展包。装了主题包后，这里就能选，整页配色、气泡和圆角一起换。")
            } else {
                t("正在看已装的扩展包里有没有主题…")
            },
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
        return
    }
    ThemeStore.themes.forEach { spec ->
        ThemePackRow(spec, selected = spec.key == globalKey) { onSelect(spec) }
    }
}

@Composable
private fun ThemePackRow(spec: ThemeSpec, selected: Boolean, onClick: () -> Unit) {
    val festivalNow = isFestivalThemeActiveToday(spec)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp)
            .clip(RoundedCornerShape(Palette.cornerRadius.dp))
            .background(if (selected) Palette.AccentSoft else Palette.Card)
            .border(
                1.dp, if (selected) Palette.Accent else Palette.Line,
                RoundedCornerShape(Palette.cornerRadius.dp),
            )
            .clickable { onClick() }.padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ThemeSwatches(spec)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                spec.name + if (festivalNow) t(" · 节日生效中") else "",
                fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                t(themePackSubtitle(spec)),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) Text("✓", color = Palette.Accent, fontWeight = FontWeight.Bold)
    }
}

/** 主题行副标题：来源包名 + 节日窗（从 ThemePackRow 拆出，纯文本拼装）。 */
private fun themePackSubtitle(spec: ThemeSpec): String = listOf(
    spec.pluginName.takeIf { it.isNotBlank() },
    spec.festivalDate.takeIf { it.isNotBlank() }
        ?.let { t("节日 $it" + if (spec.festivalAdvanceDays > 0) "，提前 ${spec.festivalAdvanceDays} 天" else "") },
).filterNotNull().joinToString(" · ").ifBlank { t("扩展包主题") }

@Composable
private fun ThemeSwatches(spec: ThemeSpec) {
    Row(horizontalArrangement = Arrangement.spacedBy((-6).dp)) {
        listOf(spec.primary, spec.background, spec.surface, spec.text).forEach { hex ->
            val color = parseHexColor(hex) ?: Palette.AccentSoft
            Box(
                Modifier.size(22.dp).clip(CircleShape).background(color)
                    .border(1.5.dp, Palette.Card, CircleShape)
            )
        }
    }
}

@Composable
private fun CharacterThemeBindings(characters: List<CharacterItem>) {
    val context = LocalContext.current
    var bindings by remember(ThemeStore.themes) {
        mutableStateOf(ThemeStore.bindings(context))
    }
    Text(
        t("按角色绑定主题"), style = MaterialTheme.typography.bodyLarge,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        t("绑了的角色，进 TA 的聊天/手账/剧场就自动换这套，离开换回全局。"),
        style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
    )
    Spacer(Modifier.height(4.dp))
    characters.forEach { c ->
        CharacterBindingRow(
            character = c,
            boundKey = bindings[c.id] ?: "",
        ) { spec ->
            ThemeStore.bindCharacter(context, c.id, spec)
            bindings = ThemeStore.bindings(context)
        }
    }
}

@Composable
private fun CharacterBindingRow(
    character: CharacterItem,
    boundKey: String,
    onBind: (ThemeSpec?) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val boundName = ThemeStore.themes.firstOrNull { it.key == boundKey }?.name
    Box {
        Row(
            Modifier.fillMaxWidth().clickable { open = true }
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Avatar(character.name, character.avatarPath, size = 34)
            Spacer(Modifier.width(10.dp))
            Text(
                character.name, modifier = Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                boundName ?: t("跟随全局"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Accent,
                fontWeight = FontWeight.SemiBold,
            )
            Text(" ▾", color = Palette.Muted)
        }
        ThemedMenu(
            expanded = open,
            onDismiss = { open = false },
            items = bindingMenuItems(boundKey) { spec ->
                open = false; onBind(spec)
            },
        )
    }
}

/** 角色绑定菜单项：跟随全局 + 全部主题（从 CharacterBindingRow 拆出）。 */
private fun bindingMenuItems(
    boundKey: String,
    onPick: (ThemeSpec?) -> Unit,
): List<ThemedMenuItem> = listOf(
    ThemedMenuItem(if (boundKey.isEmpty()) "✓" else "　", t("跟随全局")) {
        onPick(null)
    },
) + ThemeStore.themes.map { spec ->
    ThemedMenuItem(if (spec.key == boundKey) "✓" else "　", spec.name) {
        onPick(spec)
    }
}

/**
 * 外观字号滑杆（小/标准/大/特大四档，0.1.18 修「大」档够不着+发僵）：
 * 旧版滑杆值直接绑档位且截断取整，拖到 2.9 还是 2、拇指被拽回，
 * 拖动中全局字号变化还会打断手势。现在拖动用本地连续值平滑跟手，
 * 标题/标签按就近档位预告，松手吸附到最近一档才全局生效；
 * 四档标签也可直接点选，每档都够得着。
 */
@Composable
private fun FontScaleSlider() {
    val context = LocalContext.current
    val level = Palette.fontScaleLevel
    var dragValue by remember(level) { mutableFloatStateOf(level.toFloat()) }
    val shownLevel = dragValue.toInt().let {
        if (dragValue - it >= 0.5f) it + 1 else it
    }.coerceIn(0, 3)
    FontScaleHeader(shownLevel)
    Slider(
        value = dragValue,
        onValueChange = { dragValue = it.coerceIn(0f, 3f) },
        onValueChangeFinished = {
            ThemeStore.setFontLevel(context, shownLevel)
            dragValue = shownLevel.toFloat()
        },
        valueRange = 0f..3f,
        colors = SliderDefaults.colors(
            thumbColor = Palette.Accent,
            activeTrackColor = Palette.Accent,
            inactiveTrackColor = Palette.Line,
        ),
    )
    FontScaleLabels(shownLevel) { picked ->
        dragValue = picked.toFloat()
        ThemeStore.setFontLevel(context, picked)
    }
    Spacer(Modifier.height(10.dp))
    FontScalePreview()
}

/** 字号标题行（从 FontScaleSlider 拆出，纯 UI）。 */
@Composable
private fun FontScaleHeader(level: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                t("字号"), style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                t("全局生效，聊天、手账、设置一起变。"),
                style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
            )
        }
        Text(
            t(FONT_LEVEL_LABELS[level]), color = Palette.Accent,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** 字号四档刻度标签（从 FontScaleSlider 拆出，纯 UI，防大方法寄存器溢出）。 */
@Composable
private fun FontScaleLabels(level: Int, onPick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth()) {
        FONT_LEVEL_LABELS.forEachIndexed { i, label ->
            Text(
                t(label),
                style = MaterialTheme.typography.bodySmall,
                color = if (i == level) Palette.Accent else Palette.Muted,
                fontWeight = if (i == level) FontWeight.Bold else FontWeight.Normal,
                modifier = Modifier.weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onPick(i) }
                    .padding(vertical = 6.dp),
                textAlign = when (i) {
                    0 -> androidx.compose.ui.text.style.TextAlign.Start
                    FONT_LEVEL_LABELS.lastIndex ->
                        androidx.compose.ui.text.style.TextAlign.End
                    else -> androidx.compose.ui.text.style.TextAlign.Center
                },
            )
        }
    }
}

/** 字号预览气泡：字号与当前主题气泡样子一起看（从 FontScaleSlider 拆出）。 */
@Composable
private fun FontScalePreview() {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
        Box(
            Modifier.clip(bubbleShape(mine = false))
                .background(Palette.OtherBubble)
                .border(1.dp, Palette.Line, bubbleShape(mine = false))
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Text(
                t("就这个大小，看着舒服吗？"),
                style = MaterialTheme.typography.bodyLarge, color = Palette.Ink,
            )
        }
    }
}

/** 气泡形状（主题 bubble 字段）：tail=现有小尾巴，round=全圆角，square=小圆角。 */
fun bubbleShape(mine: Boolean): RoundedCornerShape {
    val r = Palette.bubbleRadius.dp
    return when (Palette.bubbleStyle) {
        "round" -> RoundedCornerShape(r)
        "square" -> RoundedCornerShape(4.dp)
        else -> RoundedCornerShape(
            topStart = r, topEnd = r,
            bottomStart = if (mine) r else 4.dp,
            bottomEnd = if (mine) 4.dp else r,
        )
    }
}
