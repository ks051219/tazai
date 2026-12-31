package com.tazai.app.data

import org.json.JSONObject

/**
 * 扩展包适用范围与签名（0.2.0 定版）：包声明给谁用，导入时确认，
 * 默认原则「没声明的，不猜、不全开、不写死」。
 * 本文件只放纯函数与容错解析，界面文案大白话，单测直接覆盖。
 */

/** 包声明的适用范围。mode: all / selected / character_packages。 */
data class AppliesTo(val mode: String, val packageIds: List<String> = emptyList())

/** 导入确认页「给谁用」列表里的一位 TA。 */
data class ScopeCharacter(val id: Long, val name: String)

/** 角色包/内容包预览里的初始记忆一条。 */
data class InitialMemory(val title: String, val content: String)

/**
 * 解析 applies_to。缺失、为空或没写 mode 都返回 null（= 没声明），
 * 界面按「没声明」明示，绝不替包猜一个范围。
 */
fun parseAppliesTo(o: JSONObject?): AppliesTo? {
    if (o == null) return null
    val mode = o.optSafeText("mode").trim()
    if (mode.isEmpty()) return null
    val ids = o.optJSONArray("package_ids")?.let { arr ->
        (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).trim().takeIf { it.isNotEmpty() }
        }
    } ?: emptyList()
    return AppliesTo(mode, ids)
}

/** 预览/列表响应里的 applies_to（顶层优先，manifest 里兜底）。 */
fun parseAppliesToField(o: JSONObject): AppliesTo? =
    parseAppliesTo(o.optJSONObject("applies_to"))
        ?: parseAppliesTo(o.optJSONObject("manifest")?.optJSONObject("applies_to"))

/** 签名状态：verified / unsigned / mismatch，缺失按未签名处理。 */
fun parseSignatureStatus(o: JSONObject): String =
    o.optSafeText("signature_status").trim()
        .ifBlank { o.optJSONObject("manifest")?.optSafeText("signature_status")?.trim().orEmpty() }

/** 作者：顶层优先，manifest 兜底。 */
fun parsePackageAuthor(o: JSONObject): String =
    o.optSafeText("author").trim()
        .ifBlank { o.optJSONObject("manifest")?.optSafeText("author")?.trim().orEmpty() }

/** id 数组容错解析：数字或数字字符串都认，坏行跳过、去重保序。 */
fun parseCharacterIdList(o: JSONObject, key: String): List<Long> {
    val arr = o.optJSONArray(key) ?: return emptyList()
    val out = mutableListOf<Long>()
    for (i in 0 until arr.length()) {
        val id = when (val v = arr.opt(i)) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
        if (id > 0 && id !in out) out += id
    }
    return out
}

/**
 * 初始记忆明细容错解析：条目可以是纯字符串，也可以是
 * {title/name, content/text/memory/detail} 对象；空条目跳过。
 */
fun parseInitialMemories(o: JSONObject): List<InitialMemory> {
    val arr = o.optJSONArray("initial_memories") ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        when (val item = arr.opt(i)) {
            is String -> item.trim().takeIf { it.isNotEmpty() }
                ?.let { InitialMemory("", it) }
            is JSONObject -> {
                val title = item.optSafeText("title").trim()
                    .ifBlank { item.optSafeText("name").trim() }
                val content = listOf("content", "text", "memory", "detail", "body")
                    .firstNotNullOfOrNull { key ->
                        item.optSafeText(key).trim().takeIf { it.isNotEmpty() }
                    }.orEmpty()
                if (title.isEmpty() && content.isEmpty()) null
                else InitialMemory(title, content)
            }
            else -> null
        }
    }
}

/** 预览响应若带 characters 列表就用它当可选范围（id + 名字）。 */
fun parseScopeCharacters(o: JSONObject): List<ScopeCharacter> {
    val arr = o.optJSONArray("characters") ?: return emptyList()
    val seen = mutableSetOf<Long>()
    return (0 until arr.length()).mapNotNull { i ->
        val item = arr.optJSONObject(i) ?: return@mapNotNull null
        val id = item.optLong("character_id", 0L).takeIf { it > 0 }
            ?: item.optLong("id", 0L)
        if (id <= 0 || !seen.add(id)) return@mapNotNull null
        ScopeCharacter(id, item.optSafeText("name").trim())
    }
}

