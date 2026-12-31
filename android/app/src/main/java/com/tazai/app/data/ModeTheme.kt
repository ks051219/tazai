package com.tazai.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * 0.1.15：角色模式预设 + 主题包的数据层（纯解析、容错，旧后端缺字段不崩）。
 *
 * 模式接口约定：mode = long / light / oneshot；
 * mode_switches = {proactive, memory_extract, diary, relationship_growth,
 * random_events, hearts, life_events, weekly_line, shared_moments} 布尔对象，
 * 随角色创建/导入/更新发送，详情/列表同名字段回读。
 * 0.1.17 起 random_events（扩展包随机事件）与 hearts（TA 的心事）、
 * life_events（生活事件）是三个独立开关，关随机事件只关随机事件。
 *
 * 主题接口约定：已装扩展包 manifest.contents.themes 数组，每项
 * {id, name, colors{primary, background, surface, text, muted}, font,
 *  corner_radius, bubble, background_image, festival{date, advance_days}}。
 * 后端也可能把 themes 直接放在插件对象或 contents 下，解析时多位置容错。
 */

// ---------- 角色模式预设 ----------

val CHARACTER_MODES: List<Pair<String, String>> = listOf(
    "long" to "长期养成",
    "light" to "轻陪伴",
    "oneshot" to "一次性剧情",
)

fun normalizeCharacterMode(raw: String): String = when (raw.trim().lowercase()) {
    "light", "轻陪伴" -> "light"
    "oneshot", "one_shot", "one-shot", "一次性剧情", "一次性" -> "oneshot"
    else -> "long"
}

fun characterModeLabel(mode: String): String =
    CHARACTER_MODES.firstOrNull { it.first == normalizeCharacterMode(mode) }?.second ?: "长期养成"

fun characterModeHint(mode: String): String = when (normalizeCharacterMode(mode)) {
    "light" -> "日常陪聊为主：记得重要的事，少主动打扰，不催成长。"
    "oneshot" -> "演完一段故事就好：不写日记、不长期记忆、不主动找你。"
    else -> "守晨昏，候归来：记忆、日记、成长、主动联系都开着。"
}

// ---------- 记性性格档位（五档，默认均衡） ----------

/** 五档记性性格：内部 key to 人话档名，顺序即选择器展示顺序。 */
val MEMORY_TIERS: List<Pair<String, String>> = listOf(
    "strong" to "记得牢",
    "forgetful" to "容易忘",
    "sweet" to "只记甜蜜",
    "grudging" to "记仇",
    "balanced" to "均衡",
)

/** 档位归一：认 key 与中文档名，不认识/为空一律均衡（旧后端默认）。 */
fun normalizeMemoryTier(raw: String): String = when (raw.trim().lowercase()) {
    "strong", "记得牢" -> "strong"
    "forgetful", "容易忘", "健忘" -> "forgetful"
    "sweet", "只记甜蜜" -> "sweet"
    "grudging", "记仇", "有点记仇" -> "grudging"
    else -> "balanced"
}

fun memoryTierLabel(tier: String): String =
    MEMORY_TIERS.firstOrNull { it.first == normalizeMemoryTier(tier) }?.second ?: "均衡"

/** 每档一句话人话说明（不露任何数字）。 */
fun memoryTierHint(tier: String): String = when (normalizeMemoryTier(tier)) {
    "strong" -> "说过的事都记得，小事也不容易忘。"
    "forgetful" -> "小事转头就忘，不翻旧账，只有要紧事留得住。"
    "sweet" -> "开心的事记得牢牢的，不愉快很快翻篇。"
    "grudging" -> "受的委屈记得清清楚楚，哄好了才慢慢放下。"
    else -> "重要的事记得住，小事慢慢淡去。"
}

/** 角色/预览对象里读 memory_tier（兼容 memory_personality 字段名）。 */
fun parseMemoryTier(o: JSONObject): String {
    val direct = o.optSafeText("memory_tier").trim()
    if (direct.isNotEmpty()) return normalizeMemoryTier(direct)
    return normalizeMemoryTier(o.optSafeText("memory_personality").trim())
}

