package com.tazai.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class CharacterItem(
    val id: Long,
    val name: String,
    val age: Int?,
    val summary: String,
    val avatarPath: String,
    val relationship: String,
    val addressTerm: String,
    val statusLine: String,
    // 0.0.17 日常活人感：作息状态（随时间变）与相识天数；旧后端缺字段时为空。
    val routineStatus: String = "",
    val daysTogether: Int? = null,
    // 0.0.18 阶段解锁：与详情同字段，旧后端缺字段时为空。
    val stage: Int = 0,
    val stageName: String = "",
    val stageUnlockText: String = "",
    val stageNextHint: String = "",
    // 0.0.19 对话/手账两页区分：最近消息（对话页）与日记/纪念日（手账页）。
    val lastMessage: String = "",
    val lastMessageAt: String = "",
    val lastMessageRole: String = "",
    // 对话未读条数（TA 的日常消息，游标之后）；旧后端缺字段为 0。
    val unreadCount: Int = 0,
    val diarySnippet: String = "",
    val nextAnniversary: String = "",
    // 0.0.20 手账更新提示：有新日记/新记忆未看时非空，红点据此显示。
    val journalUpdate: String = "",
    // 0.1.18 角色性别：女/男/其他；判不出为 ""（未知），绝不默认「女」。
    val gender: String = "",
    // 0.1.15 角色模式预设：long/light/oneshot，旧后端缺字段按长期养成。
    val mode: String = "long",
    // 记性性格档位 key，旧后端缺字段按均衡。
    val memoryTier: String = "balanced",
    /** TA 的音色 ID（0.4.0），空=用全局默认音色。 */
    val voiceId: String = "",
) {
    /** 第三人称代词：女→她，男→他，其他/未知→TA（未知不冒充「她」）。 */
    val pronoun: String get() = pronounForGender(gender)
}

/**
 * 性别归一（0.1.18 扩表）：常见中英文写法归到女/男/其他；
 * 判不出（空、未知、不填、怪值）返回 "" 表示未知，调用方必须
 * 让用户确认，绝不静默变「女」。
 */
fun normalizeGender(raw: String): String = when (raw.trim().lowercase(Locale.ROOT)) {
    "女", "女性", "女生", "女孩", "女子", "她", "f", "female", "woman", "girl" -> "女"
    "男", "男性", "男生", "男孩", "男子", "他", "m", "male", "man", "boy" -> "男"
    "其他", "其它", "非二元", "无性别", "双性", "other", "nonbinary",
    "non-binary", "nb", "ta" -> "其他"
    else -> ""
}

/** 性别是否已确认（女/男/其他之一）；未知时建/导入/入住必须弹确认。 */
fun isGenderKnown(raw: String): Boolean = normalizeGender(raw).isNotEmpty()

fun pronounForGender(gender: String): String = when (normalizeGender(gender)) {
    "女" -> "她"
    "男" -> "他"
    else -> "TA"
}

val GENDERS = listOf("女", "男", "其他")

/** 用户/身份性别选项：「不填」落库为空串，与角色的强制确认不同。 */
val USER_GENDERS = listOf("女", "男", "其他", "不填")

/** 用户性别显示值：已填显示本身，未填/未知显示「不填」。 */
fun userGenderLabel(raw: String): String =
    normalizeGender(raw).ifBlank { "不填" }

/** 用户性别落库值：「不填」与未知都存空串。 */
fun userGenderValue(label: String): String = normalizeGender(label)

/**
 * 状态胶囊尺寸（0.0.21 修复，0.1.15 列表压扁降到 12sp）：胶囊固定宽 =
 * 5 个中文字符 + 左右内边距。中文字符宽约等于字号（12sp），随系统字号
 * fontScale 放大；另留 2dp 余量防字距/字体度量把第 5 个字挤掉一半。
 */
fun statusCapsuleWidthDp(fontScale: Float): Float =
    5 * 12f * fontScale.coerceIn(0.85f, 1.6f) + 12f + 2f

/** 胶囊内可视文字宽（dp）：总宽减左右内边距 12dp。 */
fun statusCapsuleInnerWidthDp(fontScale: Float): Float =
    statusCapsuleWidthDp(fontScale) - 12f

/** 跑马灯需要滚动的距离（px）：文字真实宽超出可视宽的部分，不超出为 0。 */
fun statusCapsuleOverflowPx(textWidthPx: Int, innerWidthPx: Float): Float =
    (textWidthPx - innerWidthPx).coerceAtLeast(0f)


data class CharacterDetail(
    val id: Long,
    val name: String,
    val age: Int?,
    val summary: String,
    val description: String,
    val avatarPath: String,
    val relationship: String,
    val source: String,
    val addressTerm: String,
    val statusLine: String,
    val closenessText: String,
    val trustText: String,
    val initiativeText: String,
    // 0.0.24 手账三维进度条：后端一直有数值，旧后端缺字段时为 0。
    val closeness: Float = 0f,
    val trust: Float = 0f,
    val initiative: Float = 0f,
    val createdAt: String,
    val importedWorldEntries: Int? = null,
    val routineStatus: String = "",
    val daysTogether: Int? = null,
    // 0.0.18 阶段解锁：五阶段名与解锁人话，旧后端缺字段时为空。
    val stage: Int = 0,
    val stageName: String = "",
    val stageUnlockText: String = "",
    val stageNextHint: String = "",
    val gender: String = "",
    // 0.1.0：城市、卡内指令勾选、情绪。
    val city: String = "",
    val cardSystemPromptLen: Int = 0,
    val cardPostHistoryLen: Int = 0,
    val useCardSystemPrompt: Boolean = false,
    val useCardPostHistory: Boolean = false,
    val emotionText: String = "",
    val emotionReason: String = "",
    // 0.1.1：卡指令全文/原版（可编辑可恢复）、相识日期。
    val cardSystemPrompt: String = "",
    val cardPostHistory: String = "",
    val theaterPrompt: String = "",
    val cardSystemPromptOriginal: String = "",
    val cardPostHistoryOriginal: String = "",
    val metDate: String = "",
    val metDateSet: Boolean = false,
    // 0.1.4（C批）：手动称呼标记与开场白全文（主开场 + 备选）。
    // addressTerm 是当前生效称呼；manual=false 时它是自动称呼，
    // 资料页输入框必须留空，绝不能把自动值当手动值回填提交。
    val addressTermManual: Boolean = false,
    val theaterOpening: String = "",
    val alternateGreetings: List<String> = emptyList(),
    /** 五阶段称呼栏（空=该阶段自动）与各阶段自动值（占位提示）。 */
    val addressTermsByStage: List<String> = List(5) { "" },
    val addressTermsAuto: List<String> = List(5) { "你" },
    // 0.1.15 角色模式预设与单项开关，旧后端缺字段按长期养成全开。
    val mode: String = "long",
    val modeSwitches: ModeSwitches = ModeSwitches(),
    // 记性性格档位 key（只读展示），旧后端缺字段按均衡。
    val memoryTier: String = "balanced",
    // 喜好锚点（0.3.2）：逗号分隔，空=没设置。
    val likes: String = "",
    /** TA 的音色 ID（0.4.0），空=用全局默认音色。 */
    val voiceId: String = "",
) {
    val pronoun: String get() = pronounForGender(gender)
}

/**
 * 资料页称呼输入框的初始值（0.1.4）：只有手动称呼才回填；
 * 自动称呼时留空（当前称呼只作占位提示），否则保存会把自动值
 * 误提交成手动称呼、置上手动标记。
 */
fun addressTermInputValue(detail: CharacterDetail): String =
    if (detail.addressTermManual) detail.addressTerm else ""

/** 五阶段称呼数组容错解析：归一 5 栏，缺失/坏条目按空。 */
fun parseStageTerms(arr: org.json.JSONArray?): List<String> =
    (0 until 5).map { i ->
        arr?.opt(i)?.takeIf { it is String }?.toString()?.trim()?.take(20) ?: ""
    }

/** 开场白全量写拆分结果：第一条是主开场，其余是备选。 */
data class OpeningFields(
    val theaterOpening: String,
    val alternateGreetings: List<String>,
)

/**
 * 主开场 + 备选合成资料页的统一列表（0.1.4）：主开场在前、备选依次在后，
 * 空白条目不进列表（后端删主开场后备选自动顶上，形状与此一致）。
 */
fun mergeOpenings(theaterOpening: String, alternateGreetings: List<String>): List<String> =
    (listOf(theaterOpening) + alternateGreetings).filter { it.isNotBlank() }

/** 统一列表拆回全量写字段：第一条作主开场，其余作备选；空列表两边都空。 */
fun splitOpenings(openings: List<String>): OpeningFields {
    val cleaned = openings.filter { it.isNotBlank() }
    return OpeningFields(
        theaterOpening = cleaned.firstOrNull() ?: "",
        alternateGreetings = cleaned.drop(1),
    )
}

/** 删掉第 index 条开场白；下标越界原样返回。删主开场后下一条自然顶到第一位。 */
fun removeOpening(openings: List<String>, index: Int): List<String> =
    if (index in openings.indices) openings.filterIndexed { i, _ -> i != index } else openings

/** 把第 index 条开场白换成新全文；下标越界原样返回。 */
fun replaceOpening(openings: List<String>, index: Int, text: String): List<String> =
    if (index in openings.indices) {
        openings.mapIndexed { i, old -> if (i == index) text else old }
    } else {
        openings
    }

/** 开场白列表预览：空白折叠成空格后截断，超长加省略号。 */
fun openingPreview(text: String, maxChars: Int = 80): String {
    val flat = text.trim().replace(Regex("\\s+"), " ")
    return if (flat.length <= maxChars) flat else flat.take(maxChars).trimEnd() + "…"
}

/** 关系变化记录（0.0.18）：阶段上升时手账里的一句话。 */
data class RelationshipEvent(
    val id: Long,
    val fromStage: Int,
    val toStage: Int,
    val note: String,
    val createdAt: String,
)

fun parseRelationshipEvents(o: JSONObject): List<RelationshipEvent> {
    val arr = o.optJSONArray("events") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val e = arr.optJSONObject(i) ?: return@mapNotNull null
        val note = e.optSafeText("note").trim()
        if (note.isBlank()) null else RelationshipEvent(
            id = e.optLong("id"),
            fromStage = e.optInt("from_stage"),
            toStage = e.optInt("to_stage"),
            note = note,
            createdAt = e.optSafeText("created_at"),
        )
    }
}

/** 纪念日（0.0.17）：每年同一天，到了那天她会自然地提一句。 */
data class Anniversary(
    val id: Long,
    val characterId: Long,
    val title: String,
    val month: Int,
    val day: Int,
    val isToday: Boolean = false,
) {
    val dateLabel: String get() = "${month}月${day}日"
}

/** 纪念日列表响应 {anniversaries, met_date, days_together}，逐字段容错不抛错。 */
data class AnniversaryInfo(
    val anniversaries: List<Anniversary> = emptyList(),
    val metDate: String = "",
    val daysTogether: Int? = null,
)

fun parseAnniversaryInfo(o: JSONObject): AnniversaryInfo {
    val arr = o.optJSONArray("anniversaries")
    val list = if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { i ->
        val a = arr.optJSONObject(i) ?: return@mapNotNull null
        val title = a.optSafeText("title").trim()
        val month = a.optInt("month")
        val day = a.optInt("day")
        if (title.isBlank() || month !in 1..12 || day !in 1..31) null
        else Anniversary(
            id = a.optLong("id"),
            characterId = a.optLong("character_id"),
            title = title,
            month = month,
            day = day,
            isToday = a.optBoolean("is_today"),
        )
    }
    return AnniversaryInfo(
        anniversaries = list,
        metDate = o.optSafeText("met_date"),
        daysTogether = if (o.isNull("days_together")) null
            else o.optInt("days_together").takeIf { it > 0 },
    )
}

/** 状态栏字段：酒馆正则规则在剧场里产出的 label:value。 */
data class StatusField(
    val label: String,
    val value: String,
)

/**
 * 状态栏数值解析（0.1.0 前置修复）：值开头是 X/100 或纯数字（0-100）即成条，
 * 尾注括号文字保留为 note 显示，不因带尾注降级纯文本。
 * 返回 (数值, 尾注)；非数值返回 null。
 */
fun parseStatusNumeric(value: String): Pair<Int, String>? {
    val t = value.trim()
    // X/Y 通用（82/100、兴奋 6/10）：条按百分比，显示保留原分数。
    val slash = Regex("^(\\d{1,3})\\s*/\\s*(\\d{1,3})(.*)$", RegexOption.DOT_MATCHES_ALL).find(t)
    if (slash != null) {
        val n = slash.groupValues[1].toIntOrNull() ?: return null
        val total = slash.groupValues[2].toIntOrNull() ?: return null
        if (total <= 0) return null
        val percent = (n * 100 / total).coerceIn(0, 100)
        val note = slash.groupValues[3].trim()
        val display = if (total == 100) note else "$n/$total" + if (note.isBlank()) "" else " $note"
        return percent to display
    }
    val plain = Regex("^(\\d{1,3})(\\s*[(（].*)?$", RegexOption.DOT_MATCHES_ALL).find(t)
    if (plain != null) {
        val n = plain.groupValues[1].toIntOrNull() ?: return null
        if (n in 0..100) return n to plain.groupValues[2].trim()
    }
    return null
}