/** Markdown 内容文件数（0.2.0 混合格式）：后端预览计数为准，字段容错。 */
fun parseMarkdownCount(o: JSONObject): Int {
    val counts = o.optJSONObject("counts")
    return listOf(
        o.optInt("markdown_count", 0),
        o.optInt("md_count", 0),
        counts?.optInt("markdown_documents", 0) ?: 0,
        counts?.optInt("markdown", 0) ?: 0,
    ).maxOrNull()?.coerceAtLeast(0) ?: 0
}

// ---------- 签名文案 ----------

fun signatureStatusText(status: String): String = when (status.trim()) {
    "verified" -> "签名已验证"
    "mismatch" -> "签名对不上，可能被改过"
    "unsigned", "" -> "未签名"
    else -> "签名状态没看懂（${status.trim()}）"
}

fun isSignatureMismatch(status: String): Boolean = status.trim() == "mismatch"

/** 「作者 X · 签名已验证」；没写作者就只说签名，不编作者。 */
fun authorSignatureText(author: String, signatureStatus: String): String {
    val sig = signatureStatusText(signatureStatus)
    val name = author.trim()
    return if (name.isEmpty()) sig else "作者 $name · $sig"
}

// ---------- 范围文案与预选 ----------

/** 导入确认页「给谁用」的说明，按声明模式说人话。 */
fun appliesToHintText(appliesTo: AppliesTo?): String = when (appliesTo?.mode) {
    null -> "这个包没声明范围，默认给全部 TA，可取消勾选。"
    "all" -> "这个包声明给全部 TA 用，已预选全部，可取消勾选。之后新建的 TA 也会自动用上。"
    "selected" -> "这个包声明由你挑给谁用：勾选要用的 TA，没勾的不会生效。"
    "character_packages" ->
        "这个包只给指定角色包入住的 TA 用，下面只列符合的 TA，可取消勾选。"
    else -> "这个包的范围声明没看懂（${appliesTo.mode}），先按下面勾选的来，没勾的不会生效。"
}

/** 管理页包卡上的一行范围说明。 */
fun appliesToScopeLabel(appliesTo: AppliesTo?): String = when (appliesTo?.mode) {
    null -> "范围：包里没声明"
    "all" -> "范围：全部 TA"
    "selected" -> "范围：导入时挑的 TA"
    "character_packages" -> "范围：指定角色包的 TA"
    else -> "范围：声明没看懂（${appliesTo.mode}）"
}

/**
 * 导入时预选哪些 TA：
 * - 没声明的旧包：预选全部（界面明示、可取消，不无声全开）；
 * - 声明全部：后端预选优先，后端没给就全部；
 * - 声明挑人 / 指定角色包：只认后端预选（指定角色包即符合的 TA），
 *   不替用户多勾。结果按角色列表顺序、只含存在的 TA。
 */
fun preselectedCharacterIds(
    appliesTo: AppliesTo?,
    backendPreselected: List<Long>,
    allCharacterIds: List<Long>,
): List<Long> {
    val wanted = when (appliesTo?.mode) {
        null -> allCharacterIds.toSet()
        "all" -> backendPreselected.toSet().ifEmpty { allCharacterIds.toSet() }
        else -> backendPreselected.toSet()
    }
    return allCharacterIds.filter { it in wanted }
}

/**
 * 导入确认页列哪些 TA：指定角色包模式只列符合的 TA
 * （后端预选即符合名单），其余模式列全部由用户勾。
 */
fun visibleScopeCharacters(
    appliesTo: AppliesTo?,
    backendPreselected: List<Long>,
    characters: List<ScopeCharacter>,
): List<ScopeCharacter> =
    if (appliesTo?.mode == "character_packages") {
        characters.filter { it.id in backendPreselected }
    } else {
        characters
    }