/**
 * 模式单项开关（资料页可逐个改，改动不改变预设名）。
 * randomEvents / hearts / lifeEvents 三个开关互相独立（0.1.17 拆分）：
 * 界面上只露「随机事件」一个开关，改它时 hearts/lifeEvents 原样保留，
 * 不能再像旧版那样把随机事件的值同时写进 hearts 和 life_events。
 */
data class ModeSwitches(
    val proactive: Boolean = true,
    val memory: Boolean = true,
    val diary: Boolean = true,
    val growth: Boolean = true,
    val randomEvents: Boolean = true,
    val hearts: Boolean = true,
    val lifeEvents: Boolean = true,
    val weeklyLine: Boolean = true,
    val sharedMoments: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("proactive", proactive)
        .put("memory_extract", memory)
        .put("diary", diary)
        .put("relationship_growth", growth)
        .put("random_events", randomEvents)
        .put("hearts", hearts)
        .put("life_events", lifeEvents)
        .put("weekly_line", weeklyLine)
        .put("shared_moments", sharedMoments)
}

fun defaultModeSwitches(mode: String): ModeSwitches = when (normalizeCharacterMode(mode)) {
    "light" -> ModeSwitches(
        proactive = false, memory = true, diary = false,
        growth = true, randomEvents = false,
        hearts = false, lifeEvents = false,
        weeklyLine = false, sharedMoments = false,
    )
    // 一次性剧情：随机事件默认关，心事/生活事件也不生成（演完就走）。
    "oneshot" -> ModeSwitches(
        proactive = false, memory = false, diary = false,
        growth = false, randomEvents = false,
        hearts = false, lifeEvents = false,
        weeklyLine = false, sharedMoments = false,
    )
    else -> ModeSwitches()
}

/**
 * mode_switches 容错解析：对象 / JSON 字符串 / 缺失都安全；
 * 单项缺失时按该模式预设默认值补齐，怪值（数字、字符串布尔）也认。
 */
fun parseModeSwitches(raw: Any?, mode: String): ModeSwitches {
    val defaults = defaultModeSwitches(mode)
    val o = when (raw) {
        is JSONObject -> raw
        is String -> runCatching { JSONObject(raw) }.getOrNull()
        else -> null
    } ?: return defaults
    fun pick(vararg keys: String, fallback: Boolean): Boolean {
        for (k in keys) if (o.has(k) && !o.isNull(k)) return o.optFlexibleBoolean(k, fallback)
        return fallback
    }
    // 随机事件三开关拆分（0.1.17）：
    // - 后端回了 random_events：以它为准，hearts/life_events 各认各的。
    // - 没回 random_events（旧数据）：旧版把随机事件开关同时写进
    //   hearts/life_events，那两个值其实是随机事件的旧影子——
    //   拿它还原 randomEvents，hearts/lifeEvents 回到该模式预设默认，
    //   免得用户当年只关了随机事件，心事和生活事件却一直陪关。
    val randomKeys = listOf("random_events", "random_event", "random_events_enabled")
    val hasRandom = randomKeys.any { o.has(it) && !o.isNull(it) }
    val legacyRandom = when {
        o.has("hearts") && !o.isNull("hearts") ->
            o.optFlexibleBoolean("hearts", defaults.randomEvents)
        o.has("life_events") && !o.isNull("life_events") ->
            o.optFlexibleBoolean("life_events", defaults.randomEvents)
        else -> defaults.randomEvents
    }
    return ModeSwitches(
        proactive = pick("proactive", "proactive_enabled", fallback = defaults.proactive),
        memory = pick("memory_extract", "memory", "memory_enabled", "long_term_memory", fallback = defaults.memory),
        diary = pick("diary", "diary_enabled", fallback = defaults.diary),
        growth = pick("relationship_growth", "growth", "growth_enabled", "relationship_growth", fallback = defaults.growth),
        randomEvents = if (hasRandom) {
            pick(*randomKeys.toTypedArray(), fallback = defaults.randomEvents)
        } else {
            legacyRandom
        },
        hearts = if (hasRandom) {
            pick("hearts", fallback = defaults.hearts)
        } else {
            defaults.hearts
        },
        lifeEvents = if (hasRandom) {
            pick("life_events", fallback = defaults.lifeEvents)
        } else {
            defaults.lifeEvents
        },
        weeklyLine = pick("weekly_line", fallback = defaults.weeklyLine),
        sharedMoments = pick("shared_moments", fallback = defaults.sharedMoments),
    )
}