/** 导入确认页预览（0.1.0）：后端只解析不落库。 */
data class ImportPreview(
    val name: String,
    val summary: String,
    val descriptionLen: Int,
    val hasOpening: Boolean,
    val openingPreview: String,
    val alternateGreetings: Int,
    val worldEntries: Int,
    val worldDaily: Int,
    val worldTheater: Int,
    val regexRules: Int,
    val statusFields: List<String>,
    val statusSource: String = "",
    val statusNote: String = "",
    val systemPrompt: String,
    val systemPromptWarnings: List<String>,
    val postHistory: String,
    val postHistoryWarnings: List<String>,
    /** 没装剧场级插件时剧场级内容只提示、不展开、不可勾选。 */
    val theaterLevelInstalled: Boolean = false,
    val hasTheaterLevelContent: Boolean = false,
    /** 整卡判定依据处数（标注诚实批）。 */
    val theaterLevelEvidence: Int = 0,
    /** 卡里判出的性别（0.1.18）：女/男/其他，判不出为 ""，导入前须确认。 */
    val gender: String = "",
    /** 记性性格档位：卡里没写为均衡默认，预览明示。 */
    val memoryTier: String = "balanced",
)

fun parseImportPreview(o: JSONObject): ImportPreview {
    fun strList(key: String): List<String> {
        val arr = o.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).trim().takeIf { it.isNotBlank() }
        }
    }
    val levels = o.optJSONObject("world_entry_levels")
    return ImportPreview(
        name = o.optSafeText("name").trim(),
        summary = o.optSafeText("summary").trim(),
        descriptionLen = o.optInt("description_len").coerceAtLeast(0),
        hasOpening = o.optFlexibleBoolean("has_opening", false),
        openingPreview = o.optSafeText("opening_preview").trim(),
        alternateGreetings = o.optInt("alternate_greetings").coerceAtLeast(0),
        worldEntries = o.optInt("world_entries").coerceAtLeast(0),
        worldDaily = levels?.optInt("L0") ?: 0,
        worldTheater = (levels?.optInt("L1") ?: 0) + (levels?.optInt("L2") ?: 0),
        regexRules = o.optInt("regex_rules").coerceAtLeast(0),
        statusFields = strList("status_fields"),
        statusSource = o.optSafeText("status_source").trim(),
        statusNote = o.optSafeText("status_note").trim(),
        systemPrompt = o.optSafeText("system_prompt"),
        systemPromptWarnings = strList("system_prompt_warnings"),
        postHistory = o.optSafeText("post_history_instructions"),
        postHistoryWarnings = strList("post_history_warnings"),
        theaterLevelInstalled = o.optFlexibleBoolean("theater_level_installed", false),
        hasTheaterLevelContent = o.optFlexibleBoolean("has_theater_level_content", false),
        theaterLevelEvidence = o.optInt("theater_level_evidence").coerceAtLeast(0),
        gender = normalizeGender(o.optSafeText("gender")),
        memoryTier = parseMemoryTier(o),
    )
}

/**
 * 自定义状态字段：用户在手账里给角色定的固定状态（如心情、地点），
 * 导入卡和自己捏的角色都能用。level 为 L0/L1/L2 分寸。
 * 接口：GET/POST /characters/:id/status-fields，PUT/DELETE /status-fields/:id。
 */
data class CustomStatusField(
    val id: Long,
    val characterId: Long,
    val label: String,
    val value: String,
    val enabled: Boolean,
    val level: String,
)

data class ChatMessage(
    val id: Long,
    val kind: String,
    val role: String,
    val content: String,
    val level: String,
    val createdAt: String,
    val msgType: String = "chat",
    val status: List<StatusField> = emptyList(),
    // 0.0.20 引用回复：被引用原文与角色（assistant/user），无引用为空。
    val quoteContent: String = "",
    val quoteRole: String = "",
)

data class AppSettings(
    val baseUrl: String,
    val apiKeyMasked: String,
    val apiKeySet: Boolean,
    val model: String,
    val theaterLevelGlobal: Boolean,
    val promptPack: String,
    /** 是否已装含剧场级内容的插件；入口常驻，此标记只决定插件词包编辑框是否显示。 */
    val theaterLevelInstalled: Boolean = false,
    /** 自写指令词包：默认空、无预置，与插件包词包共存。 */
    val customPromptPack: String = "",
    val userName: String = "",
    val userCity: String = "",
    /** 主身份（0.1.18）：性别女/男/其他/""=不填，代词与一句话设定。 */
    val userGender: String = "",
    val userPronoun: String = "",
    val userIntro: String = "",
    val weatherStatus: List<WeatherStatus> = emptyList(),
    /** 剧场选项开关：默认开，关掉后演出页不显示选项。 */
    val theaterChoicesEnabled: Boolean = true,
    /** 流式输出开关（0.1.12）：默认开，关掉回退整段。 */
    val streamingEnabled: Boolean = true,
    /** 天气感知开关（0.1.14）：默认开。 */
    val weatherEnabled: Boolean = true,
    /** 安静时段（0.1.14）：默认关，23:00–08:00。0.1.18 起可自选时分；
     *  分钟字段后端未回时为 null，界面用本机保存的分钟保底显示。 */
    val quietHoursEnabled: Boolean = false,
    val quietHoursStart: Int = 23,
    val quietHoursEnd: Int = 8,
    val quietHoursStartMinute: Int? = null,
    val quietHoursEndMinute: Int? = null,
    /** TTS（0.4.0）：服务商 volcano/fish/minimax/openai，频率 text/occasional/many。 */
    val ttsProvider: String = "volcano",
    val ttsBaseUrl: String = "",
    val ttsAppId: String = "",
    val ttsModel: String = "",
    val ttsVoice: String = "",
    val ttsFrequency: String = "occasional",
    val ttsApiKeyMasked: String = "",
    val ttsApiKeySet: Boolean = false,
)

/** 最近一次天气查询结果（0.1.1 设置页可验证）。 */
data class WeatherStatus(
    val city: String,
    val ok: Boolean,
    val text: String,
    val error: String,
    val at: String,
    /** 天气来源（0.4.1）：open-meteo 主源 / met-norway 备源，设置页标注。 */
    val source: String = "",
)

fun parseWeatherStatus(o: JSONObject): List<WeatherStatus> {
    val arr = o.optJSONArray("weather_status") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val w = arr.optJSONObject(i) ?: return@mapNotNull null
        val city = w.optSafeText("city").trim()
        if (city.isBlank()) null else WeatherStatus(
            city = city,
            ok = w.optFlexibleBoolean("ok", false),
            text = w.optSafeText("text").trim(),
            error = w.optSafeText("error").trim(),
            at = w.optSafeText("at").trim(),
            source = w.optSafeText("source").trim(),
        )
    }
}

/** 默认模型：新建配置的预填与占位都用它。以前填的已停用模型由后端自动切换过来。 */
const val DEFAULT_MODEL_NAME = "deepseek-flash"

/** 默认接口地址：新建配置预填，用别家接口改掉即可。 */
const val DEFAULT_BASE_URL = "https://api.deepseek.com/v1"

/** 推荐路线服务商（0.2.2）：引导第二步只给这一条，地址/模型自动填、深度思考默认关。 */
const val RECOMMENDED_PROVIDER_NAME = "DeepSeek"

/**
 * 一套模型配置：名称 + OpenAI 兼容接口地址 + 模型名 + 密钥。
 * 密钥永远只拿到掩码（apiKeyMasked）和是否已填（apiKeySet），明文不进前端。
 * isPrimary 是日常主用，isFallback 是主用连不上时自动切换的备用。
 * 接口：GET/POST /model-profiles，PUT/DELETE /model-profiles/:id，
 * POST /model-profiles/:id/test，GET /model-profiles/:id/models。
 * 写入时 api_key 可选：编辑留空表示不改已保存的密钥。
 */
data class ModelProfile(
    val id: Long,
    val name: String,
    val baseUrl: String,
    val model: String,
    val apiKeyMasked: String,
    val apiKeySet: Boolean,
    val isPrimary: Boolean,
    val isFallback: Boolean,
    val isBackground: Boolean = false,
    val thinkingMode: String = "off",
    /** 回复温度（0.1.14）：null=不发送、用服务商默认。 */
    val temperature: Double? = null,
)

/** 测试连接结果，message 已经是可直接显示的中文。 */
data class ModelTestResult(
    val ok: Boolean,
    val message: String,
)

data class CharacterPrefs(
    val characterId: Long,
    val theaterLevelEnabled: Boolean,
    val proactiveFreq: String,
    /** 单角色开启剧场级时后端自动打开总开关，这里带回最新总开关状态（可能缺省）。 */
    val theaterLevelGlobal: Boolean? = null,
    /** 剧场级内容是否对该角色可用；不可用时手账不显示剧场级开关。 */
    val theaterLevelAvailable: Boolean = false,
    val lastProactiveAt: String = "",
)

/** 酒馆正则规则，仅剧场生效。placement 后端可能是数字或字符串，统一存文本。 */
data class RegexRule(
    val id: Long,
    val characterId: Long,
    val name: String,
    val findRegex: String,
    val replaceString: String,
    val placement: String,
    val enabled: Boolean,
    val level: String,
)

/** 角色日记。 */
data class DiaryItem(
    val id: Long,
    val content: String,
    val level: String,
    val createdAt: String,
)

/** 主动消息结果：sent 时 message 是已落库的那条消息。 */
data class ProactiveResult(
    val sent: Boolean,
    val message: ChatMessage?,
    val reason: String,
    val nextAt: String,
)

/** 写日记结果：created=false 表示今天已经写过了，diary 是已有那篇。 */
data class DiaryGenerateResult(
    val diary: DiaryItem?,
    val created: Boolean,
)

data class WorldEntry(
    val id: Long,
    val characterId: Long,
    val keywords: String,
    val content: String,
    val level: String,
    val enabled: Boolean,
    val secondaryKeywords: String = "",
    val isConstant: Boolean = false,
    val probability: Double = 100.0,
    val depth: Int = 4,
)

data class MemoryItem(
    val id: Long,
    val content: String,
    val level: String,
    val group: String,
    val groupLabel: String,
    val lastTouched: String,
    val importance: Float = 0.5f,
)

/**
 * 记忆四层：快忘（刚发生、还没定下来）/ 长期（重要的，记得牢）/
 * 淡忘（正在变淡）/ 归档（已淡出日常，但还留着）。
 * strong/forgotten 是旧三层叫法的兼容别名。
 */
data class MemoryGroups(
    val quick: List<MemoryItem> = emptyList(),
    val longTerm: List<MemoryItem> = emptyList(),
    val fading: List<MemoryItem> = emptyList(),
    val archived: List<MemoryItem> = emptyList(),
) {
    val strong: List<MemoryItem> get() = longTerm
    val forgotten: List<MemoryItem> get() = archived
    val isEmpty: Boolean
        get() = quick.isEmpty() && longTerm.isEmpty() &&
            fading.isEmpty() && archived.isEmpty()
}

/** 小剧场预设场景。locked 时 lockReason 说明为什么还不能演。 */
data class TheaterScene(
    val id: String,
    val title: String,
    val subtitle: String,
    val level: String,
    val locked: Boolean,
    val lockReason: String,
    /** 导入卡开场白场景：选场景页置顶突出，预设场景折叠次要。 */
    val isCardOpening: Boolean = false,
    /** 0.0.18 解锁门槛与类别：preset 原有预设 / date 约会 / unlocked 新场景。 */
    val minStage: Int = 0,
    val category: String = "preset",
    /** 来源：preset 预设 / user 自建 / plugin 插件 / card 卡片开场。 */
    val source: String = "preset",
    /** 场景设定（编辑场景时回填）。 */
    val prompt: String = "",
    /** 连载（0.1.9）：章节序，0 = 普通场景不参与顺序解锁。 */
    val chapter: Int = 0,
    val goal: String = "",
    val completed: Boolean = false,
    /** 场景图附件（插件 zip 包）：插件 id + 包内路径。 */
    val pluginId: String = "",
    val imagePath: String = "",
)

/** 连载已完成章节（选场景页进度区）。 */
data class SerialCompletedChapter(
    val chapter: Int,
    val title: String,
    val keyChoice: String,
    val ending: String,
)

/** 一个连载插件的进度：已完成章节、收集到的选择旗标与结局。 */
data class SerialProgress(
    val pluginId: String,
    val pluginName: String,
    val completed: List<SerialCompletedChapter> = emptyList(),
    val flagLabels: List<String> = emptyList(),
    val endings: List<String> = emptyList(),
)