/**
 * 管理页只列范围内的角色开关：后端标了 in_scope=false 的不列
 * （范围外后端也会拒绝启用）；没标的按后端列表为准照列。
 */
fun scopedPluginCharacters(
    characters: List<PluginCharacterState>,
): List<PluginCharacterState> = characters.filter { it.inScope != false }

// ---------- 类别（规则包 / 混装 / 主题） ----------

fun isRuleCategory(category: String): Boolean = category.trim() == "rule"

/** 管理页页签归属：规则包只进「规则」和「全部」，不串进剧情/生活/功能。 */
fun InstalledPluginInfo.inPluginCategory(tab: String): Boolean {
    val rule = isRuleCategory(category)
    return when (tab) {
        "全部" -> true
        "规则" -> rule
        "剧情" -> !rule && sceneCount > 0
        "生活" -> !rule && (worldCount > 0 || personalityCount > 0 ||
            statusTemplateCount > 0 || lifeEventCount > 0 || routineCount > 0 ||
            festivalCount > 0 || growthRouteCount > 0 || tonePackCount > 0 ||
            memoryTraitCount > 0 || randomEventCount > 0)
        "功能" -> !rule && (packCount > 0 || themeCount > 0)
        "角色" -> false
        else -> true
    }
}

/** 纯主题包：管理页不给按角色开关，绑定只走外观页一套。 */
fun InstalledPluginInfo.isThemeOnly(): Boolean =
    themeCount > 0 && sceneCount == 0 && worldCount == 0 && packCount == 0 &&
        personalityCount == 0 && statusTemplateCount == 0 && lifeEventCount == 0 &&
        routineCount == 0 && festivalCount == 0 && growthRouteCount == 0 &&
        tonePackCount == 0 && memoryTraitCount == 0 && randomEventCount == 0 &&
        instructions.isEmpty()

/** 预览里这个包包含哪几类内容（混装明示用）。 */
fun PluginPreview.contentCategories(): List<String> {
    val out = mutableListOf<String>()
    if (sceneCount > 0) out += "剧情"
    if (worldCount > 0 || personalityCount > 0 || statusTemplateCount > 0 ||
        lifeEventCount > 0 || routineCount > 0 || festivalCount > 0 ||
        growthRouteCount > 0 || tonePackCount > 0 || memoryTraitCount > 0 ||
        randomEventCount > 0
    ) out += "生活"
    if (isRuleCategory(category)) out += "规则"
    if (themeCount > 0) out += "主题"
    return out
}

/** 「这个包混装了：剧情 + 生活，一次装好。」单类就直说类别。 */
fun pluginCategoriesText(categories: List<String>): String = when {
    categories.isEmpty() -> ""
    categories.size == 1 -> "类别：${categories[0]}"
    else -> "这个包混装了：${categories.joinToString(" + ")}，一次装好。"
}

/**
 * 预览条目数文案：以后端预览计数为准；纯 Markdown 内容包后端
 * 可能只给文件数，这时明说文件数，不写「没有内容」误导。
 */
fun PluginPreview.countsText(): String {
    val base = pluginCountsText(
        sceneCount, worldCount, packCount, personalityCount,
        statusTemplateCount, lifeEventCount, routineCount, festivalCount,
        growthRouteCount, tonePackCount, memoryTraitCount,
        randomEventCount, themeCount,
    )
    return when {
        markdownCount <= 0 -> base
        base == "没有内容" -> "Markdown 内容文件 $markdownCount 个"
        else -> "$base · Markdown 内容文件 $markdownCount 个"
    }
}

/** 预览版纯主题包判断（导入确认页决定要不要问「给谁用」）。 */
fun PluginPreview.isThemeOnlyPreview(): Boolean =
    themeCount > 0 && sceneCount == 0 && worldCount == 0 && packCount == 0 &&
        personalityCount == 0 && statusTemplateCount == 0 && lifeEventCount == 0 &&
        routineCount == 0 && festivalCount == 0 && growthRouteCount == 0 &&
        tonePackCount == 0 && memoryTraitCount == 0 && randomEventCount == 0 &&
        instructions.isEmpty()