/** 角色对象里读 mode：字符串，或 {id/type/value} 对象形状都认。 */
fun parseCharacterMode(o: JSONObject): String {
    val direct = o.optSafeText("mode").trim()
    if (direct.isNotEmpty()) return normalizeCharacterMode(direct)
    val obj = o.optJSONObject("mode") ?: return "long"
    return normalizeCharacterMode(
        obj.optSafeText("id").ifBlank { obj.optSafeText("type") }
            .ifBlank { obj.optSafeText("value") }
    )
}

// ---------- 主题包 ----------

data class ThemeSpec(
    val id: String,
    val name: String,
    val pluginId: String = "",
    val pluginName: String = "",
    val primary: String = "",
    val background: String = "",
    val surface: String = "",
    val text: String = "",
    val muted: String = "",
    /** serif / sans / mono / cursive 等，未知值按默认字体。 */
    val font: String = "",
    /** 圆角 dp，null = 用默认 18。 */
    val cornerRadius: Int? = null,
    /** round / square / tail，未知按 tail（现有气泡样子）。 */
    val bubbleStyle: String = "",
    val bubbleRadius: Int? = null,
    val bubbleOwnColor: String = "",
    val bubbleOtherColor: String = "",
    /** 本机文件路径 / data: URI / 附件名；认不出的不显示背景图。 */
    val backgroundImage: String = "",
    /** MM-DD 或 YYYY-MM-DD，空 = 不是节日主题。 */
    val festivalDate: String = "",
    val festivalAdvanceDays: Int = 0,
) {
    /** 全局唯一键：插件 id + 主题 id，本地持久化用这个。 */
    val key: String get() = "$pluginId/$id"
    val isFestival: Boolean get() = festivalDate.isNotBlank()
}

private fun JSONObject.textOf(vararg keys: String): String {
    for (k in keys) {
        val v = optSafeText(k).trim()
        if (v.isNotEmpty()) return v
    }
    return ""
}

private fun JSONObject.intOf(vararg keys: String): Int? {
    for (k in keys) {
        if (!has(k) || isNull(k)) continue
        when (val v = opt(k)) {
            is Number -> return v.toInt()
            is String -> v.trim().removeSuffix("dp").trim().toIntOrNull()?.let { return it }
        }
    }
    return null
}

/** font/bubble 可能是字符串，也可能是 {family|name|style|shape, radius, own, other} 对象。 */
private fun parseThemeSpec(o: JSONObject, pluginId: String, pluginName: String): ThemeSpec? {
    val id = o.textOf("id", "key").ifBlank { o.textOf("name") }
    if (id.isBlank()) return null
    val colors = o.optJSONObject("colors") ?: o.optJSONObject("color") ?: JSONObject()
    val fontRaw = o.opt("font")
    val font = when (fontRaw) {
        is JSONObject -> fontRaw.textOf("family", "name", "id")
        else -> o.textOf("font", "font_family")
    }
    val bubbleRaw = o.opt("bubble")
    val bubbleObj = bubbleRaw as? JSONObject
    val bubbleStyle = bubbleObj?.textOf("style", "shape", "type")
        ?: o.textOf("bubble", "bubble_style")
    val festival = o.optJSONObject("festival") ?: o.optJSONObject("auto_switch")
    val bgObj = o.optJSONObject("background")
    return ThemeSpec(
        id = id,
        name = o.textOf("name", "title").ifBlank { id },
        pluginId = pluginId,
        pluginName = pluginName,
        primary = colors.textOf("primary", "accent").ifBlank { o.textOf("primary") },
        background = colors.textOf("background", "bg", "paper").ifBlank { o.textOf("background") },
        surface = colors.textOf("surface", "card").ifBlank { o.textOf("surface") },
        text = colors.textOf("text", "ink", "on_background").ifBlank { o.textOf("text") },
        muted = colors.textOf("muted", "secondary_text").ifBlank { o.textOf("muted") },
        font = font,
        cornerRadius = o.intOf("corner_radius", "cornerRadius", "radius")?.coerceIn(0, 40),
        bubbleStyle = bubbleStyle,
        bubbleRadius = (bubbleObj?.intOf("radius", "corner_radius")
            ?: o.intOf("bubble_radius"))?.coerceIn(0, 36),
        bubbleOwnColor = bubbleObj?.textOf("own", "own_color", "mine", "user")
            ?: colors.textOf("bubble_self", "bubble_own").ifBlank { o.textOf("bubble_own_color") },
        bubbleOtherColor = bubbleObj?.textOf("other", "other_color", "theirs", "assistant")
            ?: colors.textOf("bubble_other").ifBlank { o.textOf("bubble_other_color") },
        backgroundImage = o.textOf(
            "background_image", "backgroundImage", "bg_image", "image", "wallpaper",
        ).ifBlank { if (bgObj?.textOf("type") == "image") bgObj.textOf("path", "value") else "" },
        festivalDate = festival?.textOf("date", "day")?.ifBlank { festival.optJSONArray("dates")?.optString(0) ?: "" } ?: o.textOf("festival_date"),
        festivalAdvanceDays = (festival?.intOf("advance_days", "advance", "days_before")
            ?: o.intOf("festival_advance_days") ?: 0).coerceIn(0, 60),
    )
}