/** 本场景结算（0.1.9）：完成、关键选择、下一个场景解锁或结局。 */
data class TheaterSettlement(
    val chapter: Int,
    val title: String,
    val keyChoice: String,
    val flagLabels: List<String> = emptyList(),
    val ending: String = "",
    val nextSceneId: String = "",
    val nextTitle: String = "",
    /** 结算落库失败（0.1.17）：非空时下一章没解锁，提示重试，不假宣称。 */
    val failedMessage: String = "",
)

fun parseSerialProgress(o: JSONObject): List<SerialProgress> {
    val arr = o.optJSONArray("serial_progress") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val g = arr.optJSONObject(i) ?: return@mapNotNull null
        val completedArr = g.optJSONArray("completed")
        val completed = if (completedArr == null) emptyList() else
            (0 until completedArr.length()).mapNotNull { j ->
                val e = completedArr.optJSONObject(j) ?: return@mapNotNull null
                SerialCompletedChapter(
                    chapter = e.optInt("chapter", 0).coerceAtLeast(0),
                    title = e.optSafeText("title").trim(),
                    keyChoice = e.optSafeText("key_choice").trim(),
                    ending = e.optSafeText("ending").trim(),
                )
            }
        val flagsArr = g.optJSONArray("flags")
        val flagLabels = if (flagsArr == null) emptyList() else
            (0 until flagsArr.length()).mapNotNull { j ->
                flagsArr.optJSONObject(j)?.optSafeText("label")?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }
        val endingsArr = g.optJSONArray("endings")
        val endings = if (endingsArr == null) emptyList() else
            (0 until endingsArr.length()).mapNotNull { j ->
                endingsArr.optString(j).trim().takeIf { it.isNotEmpty() }
            }
        SerialProgress(
            pluginId = g.optSafeText("plugin_id").trim(),
            pluginName = g.optSafeText("plugin_name").trim(),
            completed = completed,
            flagLabels = flagLabels,
            endings = endings,
        )
    }.filter { it.completed.isNotEmpty() }
}

fun parseTheaterSettlement(o: JSONObject): TheaterSettlement? {
    val st = o.optJSONObject("settlement") ?: return null
    if (st.optFlexibleBoolean("settlement_failed", false)) {
        return TheaterSettlement(
            chapter = st.optInt("chapter", 0).coerceAtLeast(0),
            title = st.optSafeText("title").trim(),
            keyChoice = "",
            failedMessage = st.optSafeText("message").trim()
                .ifBlank { "结算没保存上，下一章还没有解锁。请再发一句，或稍后重试。" },
        )
    }
    if (!st.optFlexibleBoolean("completed", false)) return null
    val flagsArr = st.optJSONArray("flags")
    return TheaterSettlement(
        chapter = st.optInt("chapter", 0).coerceAtLeast(0),
        title = st.optSafeText("title").trim(),
        keyChoice = st.optSafeText("key_choice").trim(),
        flagLabels = if (flagsArr == null) emptyList() else
            (0 until flagsArr.length()).mapNotNull { j ->
                flagsArr.optString(j).trim().takeIf { it.isNotEmpty() }
            },
        ending = st.optSafeText("ending").trim(),
        nextSceneId = st.optSafeText("next_scene_id").trim(),
        nextTitle = st.optSafeText("next_title").trim(),
    )
}

data class TheaterPersona(
    val id: Long, val name: String, val description: String = "",
    val boundCharacterId: Long = 0, val boundCharacterName: String = "",
    /** 每身份性别/代词（0.1.18）：gender 女/男/其他/""=不填；description 是一句话设定。 */
    val gender: String = "",
    val pronoun: String = "",
)

/** 身份对象容错解析（列表与选场景共用）：旧后端缺 gender/pronoun 时为空。 */
fun parseTheaterPersona(o: JSONObject): TheaterPersona = TheaterPersona(
    id = o.optLong("id"),
    name = o.optSafeText("name"),
    description = o.optSafeText("description"),
    boundCharacterId = o.optLong("bound_character_id"),
    boundCharacterName = o.optSafeText("bound_character_name"),
    gender = normalizeGender(o.optSafeText("gender")),
    pronoun = o.optSafeText("pronoun").trim(),
)
data class TheaterGreeting(val index: Int, val preview: String, val locked: Boolean = false)

/** 解析选场景开场预览（B批）：locked 时 preview 后端已遮蔽，前端再兜底一层。 */
fun parseTheaterGreeting(o: JSONObject, fallbackIndex: Int): TheaterGreeting =
    TheaterGreeting(
        index = o.optInt("index", fallbackIndex),
        preview = o.optSafeText("preview"),
        locked = o.optFlexibleBoolean("locked", false),
    )

const val LOCKED_GREETING_PREVIEW = "含剧场级内容"

/** 选场景预览大卡文案：跟随所选开场；锁定开场只显示遮蔽文案，不露原文。 */
fun greetingPreviewText(
    greetings: List<TheaterGreeting>,
    greetingIndex: Int,
    fallback: String,
): String {
    val selected = greetings.firstOrNull { it.index == greetingIndex } ?: return fallback
    if (selected.locked) return LOCKED_GREETING_PREVIEW
    return selected.preview.ifBlank { fallback }
}

/** 正则导入成功提示（B批）：unsupported 为语法不支持（如环视）条数，明示不静默。 */
fun regexImportMessage(imported: Int, skipped: Int, unsupported: Int): String {
    val sb = StringBuilder("导入了 $imported 条规则")
    if (skipped > 0) sb.append("，跳过 $skipped 条（重复或读不懂的）")
    if (unsupported > 0) {
        sb.append("，其中 $unsupported 条语法不支持（如环视），已保存但不会生效")
    }
    sb.append("。")
    return sb.toString()
}

/**
 * 星号标记兜底剥离（B批，与后端剥离双保险）：成对 **…** / *…* 去标记留文字。
 * 不误伤：乘法（3*4、3 * 5）、落单星号、跨行、标记内首尾空格的都不动。
 */
fun stripAsteriskMarkers(text: String): String {
    if (!text.contains('*')) return text
    val out = StringBuilder()
    var i = 0
    while (i < text.length) {
        if (text[i] == '*') {
            val double = i + 1 < text.length && text[i + 1] == '*'
            val markerLen = if (double) 2 else 1
            val close = if (double) text.indexOf("**", i + 2) else text.indexOf('*', i + 1)
            if (close > i + markerLen) {
                val inner = text.substring(i + markerLen, close)
                val prevOk = i == 0 || !text[i - 1].isDigit()
                val nextIdx = close + markerLen
                val nextOk = nextIdx >= text.length || !text[nextIdx].isDigit()
                if (prevOk && nextOk && inner.isNotBlank() &&
                    !inner.contains('\n') && inner.first() != ' ' && inner.last() != ' '
                ) {
                    out.append(inner)
                    i = close + markerLen
                    continue
                }
            }
        }
        out.append(text[i]); i++
    }
    return out.toString()
}
data class TheaterActiveSession(
    val sessionId: Long, val title: String, val level: String, val personaName: String = "",
)
data class TheaterResumeLine(val id: Long, val role: String, val content: String)

/** 场景单 + 已删预设场景数量 + 身份/多开场/续演（0.0.23）。 */
data class TheaterSceneList(
    val scenes: List<TheaterScene>,
    val hiddenPresetCount: Int = 0,
    val personas: List<TheaterPersona> = emptyList(),
    val greetings: List<TheaterGreeting> = emptyList(),
    val activeSession: TheaterActiveSession? = null,
    /** 剧场级内容是否对该角色可用；不可用时自定义场景不给「只在剧场」选项。 */
    val theaterLevelAvailable: Boolean = false,
    /** 全局选项开关（演出页本场临时开关以此为初值）。 */
    val choicesEnabled: Boolean = true,
    val serialProgress: List<SerialProgress> = emptyList(),
)

/** 开演结果：opening 是第一段演出文本，choices 是给用户的台词/动作选项。 */
data class TheaterStart(
    val sessionId: Long,
    val title: String,
    val level: String,
    val opening: String,
    val choices: List<String>,
    val status: List<StatusField> = emptyList(),
    val personaName: String = "",
    val lines: List<TheaterResumeLine> = emptyList(),
    val choicesEnabled: Boolean = true,
    val chapter: Int = 0,
    val pluginId: String = "",
    val imagePath: String = "",
)

/** 演出中一轮回复。 */
data class TheaterReply(
    val reply: String,
    val choices: List<String>,
    val status: List<StatusField> = emptyList(),
    val settlement: TheaterSettlement? = null,
    val streamTruncated: Boolean = false,
)

val RELATIONSHIPS = listOf("陌生人", "朋友", "暧昧", "恋人", "伴侣", "家人")

/** 主动频率：后端存字符串，前端给人话。 */
val PROACTIVE_OPTIONS = listOf(
    "off" to "不要主动找我",
    "rare" to "偶尔想起我",
    "normal" to "像日常一样",
    "often" to "经常找我",
)

fun proactiveLabel(value: String): String =
    PROACTIVE_OPTIONS.firstOrNull { it.first == value }?.second ?: "像日常一样"

fun levelLabel(level: String): String = when (level) {
    "L1" -> "暧昧"
    "L2" -> "只在剧场"
    else -> "日常"
}

/** 分寸归一化：只认 L0/L1/L2，大小写和杂值都安全落回 L0。 */
fun normalizeLevel(level: String?): String = when (level?.trim()?.uppercase()) {
    "L1" -> "L1"
    "L2" -> "L2"
    else -> "L0"
}

/**
 * 简介展示兜底：跳过【外貌】【性格】等分段标题，只取第一句真正介绍她的话。
 * 后端若已给干净简介则原样保留；简介只剩标题时，再从长设定里找第一句。
 */
fun cleanCharacterSummary(summary: String, description: String = ""): String =
    // 简介清洗绝不能抛错拖死角色列表（0.0.12 正则在安卓 ICU 引擎抛错，
    // 全部角色解析失败消失）。任何异常都落回原文截断。
    runCatching { cleanCharacterSummaryInner(summary, description) }
        .getOrElse { summary.trim().take(80) }

private fun cleanCharacterSummaryInner(summary: String, description: String = ""): String {
    fun firstMeaningful(raw: String): String {
        val withoutMacros = raw.replace(Regex("\\{\\{[^}]*\\}\\}"), "")
        // 【外貌】/[性格] 这类标题单独成段，换成换行后逐行跳过。
        val withoutBracketHeadings = withoutMacros
            .replace(Regex("【[^】\\n]{1,16}】"), "\n")
            .replace(Regex("\\[[^\\]\\n]{1,16}]"), "\n")
        val headingLabels = listOf(
            "外貌", "长相", "性格", "背景", "设定", "简介", "介绍", "身份",
            "经历", "喜好", "习惯", "小习惯", "关系", "场景", "人物",
            "角色", "基本信息", "个人资料", "外形", "气质", "说话方式",
        )
        for (line in withoutBracketHeadings.lineSequence()) {
            var text = line.trim()
                .trimStart('#', '*', '-', '•', ' ', '\t')
                .trim()
            if (text.isBlank()) continue
            // 「外貌：长发……」只去掉标题，保留后面的正文。
            for (label in headingLabels) {
                if (text == label) {
                    text = ""
                    break
                }
                if (text.startsWith("$label：") || text.startsWith("$label:")) {
                    text = text.drop(label.length + 1).trim()
                    break
                }
            }
            text = text.trim().trimStart('：', ':', '，', ',', '、', '。', ' ')
            if (text.length < 2) continue
            if (text in headingLabels) continue
            val sentenceEnd = text.indexOfFirst { it in "。！？!?" }
            val sentence = if (sentenceEnd >= 0) {
                text.substring(0, sentenceEnd + 1)
            } else {
                text
            }
            return sentence.trim().take(80)
        }
        return ""
    }
    return firstMeaningful(summary).ifBlank { firstMeaningful(description) }
}

/** 三维文案（亲近 / 信任 / 主动），已按当前关系对齐。 */
data class GrowthTexts(
    val closeness: String,
    val trust: String,
    val initiative: String,
)

private val CLOSENESS_TEXTS = listOf("还不熟", "慢慢熟起来", "挺亲近的", "很亲近", "亲密无间")
private val TRUST_TEXTS = listOf("还有防备", "愿意聊聊日常", "愿意说心里话", "很信任你", "无话不谈")
private val INITIATIVE_TEXTS = listOf("很少主动", "偶尔主动找你", "常主动找你", "总想找你说话")

private fun growthRank(text: String, scale: List<String>): Int =
    scale.indexOfFirst { text.contains(it) }

/**
 * 三维文案对齐关系：关系已是恋人/伴侣/家人等时，不再显示「还不熟」这类
 * 与关系打架的话；后端给的更高程度原样保留，未知新文案也不乱改。
 */
fun alignedGrowthTexts(
    relationship: String,
    closeness: String,
    trust: String,
    initiative: String,
): GrowthTexts {
    val rel = relationship.trim()
    // 三个下限依次是亲近、信任、主动在该关系下至少应有的程度。
    val floors = when {
        rel.contains("伴侣") || rel.contains("夫妻") || rel.contains("妻子") ||
            rel.contains("丈夫") || rel.contains("老婆") || rel.contains("老公") ->
            Triple(4, 3, 2)
        rel.contains("恋人") || rel.contains("情侣") || rel.contains("男朋友") ||
            rel.contains("女朋友") || rel.contains("对象") ->
            Triple(3, 2, 2)
        rel.contains("家人") || rel.contains("亲人") || rel.contains("姐妹") ||
            rel.contains("兄弟") || rel.contains("母女") || rel.contains("父女") ->
            Triple(3, 3, 1)
        rel.contains("青梅竹马") || rel.contains("发小") -> Triple(3, 3, 2)
        rel.contains("暧昧") -> Triple(2, 1, 1)
        rel.contains("炮友") -> Triple(2, 1, 2)
        rel.contains("师徒") || rel.contains("师生") -> Triple(1, 2, 1)
        rel.contains("朋友") || rel.contains("好友") || rel.contains("闺蜜") ->
            Triple(1, 1, 1)
        else -> Triple(0, 0, 0)
    }
    fun aligned(text: String, scale: List<String>, floor: Int): String {
        val clean = text.trim()
        if (clean.isBlank()) return scale[floor.coerceIn(scale.indices)]
        val rank = growthRank(clean, scale)
        // 后端新文案认不出等级时保留原文；认得出但低于关系下限才抬到下限。
        return if (rank in 0 until floor) scale[floor] else clean
    }
    return GrowthTexts(
        closeness = aligned(closeness, CLOSENESS_TEXTS, floors.first),
        trust = aligned(trust, TRUST_TEXTS, floors.second),
        initiative = aligned(initiative, INITIATIVE_TEXTS, floors.third),
    )
}

/** 列表/聊天顶部的状态行同样对齐关系，避免「恋人 · 还不熟」。 */
fun alignedStatusLine(relationship: String, statusLine: String, summary: String): String {
    val clean = statusLine.trim()
    if (clean.isBlank()) return summary
    val rank = growthRank(clean, CLOSENESS_TEXTS)
    if (rank < 0) return clean
    val aligned = alignedGrowthTexts(relationship, CLOSENESS_TEXTS[rank], "", "").closeness
    return clean.replace(CLOSENESS_TEXTS[rank], aligned)
}

/**
 * 异常提示统一中文：英文技术报错（协程离开组合、文件选择器、JSON 等）
 * 一律翻成人话或落回 fallback，绝不把英文原文甩到界面上。
 * 后端已给的中文原样保留。
 */
fun chineseErrorText(raw: String?, fallback: String): String {
    val message = raw?.trim().orEmpty()
    if (message.isBlank()) return fallback
    val lower = message.lowercase()
    val technical = when {
        "coroutine" in lower || "composition" in lower ||
            "job was cancelled" in lower || "job was canceled" in lower ||
            "cancellationexception" in lower || "cancelled" in lower ||
            "canceled" in lower ->
            "页面刚切换，刚才的操作没完成。再试一次。"
        "requestcode" in lower || "lower 16 bits" in lower ||
            "activitynotfound" in lower || "no activity found" in lower ->
            "打不开文件选择窗口，请再试一次。"
        "permission" in lower || "securityexception" in lower ->
            "没有权限完成这一步，检查一下后再试。"
        "timeout" in lower || "timed out" in lower ->
            "等太久了，没回上。再试一次。"
        "unable to resolve host" in lower || "network" in lower ||
            "connect" in lower || "unreachable" in lower ->
            "连不上，请检查网络后再试。"
        "json" in lower && ("exception" in lower || "error" in lower ||
            "expected" in lower || "unterminated" in lower) ->
            "这个文件读不出来，请确认选对了文件。"
        "file not found" in lower || "no such file" in lower ->
            "找不到这个文件，可能已被移动或删除。请重新选一个。"
        else -> null
    }
    if (technical != null) return technical
    if (message.any { it in '\u4e00'..'\u9fff' }) {
        // 中文提示后面若挂着英文技术细节括号，剥掉再显示。
        return message.replace(Regex("\\s*\\([^)]*[A-Za-z]{4,}[^)]*\\)\\s*$"), "")
            .trim()
            .ifBlank { fallback }
    }
    return fallback
}

/**
 * 容错读文本字段：字符串原样，数字/布尔转文本，
 * 对象/数组/null/缺失一律空串——预览和列表渲染绝不因字段形状怪而崩。
 */
fun JSONObject.optSafeText(key: String): String = when (val v = opt(key)) {
    is String -> v
    is Number, is Boolean -> v.toString()
    else -> ""
}

/** 容错读布尔：兼容 true/false、1/0、"true"/"false"。 */
fun JSONObject.optFlexibleBoolean(key: String, fallback: Boolean): Boolean =
    when (val v = opt(key)) {
        is Boolean -> v
        is Number -> v.toInt() != 0
        is String -> when (v.trim().lowercase()) {
            "true", "1", "yes" -> true
            "false", "0", "no" -> false
            else -> fallback
        }
        else -> fallback
    }

private fun JSONObject.optAge(): Int? =
    if (isNull("age")) null else optInt("age").takeIf { has("age") }

fun parseCharacterItem(o: JSONObject): CharacterItem {
    // 逐字段容错、绝不抛错：一位角色字段形状再怪也只降级显示，
    // 绝不整表消失（0.0.12-0.0.15 全表解析失败教训）。
    val relationship = o.optSafeText("relationship").ifBlank { "陌生人" }
    val summary = cleanCharacterSummary(o.optSafeText("summary"))
    return CharacterItem(
        id = o.optLong("id"),
        name = o.optSafeText("name").ifBlank { "未命名角色" },
        age = runCatching { o.optAge() }.getOrNull(),
        summary = summary,
        avatarPath = o.optSafeText("avatar_path"),
        relationship = relationship,
        addressTerm = o.optSafeText("address_term").ifBlank { "你" },
        statusLine = runCatching {
            alignedStatusLine(relationship, o.optSafeText("status_line"), summary)
        }.getOrElse { summary },
        routineStatus = o.optSafeText("routine_status").trim(),
        daysTogether = if (o.isNull("days_together")) null
            else o.optInt("days_together").takeIf { it > 0 },
        stage = o.optInt("stage").coerceIn(0, 4),
        stageName = o.optSafeText("stage_name").trim(),
        stageUnlockText = o.optSafeText("stage_unlock_text").trim(),
        stageNextHint = o.optSafeText("stage_next_hint").trim(),
        lastMessage = o.optSafeText("last_message").trim(),
        lastMessageAt = o.optSafeText("last_message_at").trim(),
        lastMessageRole = o.optSafeText("last_message_role").trim(),
        unreadCount = o.optInt("unread_count").coerceAtLeast(0),
        diarySnippet = o.optSafeText("diary_snippet").trim(),
        journalUpdate = o.optSafeText("journal_update").trim(),
        gender = normalizeGender(o.optSafeText("gender")),
        nextAnniversary = o.optSafeText("next_anniversary").trim(),
        mode = parseCharacterMode(o),
        memoryTier = parseMemoryTier(o),
        voiceId = o.optSafeText("voice_id").trim(),
    )
}

fun parseCharacterDetail(o: JSONObject): CharacterDetail {
    val relationship = o.optString("relationship", "陌生人")
    val description = o.optString("description")
    val summary = cleanCharacterSummary(o.optString("summary"), description)
    val growth = alignedGrowthTexts(
        relationship,
        o.optString("closeness_text"),
        o.optString("trust_text"),
        o.optString("initiative_text"),
    )
    return CharacterDetail(
        id = o.optLong("id"),
        name = o.optString("name"),
        age = o.optAge(),
        summary = summary,
        description = description,
        avatarPath = o.optString("avatar_path"),
        relationship = relationship,
        source = o.optString("source"),
        addressTerm = o.optString("address_term", "你"),
        statusLine = alignedStatusLine(relationship, o.optString("status_line"), summary),
        closenessText = growth.closeness,
        trustText = growth.trust,
        initiativeText = growth.initiative,
        closeness = o.optDouble("closeness", 0.0).toFloat().coerceIn(0f, 1f),
        trust = o.optDouble("trust", 0.0).toFloat().coerceIn(0f, 1f),
        initiative = o.optDouble("initiative", 0.0).toFloat().coerceIn(0f, 1f),
        createdAt = o.optString("created_at"),
        importedWorldEntries = if (o.has("imported_world_entries")) {
            o.optInt("imported_world_entries")
        } else null,
        routineStatus = o.optSafeText("routine_status").trim(),
        daysTogether = if (o.isNull("days_together")) null
            else o.optInt("days_together").takeIf { it > 0 },
        stage = o.optInt("stage").coerceIn(0, 4),
        stageName = o.optSafeText("stage_name").trim(),
        stageUnlockText = o.optSafeText("stage_unlock_text").trim(),
        stageNextHint = o.optSafeText("stage_next_hint").trim(),
        gender = normalizeGender(o.optSafeText("gender")),
        city = o.optSafeText("city").trim(),
        cardSystemPromptLen = o.optInt("card_system_prompt_len").coerceAtLeast(0),
        cardPostHistoryLen = o.optInt("card_post_history_len").coerceAtLeast(0),
        useCardSystemPrompt = o.optFlexibleBoolean("use_card_system_prompt", false),
        useCardPostHistory = o.optFlexibleBoolean("use_card_post_history", false),
        emotionText = o.optSafeText("emotion_text").trim(),
        emotionReason = o.optSafeText("emotion_reason").trim(),
        cardSystemPrompt = o.optSafeText("card_system_prompt"),
        cardPostHistory = o.optSafeText("card_post_history"),
        theaterPrompt = o.optSafeText("theater_prompt"),
        cardSystemPromptOriginal = o.optSafeText("card_system_prompt_original"),
        cardPostHistoryOriginal = o.optSafeText("card_post_history_original"),
        metDate = o.optSafeText("met_date").trim(),
        metDateSet = o.optFlexibleBoolean("met_date_set", false),
        // 0.1.4：旧后端缺字段时默认自动称呼、无备选开场，不抛错。
        addressTermManual = o.optFlexibleBoolean("address_term_manual", false),
        theaterOpening = o.optSafeText("theater_opening"),
        alternateGreetings = parseAlternateGreetings(o.optJSONArray("alternate_greetings")),
        addressTermsByStage = parseStageTerms(o.optJSONArray("address_terms_by_stage")),
        addressTermsAuto = parseStageTerms(o.optJSONArray("address_terms_auto"))
            .map { it.ifBlank { "你" } },
        mode = parseCharacterMode(o),
        modeSwitches = parseModeSwitches(o.opt("mode_switches"), parseCharacterMode(o)),
        memoryTier = parseMemoryTier(o),
        likes = o.optSafeText("likes").trim(),
        voiceId = o.optSafeText("voice_id").trim(),
    )
}

/**
 * 备选开场全文数组容错解析（0.1.4）：缺失/非数组返回空表；
 * 只收字符串（数字/布尔转文本），对象/数组/null/空白条目跳过，
 * 绝不因一条形状怪拖死整个详情解析。
 */
fun parseAlternateGreetings(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        when (val v = arr.opt(i)) {
            is String -> v.takeIf { it.isNotBlank() }
            is Number, is Boolean -> v.toString()
            else -> null
        }
    }
}

/** status 数组 [{label, value}]，缺失或形状不对都安全返回空。 */
fun parseStatus(arr: JSONArray?): List<StatusField> {
    if (arr == null) return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val label = o.optString("label").trim()
        val value = o.optString("value").trim()
        if (label.isBlank() && value.isBlank()) null else StatusField(label, value)
    }
}

/** 自定义状态字段对象 {id, character_id, label, value, enabled, level}，字段形状容错。 */
fun parseCustomStatusField(o: JSONObject): CustomStatusField = CustomStatusField(
    id = o.optLong("id"),
    characterId = o.optLong("character_id"),
    label = o.optSafeText("label").trim(),
    value = o.optSafeText("value").trim(),
    enabled = o.optFlexibleBoolean("enabled", true),
    level = normalizeLevel(o.optSafeText("level")),
)

/**
 * 自定义状态字段列表：契约是裸数组；也容忍 {fields|items|data:[...]} 包装，
 * 解析不出返回空列表，绝不抛异常把页面带崩。
 */