/** 在插件对象的多个可能位置找 themes 数组（manifest 可能是对象或 JSON 字符串）。 */
private fun themeArraysOf(o: JSONObject): List<JSONArray> {
    val out = mutableListOf<JSONArray>()
    fun add(arr: JSONArray?) { if (arr != null && arr.length() > 0) out += arr }
    add(o.optJSONArray("themes"))
    add(o.optJSONObject("contents")?.optJSONArray("themes"))
    val manifest = when (val m = o.opt("manifest")) {
        is JSONObject -> m
        is String -> runCatching { JSONObject(m) }.getOrNull()
        else -> null
    }
    if (manifest != null) {
        add(manifest.optJSONArray("themes"))
        add(manifest.optJSONObject("contents")?.optJSONArray("themes"))
    }
    return out
}

/** 从一个已装扩展包对象里读全部主题；同 id 去重，坏条目跳过不拖死整表。 */
fun parseThemesFromPlugin(o: JSONObject): List<ThemeSpec> {
    val pluginId = o.optSafeText("id").trim()
    val pluginName = o.optSafeText("name").trim()
    val seen = mutableSetOf<String>()
    val result = mutableListOf<ThemeSpec>()
    for (arr in themeArraysOf(o)) {
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val spec = runCatching { parseThemeSpec(item, pluginId, pluginName) }
                .getOrNull() ?: continue
            if (seen.add(spec.key)) result += spec
        }
    }
    return result
}

/**
 * 插件内容计数容错：先认 counts.<key>，没有就数 contents / manifest.contents
 * 下同名数组长度（后端 counts 没跟上新内容类型时预览也不瞎报 0）。
 */
fun pluginContentCount(o: JSONObject, key: String): Int {
    val counted = o.optJSONObject("counts")?.optInt(key, 0)?.coerceAtLeast(0) ?: 0
    if (counted > 0) return counted
    var best = o.optJSONArray(key)?.length() ?: 0
    best = maxOf(best, o.optJSONObject("contents")?.optJSONArray(key)?.length() ?: 0)
    val manifest = when (val m = o.opt("manifest")) {
        is JSONObject -> m
        is String -> runCatching { JSONObject(m) }.getOrNull()
        else -> null
    }
    if (manifest != null) {
        best = maxOf(best, manifest.optJSONArray(key)?.length() ?: 0)
        best = maxOf(
            best,
            manifest.optJSONObject("contents")?.optJSONArray(key)?.length() ?: 0,
        )
    }
    return best
}

// ---------- 节日主题日期 ----------