fun parseCustomStatusFields(text: String): List<CustomStatusField> {
    val trimmed = text.trim()
    val arr: JSONArray? = when {
        trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
        trimmed.startsWith("{") -> runCatching { JSONObject(trimmed) }.getOrNull()?.let { o ->
            o.optJSONArray("fields") ?: o.optJSONArray("items") ?: o.optJSONArray("data")
        }
        else -> null
    }
    if (arr == null) return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        arr.optJSONObject(i)?.let { parseCustomStatusField(it) }
    }
}

fun parseMessage(o: JSONObject): ChatMessage = ChatMessage(
    id = o.optLong("id"),
    kind = o.optString("kind", "daily"),
    role = o.optString("role"),
    content = o.optString("content"),
    level = o.optString("level", "L0"),
    createdAt = o.optString("created_at"),
    msgType = o.optString("msg_type", "chat"),
    status = parseStatus(o.optJSONArray("status")),
    quoteContent = o.optString("quote_content"),
    quoteRole = o.optString("quote_role"),
)

/** 聊天发送结果：回复 + 双方消息真实 id（长按菜单操作新消息要用）。 */
data class ChatSendResult(
    val reply: String,
    val userMessageId: Long = 0,
    val replyMessageId: Long = 0,
    /** 流式中途断流：已保留出到的部分，可重新生成。 */
    val streamTruncated: Boolean = false,
)

fun parseSettings(o: JSONObject): AppSettings = AppSettings(
    baseUrl = o.optString("base_url"),
    apiKeyMasked = o.optString("api_key"),
    apiKeySet = o.optBoolean("api_key_set"),
    model = o.optString("model"),
    theaterLevelGlobal = o.optBoolean("theater_level_global"),
    promptPack = o.optString("prompt_pack"),
    theaterLevelInstalled = o.optFlexibleBoolean("theater_level_installed", false),
    customPromptPack = o.optString("custom_prompt_pack"),
    userName = o.optString("user_name"),
    userCity = o.optString("user_city"),
    userGender = normalizeGender(o.optSafeText("user_gender")),
    userPronoun = o.optSafeText("user_pronoun").trim(),
    userIntro = o.optSafeText("user_intro").trim(),
    weatherStatus = parseWeatherStatus(o),
    theaterChoicesEnabled = o.optFlexibleBoolean("theater_choices_enabled", true),
    streamingEnabled = o.optFlexibleBoolean("streaming_enabled", true),
    weatherEnabled = o.optFlexibleBoolean("weather_enabled", true),
    quietHoursEnabled = o.optFlexibleBoolean("quiet_hours_enabled", false),
    quietHoursStart = o.optInt("quiet_hours_start", 23).coerceIn(0, 23),
    quietHoursEnd = o.optInt("quiet_hours_end", 8).coerceIn(0, 23),
    quietHoursStartMinute = if (o.has("quiet_hours_start_minute") &&
        !o.isNull("quiet_hours_start_minute")
    ) o.optInt("quiet_hours_start_minute", 0).coerceIn(0, 59) else null,
    quietHoursEndMinute = if (o.has("quiet_hours_end_minute") &&
        !o.isNull("quiet_hours_end_minute")
    ) o.optInt("quiet_hours_end_minute", 0).coerceIn(0, 59) else null,
    ttsProvider = normalizeTtsProvider(o.optSafeText("tts_provider")),
    ttsBaseUrl = o.optSafeText("tts_base_url").trim(),
    ttsAppId = o.optSafeText("tts_app_id").trim(),
    ttsModel = o.optSafeText("tts_model").trim(),
    ttsVoice = o.optSafeText("tts_voice").trim(),
    ttsFrequency = normalizeTtsFrequency(o.optSafeText("tts_frequency")),
    ttsApiKeyMasked = o.optSafeText("tts_api_key").trim(),
    ttsApiKeySet = o.optFlexibleBoolean("tts_api_key_set", false),
)

/** TTS 服务商归一：认不出的按推荐的火山豆包。 */
fun normalizeTtsProvider(raw: String): String = when (raw.trim().lowercase()) {
    "fish", "minimax", "openai" -> raw.trim().lowercase()
    else -> "volcano"
}

/** TTS 频率归一：只文字 / 偶尔语音（默认）/ 多语音。 */
fun normalizeTtsFrequency(raw: String): String = when (raw.trim().lowercase()) {
    "text", "many" -> raw.trim().lowercase()
    else -> "occasional"
}

/**
 * 是否自动给这条 TA 消息带语音（0.4.1 定版：只主动语音带播放，
 * 日常回复永不自动合成、也不显示播放按钮）。三档只管主动消息：
 * 只文字永不；偶尔语音约三分之一主动消息（按消息 id 确定性挑，
 * 同一条重查结果不变）；多语音每条主动消息都带。
 */
fun shouldAutoVoice(
    frequency: String,
    proactive: Boolean,
    messageId: Long = 0L,
): Boolean {
    if (!proactive) return false
    return when (normalizeTtsFrequency(frequency)) {
        "text" -> false
        "many" -> true
        else -> messageId > 0 && messageId % 3L == 0L
    }
}

/** 模型配置对象，字段形状容错；掩码也兼容旧字段名 api_key。 */
fun parseModelProfile(o: JSONObject): ModelProfile {
    val masked = o.optSafeText("api_key_masked").trim()
        .ifBlank { o.optSafeText("api_key").trim() }
    return ModelProfile(
        id = o.optLong("id"),
        name = o.optSafeText("name").trim(),
        baseUrl = o.optSafeText("base_url").trim(),
        model = o.optSafeText("model").trim(),
        apiKeyMasked = masked,
        apiKeySet = o.optFlexibleBoolean("api_key_set", masked.isNotBlank()),
        isPrimary = o.optFlexibleBoolean("is_primary", false),
        isFallback = o.optFlexibleBoolean("is_fallback", false),
        isBackground = o.optFlexibleBoolean("is_background", false),
        thinkingMode = o.optSafeText("thinking_mode").trim().ifBlank { "off" },
        temperature = if (o.isNull("temperature")) null
            else o.optDouble("temperature", Double.NaN).takeIf { it.isFinite() }
                ?.coerceIn(0.0, 2.0),
    )
}

/**
 * 模型配置列表：契约是裸数组；也容忍 {profiles|items|data:[...]} 包装，
 * 解析不出返回空列表，绝不抛异常把页面带崩。
 */
fun parseModelProfiles(text: String): List<ModelProfile> {
    val trimmed = text.trim()
    val arr: JSONArray? = when {
        trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
        trimmed.startsWith("{") -> runCatching { JSONObject(trimmed) }.getOrNull()?.let { o ->
            o.optJSONArray("profiles") ?: o.optJSONArray("items") ?: o.optJSONArray("data")
        }
        else -> null
    }
    if (arr == null) return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        arr.optJSONObject(i)?.let { parseModelProfile(it) }
    }
}

/**
 * 接口返回的可用模型名列表，兼容几种常见形状：
 * 裸数组 ["a","b"]、OpenAI 式 {data:[{id:"a"}]}、{models:[...]}，
 * 数组元素也可以是 {id|name|model:"..."} 对象。去空白、去重、保序。
 */
fun parseModelNames(text: String): List<String> {
    val trimmed = text.trim()
    val arr: JSONArray? = when {
        trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
        trimmed.startsWith("{") -> runCatching { JSONObject(trimmed) }.getOrNull()?.let { o ->
            o.optJSONArray("models") ?: o.optJSONArray("data") ?: o.optJSONArray("items")
        }
        else -> null
    }
    if (arr == null) return emptyList()
    val names = LinkedHashSet<String>()
    for (i in 0 until arr.length()) {
        val name = when (val v = arr.opt(i)) {
            is String -> v.trim()
            is JSONObject -> v.optSafeText("id").trim()
                .ifBlank { v.optSafeText("name").trim() }
                .ifBlank { v.optSafeText("model").trim() }
            else -> ""
        }
        if (name.isNotBlank()) names.add(name)
    }
    return names.toList()
}

private fun String.hasChinese(): Boolean = any { it in '\u4e00'..'\u9fff' }

/**
 * 把模型接口的失败翻成一句中文人话：后端已给中文就原样用；
 * 英文报错按常见原因（密钥、模型名、超时、限流、余额）归类，
 * 认不出的给可操作的兜底提示，绝不把英文原文甩给用户。
 */
fun modelErrorChinese(raw: String?, code: String? = null): String {
    val message = raw?.trim().orEmpty()
    if (message.hasChinese()) {
        // 旧后端中文里可能夹「（上游状态 401：…）」：人话保留，错误码与英文剥掉。
        return message
            .replace(Regex("""（上游状态[^）]*）"""), "")
            .replace(Regex("""\(上游状态[^)]*\)"""), "")
            .trim()
            .ifBlank { "没连上，检查密钥和网络后再试一次。" }
    }
    val haystack = "${code.orEmpty()} $message".lowercase()
    return when {
        // 余额优先：402、以及 429 夹 insufficient_quota 都是余额问题。
        "insufficient" in haystack || "quota" in haystack ||
            "balance" in haystack || "billing" in haystack ||
            "402" in haystack ->
            "余额不足。密钥本身没问题，是服务商账户里没钱了；充一点小额再回来试。"
        "coroutine" in haystack || "composition" in haystack ||
            "cancelled" in haystack || "canceled" in haystack ->
            "页面刚切换，刚才的操作没完成。再试一次。"
        "no_api_key" in haystack || "api key is missing" in haystack ||
            "missing api key" in haystack ->
            "还没填模型密钥，先填上再试。"
        "401" in haystack || "403" in haystack || "unauthorized" in haystack ||
            "invalid api key" in haystack || "authentication" in haystack ||
            "invalid_api_key" in haystack ->
            "密钥不对或没有权限，检查一下密钥再试。"
        "404" in haystack || "model not found" in haystack ||
            "no such model" in haystack || "model_not_found" in haystack ||
            "does not exist" in haystack ->
            "这个模型名在接口那边不存在，换个模型名或拉取列表点选。"
        "429" in haystack || "rate limit" in haystack || "rate_limit" in haystack ||
            "too many requests" in haystack ->
            "请求太频繁被接口限流了，等一会儿再试。"
        "timeout" in haystack || "timed out" in haystack ->
            "等太久了，接口没回上。再试一次。"
        "connect" in haystack || "network" in haystack || "dns" in haystack ||
            "unreachable" in haystack || "refused" in haystack ->
            "连不上这个接口，检查接口地址和网络后再试。"
        "500" in haystack || "502" in haystack || "503" in haystack ||
            "server error" in haystack || "overloaded" in haystack ->
            "接口那边暂时出问题了，稍后再试。"
        else -> "连不上这个模型，请检查接口地址、模型名和密钥后再试。"
    }
}

/**
 * 测连接失败 kind → 人话（0.2.2，与后端 model_test_failure_message 同口径）：
 * 密钥不对/接口连不上/余额不足/网络问题分开说，不报错误码。
 */
fun modelTestFailureHuman(kind: String): String? = when (kind) {
    "no_key" -> "还没填密钥。把申请到的密钥粘贴进来，再点测试连接。"
    "auth" -> "密钥不对。检查一下是不是粘贴完整、有没有多带空格，" +
        "或者到服务商那边重新复制一把再试。"
    "balance" -> "余额不足。密钥本身没问题，是服务商账户里没钱了；" +
        "充一点小额（比如先充 10 元）再回来测。"
    "unreachable" -> "接口连不上。接口地址可能填错了，检查一下地址；" +
        "用推荐路线的话地址是自动填的，一般不用改。"
    "network" -> "网络没通。检查手机网络（Wi-Fi 或流量）后，再点一次测试连接。"
    "model_not_found" -> "接口通了，但这个模型名在服务商那边不存在。" +
        "检查模型名，或换回推荐路线自动填的模型。"
    "bad_request" -> "服务商拒绝了这次测试，多半是模型名不对。" +
        "检查模型名再试，或换回推荐路线。"
    "rate_limited" -> "请求太频繁，被服务商暂时限流了。等一会儿再点测试连接。"
    "service_error" -> "服务商那边暂时出问题了，不是你的设置问题。稍后再试。"
    "unknown" -> "没连上。检查密钥和网络后再试一次；还不行就先跳过，用到时再补。"
    else -> null
}

/**
 * 测试连接结果解析：兼容 {ok|success, kind, message|detail|error, code,
 * latency_ms|elapsed_ms, model} 等形状，空体 200 视为连接正常。
 * 返回的 message 一律中文人话、不带错误码，可直接显示。
 */
fun parseModelTestResult(text: String): ModelTestResult {
    val trimmed = text.trim()
    if (trimmed.isBlank()) return ModelTestResult(true, "连接正常，可以正常使用。")
    val o = runCatching { JSONObject(trimmed) }.getOrNull()
        ?: return ModelTestResult(true, "连接正常，可以正常使用。")
    val errorObj = o.optJSONObject("error")
    val rawMessage = o.optSafeText("message").trim()
        .ifBlank { o.optSafeText("detail").trim() }
        .ifBlank { o.optSafeText("error").trim() }
        .ifBlank { errorObj?.optSafeText("message")?.trim().orEmpty() }
    val code = o.optSafeText("code").trim()
        .ifBlank { o.optSafeText("error_code").trim() }
        .ifBlank { errorObj?.optSafeText("code")?.trim().orEmpty() }
    val status = o.optSafeText("status").trim().lowercase()
    val ok = when {
        o.has("ok") -> o.optFlexibleBoolean("ok", false)
        o.has("success") -> o.optFlexibleBoolean("success", false)
        status in setOf("ok", "success", "succeeded") -> true
        status in setOf("error", "failed", "failure") -> false
        errorObj != null -> false
        else -> true
    }
    if (!ok) {
        // 后端给了 kind 就按 kind 说人话（0.2.2）；没给才从原文归类。
        val kind = o.optSafeText("kind").trim()
        val reason = modelTestFailureHuman(kind)
            ?: modelErrorChinese(rawMessage, code)
        return ModelTestResult(false, reason)
    }
    if (rawMessage.hasChinese()) return ModelTestResult(true, rawMessage)
    val model = o.optSafeText("model").trim()
    val latencyMs = listOf("latency_ms", "elapsed_ms", "duration_ms")
        .firstNotNullOfOrNull { key ->
            o.opt(key)?.let { (it as? Number)?.toLong() }
        }
    val parts = StringBuilder("连接正常")
    if (model.isNotBlank()) parts.append("，模型 $model 可用")
    if (latencyMs != null && latencyMs >= 0) {
        parts.append(
            if (latencyMs >= 1000) {
                "，约 ${String.format(Locale.CHINA, "%.1f", latencyMs / 1000.0)} 秒回话"
            }
            else "，约 $latencyMs 毫秒回话"
        )
    }
    parts.append("。")
    return ModelTestResult(true, parts.toString())
}

fun parsePrefs(o: JSONObject): CharacterPrefs = CharacterPrefs(
    characterId = o.optLong("character_id"),
    theaterLevelEnabled = o.optBoolean("theater_level_enabled"),
    proactiveFreq = o.optString("proactive_freq", "normal"),
    theaterLevelGlobal = if (o.has("theater_level_global") && !o.isNull("theater_level_global")) {
        o.optBoolean("theater_level_global")
    } else null,
    theaterLevelAvailable = o.optFlexibleBoolean("theater_level_available", false),
    lastProactiveAt = o.optString("last_proactive_at"),
)

fun parseRegexRule(o: JSONObject): RegexRule = RegexRule(
    id = o.optLong("id"),
    characterId = o.optLong("character_id"),
    name = o.optString("name").ifBlank { o.optString("scriptName") },
    findRegex = o.optString("find_regex").ifBlank { o.optString("findRegex") },
    replaceString = o.optString("replace_string").ifBlank { o.optString("replaceString") },
    placement = when (val p = o.opt("placement")) {
        is JSONArray -> (0 until p.length()).joinToString(",") { p.optString(it) }
        null -> ""
        else -> p.toString()
    },
    enabled = if (o.has("enabled")) o.optBoolean("enabled", true)
    else !o.optBoolean("disabled"),
    level = o.optString("level", "L0"),
)

// DST：后端按当前偏移换算，历史日记可能差1小时。前端按该时刻
// 手机时区实际偏移重算（epoch 不变，格式化用本地时区）。
fun diaryLocalCreatedAt(createdAt: String): String {
    val ms = parseMessageTimeMillis(createdAt) ?: return createdAt
    val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", java.util.Locale.US)
    fmt.timeZone = java.util.TimeZone.getDefault()
    return fmt.format(java.util.Date(ms))
}
fun parseDiary(o: JSONObject): DiaryItem = DiaryItem(
    id = o.optLong("id"),
    content = o.optString("content"),
    level = o.optString("level", "L0"),
    createdAt = diaryLocalCreatedAt(o.optString("created_at")),
)

fun parseProactive(o: JSONObject): ProactiveResult {
    val raw = o.opt("message")
    val message = when (raw) {
        is JSONObject -> parseMessage(raw)
        is String -> raw.takeIf { it.isNotBlank() }?.let {
            ChatMessage(
                id = 0, kind = "daily", role = "assistant",
                content = it, level = "L0", createdAt = "",
            )
        }
        else -> null
    }
    return ProactiveResult(
        sent = o.optBoolean("sent"),
        message = message,
        reason = o.optString("reason"),
        nextAt = o.optString("next_at"),
    )
}

fun parseDiaryGenerate(o: JSONObject): DiaryGenerateResult = DiaryGenerateResult(
    diary = o.optJSONObject("diary")?.let { parseDiary(it) },
    created = o.optBoolean("created"),
)

/** 日记日期展示：created_at 形如 "2026-12-28 21:30" 或 ISO，取日期+时间人话化。 */
fun diaryDateLabel(createdAt: String): String {
    val date = createdAt.take(10)
    val parts = date.split("-")
    if (parts.size != 3) return createdAt.take(16)
    val month = parts[1].toIntOrNull() ?: return createdAt.take(16)
    val day = parts[2].toIntOrNull() ?: return createdAt.take(16)
    val time = createdAt.drop(11).take(5)
    val base = "${parts[0]}年${month}月${day}日"
    return if (time.length == 5 && time[2] == ':') "$base $time" else base
}

/** created_at 是否落在 today（"yyyy-MM-dd"，本地日期）这一天。 */
fun diaryIsToday(createdAt: String, today: String): Boolean =
    createdAt.startsWith(today)

/**
 * 日记页角的心情（翻书页用）：日记本身没有心情字段，只认正文里
 * 明确写出的情绪词，按在正文中出现的先后取第一个；被「不/没」
 * 否定掉的不算（「不开心」不是开心）。一个都没有就返回空串，
 * 界面省略不显示，绝不替 TA 编心情。
 */
fun diaryMoodFromContent(content: String): String {
    val moods = listOf(
        "开心", "高兴", "快乐", "幸福", "安心", "平静", "温暖", "感动",
        "期待", "想你", "想念", "难过", "伤心", "委屈", "生气", "疲惫",
        "好累", "紧张", "害怕", "孤单", "寂寞",
    )
    var best = ""
    var bestIndex = Int.MAX_VALUE
    for (mood in moods) {
        var from = 0
        while (true) {
            val index = content.indexOf(mood, from)
            if (index < 0) break
            val negated = index > 0 &&
                (content[index - 1] == '不' || content[index - 1] == '没')
            if (!negated) {
                if (index < bestIndex) {
                    bestIndex = index
                    best = mood
                }
                break
            }
            from = index + mood.length
        }
    }
    return best
}

/**
 * 从导入文件文本里抽正则规则数组，兼容三种形状：
 * 1) 纯数组 [{...}, ...]
 * 2) 含 regex_scripts 的对象（酒馆导出）
 * 3) 整张酒馆卡（data.extensions.regex_scripts）
 * 每条规则保留原字段，并补齐后端字段名（name/find_regex/replace_string/enabled），
 * 酒馆原名（scriptName/findRegex/...）也原样保留，后端按哪套读都能读。
 * 抽不到返回 null。
 */
fun extractRegexScripts(text: String): JSONArray? {
    val trimmed = text.trim()
    val raw: JSONArray? = when {
        trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
        trimmed.startsWith("{") -> {
            val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            root.optJSONArray("regex_scripts")
                ?: root.optJSONArray("rules")
                ?: root.optJSONObject("extensions")?.optJSONArray("regex_scripts")
                ?: root.optJSONObject("data")?.optJSONArray("regex_scripts")
                ?: root.optJSONObject("data")?.optJSONObject("extensions")
                    ?.optJSONArray("regex_scripts")
        }
        else -> null
    }
    if (raw == null || raw.length() == 0) return null
    val out = JSONArray()
    for (i in 0 until raw.length()) {
        val src = raw.optJSONObject(i) ?: continue
        val rule = JSONObject(src.toString())
        if (!rule.has("name") && rule.has("scriptName")) {
            rule.put("name", rule.optString("scriptName"))
        }
        if (!rule.has("find_regex") && rule.has("findRegex")) {
            rule.put("find_regex", rule.optString("findRegex"))
        }
        if (!rule.has("replace_string") && rule.has("replaceString")) {
            rule.put("replace_string", rule.optString("replaceString"))
        }
        if (!rule.has("enabled") && rule.has("disabled")) {
            rule.put("enabled", !rule.optBoolean("disabled"))
        }
        out.put(rule)
    }
    return if (out.length() == 0) null else out
}

fun parseWorldEntry(o: JSONObject): WorldEntry {
    // keywords 后端契约是逗号分隔文本，也容忍数组形状，列表分级照常显示。
    val keywords = when (val raw = o.opt("keywords")) {
        is JSONArray -> (0 until raw.length())
            .mapNotNull { raw.optString(it).trim().takeIf { k -> k.isNotBlank() } }
            .joinToString(",")
        else -> o.optSafeText("keywords")
    }
    return WorldEntry(
        id = o.optLong("id"),
        characterId = o.optLong("character_id"),
        keywords = keywords,
        content = o.optSafeText("content"),
        level = normalizeLevel(o.optSafeText("level")),
        enabled = o.optFlexibleBoolean("enabled", true),
        secondaryKeywords = o.optSafeText("secondary_keywords"),
        isConstant = o.optFlexibleBoolean("is_constant", false),
        probability = o.optDouble("probability", 100.0).coerceIn(0.0, 100.0),
        depth = o.optInt("depth", 4).coerceIn(0, 50),
    )
}

private fun parseMemoryArray(arr: JSONArray?): List<MemoryItem> {
    if (arr == null) return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val o = arr.optJSONObject(i) ?: return@mapNotNull null
        val content = o.optSafeText("content").trim()
        if (content.isBlank()) return@mapNotNull null
        MemoryItem(
            id = o.optLong("id"),
            content = content,
            level = normalizeLevel(o.optSafeText("level")),
            group = o.optSafeText("group"),
            groupLabel = o.optSafeText("group_label"),
            lastTouched = o.optSafeText("last_touched"),
            importance = o.optDouble("importance", 0.5).toFloat().coerceIn(0f, 1f),
        )
    }
}

/**
 * 记忆四层解析：新字段 quick/long_term/fading/archived；
 * 兼容旧三层 strong（→长期）/forgotten（→归档）；
 * 也容忍扁平列表 {memories|items:[...]} 按每条的 group 分桶。
 * 任何一层缺失都是空列表，空组不崩。
 */
fun parseMemories(o: JSONObject): MemoryGroups {
    val quick = parseMemoryArray(o.optJSONArray("quick"))
    val longTerm = parseMemoryArray(
        o.optJSONArray("long_term") ?: o.optJSONArray("strong")
    )
    val fading = parseMemoryArray(o.optJSONArray("fading"))
    val archived = parseMemoryArray(
        o.optJSONArray("archived") ?: o.optJSONArray("forgotten")
    )
    if (quick.isNotEmpty() || longTerm.isNotEmpty() ||
        fading.isNotEmpty() || archived.isNotEmpty()
    ) {
        return MemoryGroups(quick, longTerm, fading, archived)
    }
    val flat = parseMemoryArray(
        o.optJSONArray("memories") ?: o.optJSONArray("items") ?: o.optJSONArray("data")
    )
    if (flat.isEmpty()) return MemoryGroups()
    return MemoryGroups(
        quick = flat.filter { it.group == "quick" },
        longTerm = flat.filter { it.group == "long_term" || it.group == "strong" },
        fading = flat.filter { it.group == "fading" },
        archived = flat.filter { it.group == "archived" || it.group == "forgotten" },
    )
}

/**
 * 剧场选项：后端生成的具体台词/动作原样显示。
 * 兼容字符串数组与对象数组（text/line/label/content/action 等字段），
 * 去空白、去重、保序，绝不替换成前端写死的空选项。
 */
private fun parseChoices(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val choices = LinkedHashSet<String>()
    for (i in 0 until arr.length()) {
        val text = when (val value = arr.opt(i)) {
            is String -> value.trim()
            is JSONObject -> listOf(
                "text", "line", "label", "content", "action", "title", "value",
            ).firstNotNullOfOrNull { key ->
                value.optSafeText(key).trim().takeIf { it.isNotBlank() }
            }.orEmpty()
            else -> ""
        }
        // 前端兜底（0.0.23）：短选项一行，超长截断不占屏。
        val short = text.replace(Regex("\\s+"), " ").take(14)
        if (short.isNotBlank()) choices.add(short)
        if (choices.size >= 6) break
    }
    return choices.toList()
}

private fun JSONObject.optChoices(): List<String> =
    parseChoices(
        optJSONArray("choices")
            ?: optJSONArray("suggested_choices")
            ?: optJSONArray("options")
            ?: optJSONArray("replies")
    )