/** 解析 MM-DD / YYYY-MM-DD → (年?, 月, 日)；认不出返回 null。 */
fun parseFestivalDate(raw: String): Triple<Int?, Int, Int>? {
    val parts = raw.trim().split("-", "/", ".").mapNotNull { it.trim().toIntOrNull() }
    val (year, month, day) = when (parts.size) {
        2 -> Triple(null, parts[0], parts[1])
        3 -> Triple(parts[0], parts[1], parts[2])
        else -> return null
    }
    if (month !in 1..12 || day !in 1..31) return null
    return Triple(year, month, day)
}

private fun dayOfYear(year: Int, month: Int, day: Int): Int {
    val cal = Calendar.getInstance()
    cal.clear()
    cal.set(year, month - 1, day)
    return cal.get(Calendar.DAY_OF_YEAR)
}

private fun daysInYear(year: Int): Int {
    val cal = Calendar.getInstance()
    cal.clear()
    cal.set(year, 11, 31)
    return cal.get(Calendar.DAY_OF_YEAR)
}

/**
 * 节日主题是否在生效窗内：节日当天往前 advance_days 天起、到当天止。
 * MM-DD 按每年同一天算（跨年窗口也认，如 1 月 1 日提前 3 天从 12 月 29 日起）；
 * YYYY-MM-DD 只在那一年生效。
 */
fun isFestivalThemeActive(spec: ThemeSpec, year: Int, month: Int, day: Int): Boolean {
    val (festYear, festMonth, festDay) = parseFestivalDate(spec.festivalDate) ?: return false
    if (festYear != null && festYear != year) return false
    val advance = spec.festivalAdvanceDays.coerceIn(0, 60)
    val today = dayOfYear(year, month, day)
    val fest = dayOfYear(year, festMonth, festDay)
    if (today in (fest - advance)..fest) return true
    // 跨年：节日 在明年年初、今天在今年年末的提前窗里（仅每年节日）。
    if (festYear == null && fest - advance < 1) {
        val wrappedStart = daysInYear(year) + (fest - advance)
        if (today >= wrappedStart) return true
    }
    return false
}

fun isFestivalThemeActiveToday(spec: ThemeSpec): Boolean {
    val now = Calendar.getInstance()
    return isFestivalThemeActive(
        spec,
        now.get(Calendar.YEAR),
        now.get(Calendar.MONTH) + 1,
        now.get(Calendar.DAY_OF_MONTH),
    )
}

/**
 * 主题包按角色关闭（0.1.17）：扩展包在某角色名下被关掉时，
 * 它带的主题对这位角色不生效——节日自动换、角色绑定、全局所选
 * 三条路都绕不过去；离开这位角色（characterId=null）不受影响。
 * [disabledPluginIdsByCharacter]：角色 id → 该角色名下已关闭的插件 id 集。
 */
fun themeEnabledForCharacter(
    spec: ThemeSpec,
    characterId: Long?,
    disabledPluginIdsByCharacter: Map<Long, Set<String>>,
): Boolean {
    if (characterId == null) return true
    val disabled = disabledPluginIdsByCharacter[characterId] ?: return true
    return spec.pluginId !in disabled
}

/**
 * 生效主题挑选（纯函数，ThemeStore.applyFor 用它）：
 * 节日窗内 > 当前角色绑定 > 全局所选；每一档先过按角色关闭判定，
 * 被关掉的那档跳过、落到下一档，全被关就返回 null（退回暖纸/深茶墨）。
 */
fun pickEffectiveTheme(
    themes: List<ThemeSpec>,
    boundKey: String?,
    globalKey: String,
    characterId: Long?,
    disabledPluginIdsByCharacter: Map<Long, Set<String>>,
    isFestivalActive: (ThemeSpec) -> Boolean,
): ThemeSpec? {
    fun allowed(spec: ThemeSpec?): ThemeSpec? = spec?.takeIf {
        themeEnabledForCharacter(it, characterId, disabledPluginIdsByCharacter)
    }
    val byKey = themes.associateBy { it.key }
    val festival = themes.firstOrNull { isFestivalActive(it) && allowed(it) != null }
    return festival
        ?: allowed(boundKey?.let { byKey[it] })
        ?: allowed(byKey[globalKey])
}