fun parseTheaterScene(o: JSONObject): TheaterScene {
    val id = o.optString("id")
    val lockReason = o.optSafeText("lock_reason").trim()
    return TheaterScene(
        id = id,
        title = o.optString("title"),
        subtitle = o.optString("subtitle"),
        level = normalizeLevel(o.optSafeText("level")),
        locked = o.optFlexibleBoolean("locked", false),
        lockReason = if (lockReason.isBlank()) "" else {
            chineseErrorText(lockReason, "这一个场景还锁着，暂时演不了。")
        },
        isCardOpening = o.optFlexibleBoolean(
            "is_card_opening", id == "card_opening",
        ) || id == "card_opening",
        minStage = o.optInt("min_stage").coerceIn(0, 4),
        category = o.optSafeText("category").trim().ifBlank { "preset" },
        source = o.optSafeText("source").trim().ifBlank {
            o.optSafeText("category").trim().ifBlank { "preset" }
        },
        prompt = o.optSafeText("prompt"),
        chapter = o.optInt("chapter", 0).coerceAtLeast(0),
        goal = o.optSafeText("goal").trim(),
        completed = o.optFlexibleBoolean("completed", false),
        pluginId = o.optSafeText("plugin_id").trim(),
        imagePath = o.optSafeText("image_path").trim(),
    )
}

fun parseTheaterStart(o: JSONObject): TheaterStart {
    val linesArr = o.optJSONArray("lines")
    val lines = if (linesArr == null) emptyList() else (0 until linesArr.length()).mapNotNull { i ->
        val l = linesArr.optJSONObject(i) ?: return@mapNotNull null
        TheaterResumeLine(l.optLong("id"), l.optSafeText("role"), l.optSafeText("content"))
    }.filter { it.content.isNotBlank() }
    return TheaterStart(
        sessionId = o.optLong("session_id"),
        title = o.optString("title"),
        level = normalizeLevel(o.optSafeText("level")),
        opening = o.optString("opening"),
        choices = o.optChoices(),
        status = parseStatus(o.optJSONArray("status")),
        personaName = o.optSafeText("persona_name"),
        lines = lines,
        choicesEnabled = o.optFlexibleBoolean("choices_enabled", true),
        chapter = o.optInt("chapter", 0).coerceAtLeast(0),
        pluginId = o.optSafeText("plugin_id").trim(),
        imagePath = o.optSafeText("image_path").trim(),
    )
}

fun parseTheaterReply(o: JSONObject): TheaterReply = TheaterReply(
    reply = o.optString("reply"),
    choices = o.optChoices(),
    status = parseStatus(o.optJSONArray("status")),
    settlement = parseTheaterSettlement(o),
    streamTruncated = o.optFlexibleBoolean("stream_truncated", false),
)

// ---------- 聊天时间分隔（0.0.19，微信式） ----------

/** 后端 created_at（UTC RFC3339）-> 毫秒；解析不了返回 null，不显示分隔。 */
fun parseMessageTimeMillis(createdAt: String): Long? {
    val s = createdAt.trim()
    if (s.isEmpty()) return null
    return runCatching { java.time.Instant.parse(s).toEpochMilli() }.getOrNull()
        ?: runCatching {
            java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli()
        }.getOrNull()
}

/**
 * 相邻消息的时间分隔标签（北京时间）：首条必显；间隔超过 30 分钟
 * 或跨天时显示当前条的时间，其余返回 null（界面不吵）。
 * 今天/昨天带字样，更早 M月d日，跨年带年份。
 */
fun timeSeparatorLabel(prevMillis: Long?, curMillis: Long?, nowMillis: Long): String? {
    if (curMillis == null) return null
    val zone = java.time.ZoneId.of("Asia/Shanghai")
    val cur = java.time.Instant.ofEpochMilli(curMillis).atZone(zone)
    val show = if (prevMillis == null) {
        true
    } else {
        val prev = java.time.Instant.ofEpochMilli(prevMillis).atZone(zone)
        curMillis - prevMillis > 30 * 60 * 1000L || cur.toLocalDate() != prev.toLocalDate()
    }
    if (!show) return null
    val today = java.time.Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val time = String.format(Locale.CHINA, "%02d:%02d", cur.hour, cur.minute)
    return when {
        cur.toLocalDate() == today -> "今天 $time"
        cur.toLocalDate() == today.minusDays(1) -> "昨天 $time"
        cur.year == today.year -> "${cur.monthValue}月${cur.dayOfMonth}日 $time"
        else -> "${cur.year}年${cur.monthValue}月${cur.dayOfMonth}日 $time"
    }
}

/** 手账九宫格列数（0.0.24）：小屏或系统字号调大时自动两格一排，避免错位。 */
fun journalGridColumns(widthDp: Float, fontScale: Float): Int =
    if (widthDp < 350f || fontScale >= 1.3f) 2 else 3

/** 演出段内片段类型：旁白（括号/星号）/ 台词（引号）/ 无标记正文。 */
enum class TheaterSegmentKind { NARRATION, DIALOGUE, PLAIN }

data class TheaterSegment(val kind: TheaterSegmentKind, val text: String)

private val THEATER_PAIRS = mapOf(
    '（' to ('）' to TheaterSegmentKind.NARRATION),
    '(' to (')' to TheaterSegmentKind.NARRATION),
    '「' to ('」' to TheaterSegmentKind.DIALOGUE),
    '『' to ('』' to TheaterSegmentKind.DIALOGUE),
    '“' to ('”' to TheaterSegmentKind.DIALOGUE),
)

/**
 * 演出段内切分（0.0.24）：模型常把（动作）和「台词」写在同一段，
 * 按整段判定会把台词误认成旁白；这里逐字扫描，括号段为旁白、
 * 引号段为台词、其余为正文。同类括号嵌套按深度配对，内层异类
 * 引号原样保留在外层里；未闭合的标记容错到段尾，不断句丢失。
 */
fun splitTheaterParagraph(paragraph: String): List<TheaterSegment> {
    val out = mutableListOf<TheaterSegment>()
    val plain = StringBuilder()
    fun flushPlain() {
        val t = stripAsteriskMarkers(plain.toString()).trim()
        if (t.isNotEmpty()) out += TheaterSegment(TheaterSegmentKind.PLAIN, t)
        plain.clear()
    }
    var i = 0
    while (i < paragraph.length) {
        val ch = paragraph[i]
        val pair = THEATER_PAIRS[ch]
        if (pair != null) {
            val (close, kind) = pair
            var depth = 1
            var j = i + 1
            while (j < paragraph.length && depth > 0) {
                when (paragraph[j]) {
                    ch -> depth++
                    close -> depth--
                }
                if (depth > 0) j++
            }
            val end = if (depth == 0) j + 1 else paragraph.length
            flushPlain()
            out += TheaterSegment(kind, stripAsteriskMarkers(paragraph.substring(i, end)).trim())
            i = end
        } else if (ch == '*') {
            // 星号动作是旁白，标记本身不显示（B批兜底）；**…** 同理。
            val double = i + 1 < paragraph.length && paragraph[i + 1] == '*'
            val markerLen = if (double) 2 else 1
            val close = if (double) paragraph.indexOf("**", i + 2)
                else paragraph.indexOf('*', i + 1)
            val inner = if (close > i + markerLen)
                paragraph.substring(i + markerLen, close) else ""
            if (inner.isNotBlank() && inner.first() != ' ' && inner.last() != ' ') {
                flushPlain()
                out += TheaterSegment(
                    TheaterSegmentKind.NARRATION,
                    stripAsteriskMarkers(inner).trim(),
                )
                i = close + markerLen
            } else {
                plain.append(ch); i++
            }
        } else {
            plain.append(ch); i++
        }
    }
    flushPlain()
    return out
}


// ---------- 插件地基（plugin 分支） ----------

/** 指令类内容（词包）：导入确认页逐条勾选，默认不生效。 */
data class PluginInstruction(
    val id: String,
    val name: String,
    val kind: String,
    val level: String,
    val preview: String,
)

data class PluginCharacterState(
    val characterId: Long,
    val name: String,
    val enabled: Boolean,
    // 0.2.0：是否在包声明的适用范围内；后端没标为 null（照列），
    // 标了 false 的管理页不列开关（范围外后端也拒绝启用）。
    val inScope: Boolean? = null,
)

data class PluginTemplateInfo(val id: String, val name: String, val detail: String, val description: String = "")

data class InstalledPluginInfo(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    val sceneCount: Int,
    val worldCount: Int,
    val packCount: Int,
    val personalityCount: Int,
    val statusTemplateCount: Int,
    val lifeEventCount: Int = 0,
    val routineCount: Int = 0,
    val festivalCount: Int = 0,
    val growthRouteCount: Int = 0,
    val tonePackCount: Int = 0,
    val memoryTraitCount: Int = 0,
    // 0.1.15：随机事件包与主题包计数 + 主题本体（外观设置直接用）。
    val randomEventCount: Int = 0,
    val themeCount: Int = 0,
    val themes: List<ThemeSpec> = emptyList(),
    val instructions: List<PluginInstruction>,
    val enabledInstructions: List<String>,
    val personalityTemplates: List<PluginTemplateInfo>,
    val statusTemplates: List<PluginTemplateInfo>,
    val characters: List<PluginCharacterState>,
    val attachmentCount: Int = 0,
    // 0.2.0：适用范围声明 / 签名状态 / 类别（规则包 category=rule）。
    val appliesTo: AppliesTo? = null,
    val signatureStatus: String = "",
    val category: String = "",
)

data class PluginPreview(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    val sceneCount: Int,
    val worldCount: Int,
    val packCount: Int,
    val personalityCount: Int,
    val statusTemplateCount: Int,
    val lifeEventCount: Int = 0,
    val routineCount: Int = 0,
    val festivalCount: Int = 0,
    val growthRouteCount: Int = 0,
    val tonePackCount: Int = 0,
    val memoryTraitCount: Int = 0,
    val randomEventCount: Int = 0,
    val themeCount: Int = 0,
    val instructions: List<PluginInstruction>,
    val warnings: List<String>,
    val alreadyInstalled: Boolean,
    val installedVersion: String,
    val attachmentCount: Int = 0,
    val attachmentTotalBytes: Long = 0,
    // 0.2.0：适用范围声明、后端预选的 TA、签名状态、类别、
    // 初始记忆明细、Markdown 内容文件数、可选 TA 列表（后端带才有）。
    val appliesTo: AppliesTo? = null,
    val preselectedCharacterIds: List<Long> = emptyList(),
    val signatureStatus: String = "",
    val category: String = "",
    val initialMemories: List<InitialMemory> = emptyList(),
    val markdownCount: Int = 0,
    val scopeCharacters: List<ScopeCharacter> = emptyList(),
)

private fun parsePluginInstructions(o: JSONObject): List<PluginInstruction> {
    val arr = o.optJSONArray("instructions") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val item = arr.optJSONObject(i) ?: return@mapNotNull null
        val id = item.optSafeText("id").trim()
        if (id.isEmpty()) return@mapNotNull null
        PluginInstruction(
            id = id,
            name = item.optSafeText("name").trim().ifBlank { "词包" },
            kind = item.optSafeText("kind").trim(),
            level = item.optSafeText("level").trim(),
            preview = item.optSafeText("preview").trim(),
        )
    }
}

private fun JSONObject.pluginCount(key: String): Int =
    optJSONObject("counts")?.optInt(key, 0)?.coerceAtLeast(0) ?: 0

fun parsePluginPreview(o: JSONObject): PluginPreview = PluginPreview(
    id = o.optSafeText("id").trim(),
    name = o.optSafeText("name").trim(),
    version = o.optSafeText("version").trim(),
    author = parsePackageAuthor(o),
    description = o.optSafeText("description").trim(),
    sceneCount = o.pluginCount("scenes"),
    worldCount = o.pluginCount("world_entries"),
    packCount = o.pluginCount("prompt_packs"),
    personalityCount = o.pluginCount("personality_templates"),
    statusTemplateCount = o.pluginCount("status_field_templates"),
    lifeEventCount = o.pluginCount("life_events"),
    routineCount = o.pluginCount("routines"),
    festivalCount = o.pluginCount("festivals"),
    growthRouteCount = o.pluginCount("growth_routes"),
    tonePackCount = o.pluginCount("tone_packs"),
    memoryTraitCount = o.pluginCount("memory_traits"),
    randomEventCount = pluginContentCount(o, "random_events"),
    themeCount = parseThemesFromPlugin(o).size.takeIf { it > 0 } ?: pluginContentCount(o, "themes"),
    instructions = parsePluginInstructions(o),
    warnings = o.optJSONArray("warnings")?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).trim().takeIf { it.isNotEmpty() }
        }
    } ?: emptyList(),
    alreadyInstalled = o.optFlexibleBoolean("already_installed", false),
    installedVersion = o.optSafeText("installed_version").trim(),
    attachmentCount = o.optInt("attachment_count", 0).coerceAtLeast(0),
    attachmentTotalBytes = o.optLong("attachment_total_bytes", 0L).coerceAtLeast(0L),
    appliesTo = parseAppliesToField(o),
    preselectedCharacterIds = parseCharacterIdList(o, "preselected_character_ids"),
    signatureStatus = parseSignatureStatus(o),
    category = o.optSafeText("category").trim()
        .ifBlank { o.optJSONObject("manifest")?.optSafeText("category")?.trim().orEmpty() },
    initialMemories = parseInitialMemories(o),
    markdownCount = parseMarkdownCount(o),
    scopeCharacters = parseScopeCharacters(o),
)

private fun parsePluginTemplates(o: JSONObject, key: String): List<PluginTemplateInfo> {
    val arr = o.optJSONArray(key) ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val item = arr.optJSONObject(i) ?: return@mapNotNull null
        val id = item.optSafeText("id").trim()
        if (id.isEmpty()) return@mapNotNull null
        val detail = if (key == "status_field_templates") {
            val fields = item.optJSONArray("fields")
            val labels = if (fields == null) emptyList() else (0 until fields.length())
                .mapNotNull { j -> fields.optJSONObject(j)?.optSafeText("label")?.trim() }
                .filter { it.isNotEmpty() }
            labels.joinToString("、")
        } else {
            item.optSafeText("summary").trim()
        }
        PluginTemplateInfo(id, item.optSafeText("name").trim(), detail, item.optSafeText("description").trim())
    }
}

fun parseInstalledPlugin(o: JSONObject): InstalledPluginInfo? {
    val id = o.optSafeText("id").trim()
    if (id.isEmpty()) return null
    val characters = o.optJSONArray("characters")?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            val item = arr.optJSONObject(i) ?: return@mapNotNull null
            val cid = item.optLong("character_id", 0L)
            if (cid <= 0) return@mapNotNull null
            PluginCharacterState(
                cid,
                item.optSafeText("name").trim(),
                item.optFlexibleBoolean("enabled", true),
                inScope = when {
                    item.has("in_scope") -> item.optFlexibleBoolean("in_scope", true)
                    item.has("in_applies_to") ->
                        item.optFlexibleBoolean("in_applies_to", true)
                    else -> null
                },
            )
        }
    } ?: emptyList()
    return InstalledPluginInfo(
        id = id,
        name = o.optSafeText("name").trim(),
        version = o.optSafeText("version").trim(),
        author = parsePackageAuthor(o),
        description = o.optSafeText("description").trim(),
        sceneCount = o.pluginCount("scenes"),
        worldCount = o.pluginCount("world_entries"),
        packCount = o.pluginCount("prompt_packs"),
        personalityCount = o.pluginCount("personality_templates"),
        statusTemplateCount = o.pluginCount("status_field_templates"),
        lifeEventCount = o.pluginCount("life_events"),
        routineCount = o.pluginCount("routines"),
        festivalCount = o.pluginCount("festivals"),
        growthRouteCount = o.pluginCount("growth_routes"),
        tonePackCount = o.pluginCount("tone_packs"),
        memoryTraitCount = o.pluginCount("memory_traits"),
        randomEventCount = pluginContentCount(o, "random_events"),
        themeCount = parseThemesFromPlugin(o).size.takeIf { it > 0 } ?: pluginContentCount(o, "themes"),
        themes = parseThemesFromPlugin(o),
        instructions = parsePluginInstructions(o),
        enabledInstructions = o.optJSONArray("enabled_instructions")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optString(i).trim().takeIf { it.isNotEmpty() }
            }
        } ?: emptyList(),
        personalityTemplates = parsePluginTemplates(o, "personality_templates"),
        statusTemplates = parsePluginTemplates(o, "status_field_templates"),
        characters = characters,
        attachmentCount = o.optInt("attachment_count", 0).coerceAtLeast(0),
        appliesTo = parseAppliesToField(o),
        signatureStatus = parseSignatureStatus(o),
        category = o.optSafeText("category").trim()
            .ifBlank { o.optJSONObject("manifest")?.optSafeText("category")?.trim().orEmpty() },
    )
}

fun parsePluginList(o: JSONObject): List<InstalledPluginInfo> {
    val arr = o.optJSONArray("plugins") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        arr.optJSONObject(i)?.let { parseInstalledPlugin(it) }
    }
}

/** 插件内容计数的人话摘要，管理页/确认页共用。 */
fun pluginCountsText(
    scenes: Int, world: Int, packs: Int, personality: Int, statusTemplates: Int,
    lifeEvents: Int = 0, routines: Int = 0,
    festivals: Int = 0, growthRoutes: Int = 0, tonePacks: Int = 0, memoryTraits: Int = 0,
    randomEvents: Int = 0, themes: Int = 0,
): String {
    val parts = mutableListOf<String>()
    if (scenes > 0) parts += "剧场场景 $scenes"
    if (world > 0) parts += "世界书 $world 条"
    if (packs > 0) parts += "词包 $packs"
    if (personality > 0) parts += "性格模板 $personality"
    if (statusTemplates > 0) parts += "状态字段模板 $statusTemplates"
    if (lifeEvents > 0) parts += "生活事件 $lifeEvents 条"
    if (routines > 0) parts += "作息 $routines 套"
    if (festivals > 0) parts += "节日仪式 $festivals 个"
    if (growthRoutes > 0) parts += "成长路线 $growthRoutes 条"
    if (tonePacks > 0) parts += "称呼语气 $tonePacks 套"
    if (memoryTraits > 0) parts += "记忆性格 $memoryTraits 套"
    if (randomEvents > 0) parts += "随机事件 $randomEvents 条"
    if (themes > 0) parts += "主题 $themes 套"
    return if (parts.isEmpty()) "没有内容" else parts.joinToString(" · ")
}

/** 角色分层（0.1.11）：日常人设/TA日常/剧场规则 + 锚点回查 + 注入统计。 */
data class CharacterLayer(
    val key: String, val label: String, val text: String,
    val chars: Int, val cap: Int, val sourceKind: String, val enabled: Boolean,
) {
    val sourceLabel: String get() = when (sourceKind) {
        "original" -> "原卡原文"
        "user_edited" -> "你手改的"
        "ai_extracted" -> "AI 提炼"
        else -> sourceKind
    }
}

data class CharacterLayersInfo(
    val hasLayers: Boolean,
    val descriptionChars: Int,
    val layers: List<CharacterLayer>,
    val anchors: List<String>,
    val dailyInjectedChars: Int,
    val theaterInjectedChars: Int,
    val dailyNotCarried: List<String>,
    val theaterNotCarried: List<String>,
)

fun parseCharacterLayers(o: JSONObject): CharacterLayersInfo {
    val layers = o.optJSONArray("layers")?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            val item = arr.optJSONObject(i) ?: return@mapNotNull null
            CharacterLayer(
                key = item.optSafeText("key"), label = item.optSafeText("label"),
                text = item.optSafeText("text"), chars = item.optInt("chars", 0),
                cap = item.optInt("cap", 0), sourceKind = item.optSafeText("source_kind"),
                enabled = item.optFlexibleBoolean("enabled", true),
            )
        }
    } ?: emptyList()
    val anchors = o.optJSONArray("anchors")?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            val item = arr.optJSONObject(i) ?: return@mapNotNull null
            val cat = item.optSafeText("category").trim()
            val text = item.optSafeText("text").trim()
            if (text.isEmpty()) null else if (cat.isEmpty()) text else "【$cat】$text"
        }
    } ?: emptyList()
    val injection = o.optJSONObject("injection")
    fun notCarried(key: String): List<String> =
        injection?.optJSONArray(key)?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { s -> s.isNotEmpty() } }
        } ?: emptyList()
    return CharacterLayersInfo(
        hasLayers = o.optFlexibleBoolean("has_layers", false),
        descriptionChars = o.optInt("description_chars", 0),
        layers = layers, anchors = anchors,
        dailyInjectedChars = injection?.optInt("daily_chars", 0) ?: 0,
        theaterInjectedChars = injection?.optInt("theater_chars", 0) ?: 0,
        dailyNotCarried = notCarried("daily_not_carried"),
        theaterNotCarried = notCarried("theater_not_carried"),
    )
}

/** 角色扩展导入预览（0.1.10）：转换工具原生角色包 v1。 */
data class CharacterExtensionPreview(
    val name: String,
    val gender: String,
    val age: Int?,
    val summary: String,
    val hasAvatar: Boolean,
    val multiCharacter: Boolean,
    val otherCharacters: List<String>,
    val personaChars: Int,
    val lifeChars: Int,
    val worldBookCount: Int,
    val openingCount: Int,
    val statusLabels: List<String>,
    val regexCount: Int,
    val theaterRulesChars: Int,
    val relationshipSuggestion: String,
    val addressTermSuggestion: String,
    val metDaysSuggestion: Int?,
    val coreAnchorCount: Int,
    val coveragePercent: Double?,
    val unplacedSegments: Int?,
    val dropped: List<String>,
    val unsupported: List<String>,
    val warnings: List<String>,
    val duplicateName: String?,
    // 0.2.0：作者、签名状态、初始记忆明细（预览明示）。
    val author: String = "",
    val signatureStatus: String = "",
    val initialMemories: List<InitialMemory> = emptyList(),
    // 记性性格档位：manifest 没写为均衡，预览明示、入住落库。
    val memoryTier: String = "balanced",
)

fun parseCharacterExtensionPreview(o: JSONObject): CharacterExtensionPreview {
    fun strings(key: String): List<String> =
        o.optJSONArray(key)?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { v -> v.isNotEmpty() } }
        } ?: emptyList()
    val coverage = o.optJSONObject("coverage")
    return CharacterExtensionPreview(
        name = o.optSafeText("name").trim(),
        // 入住性别判不出保持 ""，确认弹窗强制选，不静默变女。
        gender = normalizeGender(o.optSafeText("gender")),
        age = if (o.isNull("age")) null else o.optInt("age").takeIf { it > 0 },
        summary = o.optSafeText("summary").trim(),
        hasAvatar = o.optFlexibleBoolean("has_avatar", false),
        multiCharacter = o.optFlexibleBoolean("multi_character", false),
        otherCharacters = strings("other_characters"),
        personaChars = o.optInt("persona_chars", 0),
        lifeChars = o.optInt("life_chars", 0),
        worldBookCount = o.optInt("world_book_count", 0),
        openingCount = o.optInt("opening_count", 0),
        statusLabels = o.optJSONArray("status_fields")?.let { arr ->
            (0 until arr.length()).mapNotNull {
                arr.optJSONObject(it)?.optSafeText("label")?.trim()?.takeIf { v -> v.isNotEmpty() }
            }
        } ?: emptyList(),
        regexCount = o.optInt("regex_count", 0),
        theaterRulesChars = o.optInt("theater_rules_chars", 0),
        relationshipSuggestion = o.optSafeText("relationship_suggestion").trim(),
        addressTermSuggestion = o.optSafeText("address_term_suggestion").trim(),
        metDaysSuggestion = if (o.isNull("met_days_suggestion")) null
            else o.optInt("met_days_suggestion").takeIf { it >= 1 },
        coreAnchorCount = o.optInt("core_anchor_count", 0),
        coveragePercent = coverage?.optDouble("percent")?.takeIf { !it.isNaN() },
        unplacedSegments = coverage?.optInt("unplaced_segments"),
        dropped = strings("dropped"),
        unsupported = strings("unsupported"),
        warnings = strings("warnings"),
        duplicateName = o.optJSONObject("duplicate")?.optSafeText("name")?.trim()
            ?.takeIf { it.isNotEmpty() },
        author = parsePackageAuthor(o),
        signatureStatus = parseSignatureStatus(o),
        initialMemories = parseInitialMemories(o),
        memoryTier = parseMemoryTier(o),
    )
}

/** 数据占用总览一行（0.1.13 清理入口）。 */
data class DataUsageItem(
    val characterId: Long, val name: String,
    val messageCount: Long, val bytes: Long,
)

/** TA 的心事一条（0.1.13）：wish 心愿 / complaint 抱怨。 */
data class HeartItem(
    val id: Long, val kind: String, val content: String,
    val source: String = "", val status: String = "open",
    val createdAt: String = "",
)

/** 一周生活线（0.1.16）：TA 本周在忙的一件事，每天推进一格。 */
data class WeeklyLineInfo(
    val title: String, val detail: String, val status: String,
    val dayIndex: Int, val todayBeat: String,
)

/** 心愿纪念物（0.1.16）：心愿实现后留在手账的纪念卡。 */
data class KeepsakeItem(
    val id: Long, val title: String, val quote: String, val keptDate: String,
)

/** 共同小事（0.1.16）：TA 的邀请与一起做过的记录。 */
data class SharedMomentItem(
    val id: Long, val kind: String, val title: String, val status: String,
)

data class LifeLineInfo(
    val weekly: WeeklyLineInfo?,
    val keepsakes: List<KeepsakeItem>,
    val sharedMoments: List<SharedMomentItem>,
)
