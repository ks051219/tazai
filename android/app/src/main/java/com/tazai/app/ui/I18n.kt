package com.tazai.app.ui

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * 界面语言（0.2.5）：中文与英文内置，其他语言走语言包导入（语言设置内独立导入）。
 * 词条表以中文原文为键；查不到就回退中文原文，绝不显示空白或键名。
 * 只翻界面文案，TA 的回复语言跟角色设定走，不跟界面。
 *
 * 带变量的句子走模板词条：键里用 {0} {1}… 占位，整句拼好后再进 t()
 * 也能对上，例如键「共 {0} 条」对「共 3 条」。译文里同样用 {0} 回填，
 * 捕获到的片段会再查一遍词条（关系名、阶段名、日期等固定词自动翻，
 * 角色名等用户内容原样保留）。代词片段（她/他/TA）按译文占位形式变格：
 * {0} 主格小写（she/he）、{0^} 主格大写（She/He）、{0o} 宾格（her/him）、
 * {0p} 所有格（her/his/TA's）；非代词片段四种写法都原样回填。
 * 用「 · 」「 + 」「、」拼起来的固定短语串（如状态行、内容计数）也会
 * 逐段查词条再拼回。语言包词条同样支持模板写法。
 */
object LangStore {
    /** 当前语言代码："zh" / "en" / 语言包 code。读它即订阅重组。 */
    val code = mutableStateOf("zh")
    /** 已导入语言包：code -> 显示名。 */
    val packs = mutableStateOf<Map<String, String>>(emptyMap())
    private var custom: Map<String, String> = emptyMap()
    private var customTemplates: List<TemplateEntry> = emptyList()
    private var inited = false

    fun init(context: Context) {
        if (inited) return
        inited = true
        val prefs = context.getSharedPreferences("i18n", Context.MODE_PRIVATE)
        packs.value = listPacks(context)
        val saved = prefs.getString("lang", "zh") ?: "zh"
        code.value = saved
        if (saved != "zh" && saved != "en") {
            custom = loadPack(context, saved) ?: emptyMap()
            customTemplates = compileTemplates(custom)
            if (custom.isEmpty()) code.value = "zh"
        }
    }

    fun set(context: Context, newCode: String) {
        if (newCode != "zh" && newCode != "en") {
            custom = loadPack(context, newCode) ?: emptyMap()
            customTemplates = compileTemplates(custom)
            if (custom.isEmpty()) return
        }
        code.value = newCode
        context.getSharedPreferences("i18n", Context.MODE_PRIVATE)
            .edit().putString("lang", newCode).apply()
    }

    private fun packDir(context: Context) =
        File(context.filesDir, "langpacks").apply { mkdirs() }

    private fun listPacks(context: Context): Map<String, String> {
        val out = linkedMapOf<String, String>()
        packDir(context).listFiles { f -> f.name.endsWith(".json") }?.sortedBy { it.name }
            ?.forEach { f ->
                runCatching {
                    val o = JSONObject(f.readText())
                    out[o.getString("code")] = o.optString("name", o.getString("code"))
                }
            }
        return out
    }

    private fun loadPack(context: Context, packCode: String): Map<String, String>? {
        val f = File(packDir(context), "$packCode.json")
        if (!f.exists()) return null
        return runCatching {
            val strings = JSONObject(f.readText()).getJSONObject("strings")
            buildMap { strings.keys().forEach { k -> put(k, strings.getString(k)) } }
        }.getOrNull()
    }

    /**
     * 导入语言包（语言设置内独立导入）：JSON 形如
     * {"type":"language","code":"ja","name":"日本語","strings":{"对话":"会話",…}}
     * 返回显示名；格式不对返回 null，不动现有语言。
     */
    fun importPack(context: Context, text: String): String? {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (o.optString("type") != "language") return null
        val packCode = o.optString("code").trim()
        if (!packCode.matches(Regex("[A-Za-z0-9_-]{2,16}"))) return null
        val strings = o.optJSONObject("strings") ?: return null
        if (strings.length() == 0) return null
        val name = o.optString("name", packCode)
        File(packDir(context), "$packCode.json").writeText(o.toString())
        packs.value = listPacks(context)
        return name
    }

    internal fun setCustomPackForTest(packCode: String, strings: Map<String,String>) {
        custom = strings; customTemplates = compileTemplates(strings); code.value = packCode
    }
    fun translate(source: String): String {
        val current = code.value
        if (current == "zh") return source
        // 翻译是锦上添花，绝不能拖死界面：模板编译/匹配出任何异常
        // 都回退中文原文（0.3.0 模板正则在安卓 ICU 不合法曾致启动闪退）。
        return runCatching {
            when (current) {
                "en" -> lookupStrings(EN_STRINGS, EN_TEMPLATES, source) ?: source
                // 语言包缺词回退中文原文（与文档承诺一致），不回退英文。
                else -> lookupStrings(custom, customTemplates, source) ?: source
            }
        }.getOrDefault(source)
    }
}

/** 一条模板词条：键含 {0} 占位，编译成整句匹配的正则。 */
internal class TemplateEntry(
    val anchor: String,
    val literalLength: Int,
    val regex: Regex,
    val placeholders: List<Int>,
    val value: String,
)

// 注意（0.3.1 闪退根因）：安卓 ICU 正则不接受未转义的 }（JVM 接受，
// 单测不复现），\{(\d+)} 在真机抛 PatternSyntaxException。这两个正则
// 原是顶层 val，类初始化时就编译，首次 t() 即崩、应用直接打不开。
// 改为转义 \}，并 lazy 延迟编译：中文模式根本不碰模板正则；
// 即便以后再写错，也只影响英文模板翻译，不拖死启动（translate 有兜底）。
private val PLACEHOLDER: Regex by lazy { Regex("""\{(\d+)\}""") }
private val VALUE_PLACEHOLDER: Regex by lazy { Regex("""\{(\d+)([\^op]?)\}""") }

/** 内置英文模板词条，首次用到时编译一次。 */
internal val EN_TEMPLATES: List<TemplateEntry> by lazy { compileTemplates(EN_STRINGS) }

internal fun compileTemplates(table: Map<String, String>): List<TemplateEntry> =
    table.entries
        .filter { PLACEHOLDER.containsMatchIn(it.key) }
        .mapNotNull { (key, value) ->
            val matches = PLACEHOLDER.findAll(key).toList()
            val placeholders = matches.map { it.groupValues[1].toInt() }
            val literals = mutableListOf<String>()
            var cursor = 0
            for (match in matches) {
                literals += key.substring(cursor, match.range.first)
                cursor = match.range.last + 1
            }
            literals += key.substring(cursor)
            val anchor = literals.maxByOrNull { it.length }.orEmpty()
            if (anchor.isEmpty()) return@mapNotNull null
            val pattern = buildString {
                literals.forEachIndexed { index, literal ->
                    append(Regex.escape(literal))
                    if (index < placeholders.size) append("(.+?)")
                }
            }
            // 单条模板在安卓 ICU 编译失败只丢这一条，不拖死整表/启动。
            runCatching {
                TemplateEntry(
                    anchor = anchor,
                    literalLength = literals.sumOf { it.length },
                    regex = Regex(pattern, RegexOption.DOT_MATCHES_ALL),
                    placeholders = placeholders,
                    value = value,
                )
            }.getOrNull()
        }
        // 字面部分越长越具体；一样长时占位越少越具体。
        .sortedWith(
            compareByDescending<TemplateEntry> { it.literalLength }
                .thenBy { it.placeholders.size }
        )

private fun String.hasCjk(): Boolean = any { it in '一'..'鿿' }

private fun String.cjkCount(): Int = count { it in '一'..'鿿' }

/**
 * 查词条：精确 → 模板整句 → 分隔符逐段。查不到返回 null，调用方回退原文。
 * 后端固定文案里偶有成串空格，先按原文查，查不到再把空白归一后重试。
 */
internal fun lookupStrings(
    table: Map<String, String>,
    templates: List<TemplateEntry>,
    source: String,
    depth: Int = 0,
): String? {
    table[source]?.let { return it }
    if (depth > 3 || source.length > 2000) return null
    // 模板与逐段都试，选中文残留最少的：避免长模板误配
    // （如「每年 3月5日」被日期模板吃掉）或整句模板盖过逐段翻译。
    val candidates = lookupTemplates(table, templates, source, depth) +
        listOfNotNull(lookupSegments(table, templates, source, depth))
    candidates.minByOrNull { it.cjkCount() }?.let { return it }
    if (depth == 0) {
        val normalized = source.replace(Regex("""\s+"""), " ").trim()
            .replace(Regex("""\s+([，。；：、])"""), "$1")
            .replace(Regex("""([，。；：、])\s+"""), "$1")
        if (normalized != source) {
            return lookupStrings(table, templates, normalized, depth + 1)
        }
    }
    return null
}

private fun lookupTemplates(
    table: Map<String, String>,
    templates: List<TemplateEntry>,
    source: String,
    depth: Int,
): List<String> {
    if (!source.hasCjk()) return emptyList()
    val out = mutableListOf<String>()
    for (template in templates) {
        if (!source.contains(template.anchor)) continue
        val match = template.regex.matchEntire(source) ?: continue
        val captures = template.placeholders.mapIndexed { index, placeholder ->
            placeholder to match.groupValues[index + 1]
        }.toMap()
        out += VALUE_PLACEHOLDER.replace(template.value) { hit ->
            val capture = captures[hit.groupValues[1].toInt()].orEmpty()
            fillCapture(table, templates, capture, hit.groupValues[2], depth)
        }
        // 已有零中文残留的译法就不必再试后面的模板。
        if (out.last().cjkCount() == 0) break
    }
    return out
}

/** 回填捕获片段：代词按形式变格，其余再查词条，查不到原样。 */
private fun fillCapture(
    table: Map<String, String>,
    templates: List<TemplateEntry>,
    capture: String,
    form: String,
    depth: Int,
): String {
    // 代词变格是英文口径；语言包自己给了代词词条就用语言包的。
    if (capture == "她" || capture == "他") {
        table[capture]?.takeIf { it != "She" && it != "He" }?.let { return it }
    }
    return when (capture) {
        "她" -> when (form) {
            "^" -> "She"
            "o", "p" -> "her"
            else -> "she"
        }
        "他" -> when (form) {
            "^" -> "He"
            "o" -> "him"
            "p" -> "his"
            else -> "he"
        }
        "TA" -> if (form == "p") "TA's" else "TA"
        else -> lookupStrings(table, templates, capture, depth + 1) ?: capture
    }
}

/** 「 · 」「 + 」「、」拼起来的固定短语串逐段翻译再拼回。 */
private fun lookupSegments(
    table: Map<String, String>,
    templates: List<TemplateEntry>,
    source: String,
    depth: Int,
): String? {
    val separators = listOf(" · " to " · ", " + " to " + ", "、" to ", ")
    for ((separator, joined) in separators) {
        if (!source.contains(separator)) continue
        val parts = source.split(separator)
        if (parts.size !in 2..12) continue
        val translated = parts.map { lookupStrings(table, templates, it, depth + 1) }
        if (translated.all { it == null }) continue
        // 「 · 」状态行允许只翻固定段（关系名可能是用户自填）；
        // 其余分隔要求含中文的段全翻掉，避免把用户列表翻一半。
        val covered = parts.zip(translated).all { (part, hit) ->
            hit != null || !part.hasCjk()
        }
        if (separator != " · " && !covered) continue
        return parts.zip(translated)
            .joinToString(joined) { (part, hit) -> hit ?: part }
    }
    return null
}

/** 界面文案翻译：中文原文进、当前语言出，缺词回退中文。 */
fun t(source: String): String = LangStore.translate(source)

/** 语言区（0.2.5）：中文/英文内置，其他语言导入语言包（语言设置内独立导入）。 */
@Composable
fun LanguagePanel(showMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current = LangStore.code.value
    val packs = LangStore.packs.value
    val picker = rememberSafeFilePicker(showMessage) { uri ->
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
                }.getOrNull()
            }
            val name = text?.let { LangStore.importPack(context, it) }
            if (name != null) {
                showMessage(t("语言包导入好了，在上面选它就能切换。"))
            } else {
                showMessage(t("这不是语言包文件。语言包是 JSON，带 type: language 和词条表。"))
            }
        }
    }
    Column(Modifier.padding(vertical = 6.dp)) {
        Text(
            t("只换界面语言，TA 说话的语言跟角色设定走。没译到的地方先显示中文。"),
            style = MaterialTheme.typography.bodySmall, color = Palette.Muted,
        )
        Spacer(Modifier.height(10.dp))
        ChoiceChips(
            options = listOf("中文", "English") + packs.values.toList(),
            selected = when (current) {
                "zh" -> "中文"
                "en" -> "English"
                else -> packs[current] ?: "中文"
            },
        ) { picked ->
            when (picked) {
                "中文" -> LangStore.set(context, "zh")
                "English" -> LangStore.set(context, "en")
                else -> packs.entries.firstOrNull { it.value == picked }
                    ?.let { LangStore.set(context, it.key) }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            t("＋ 导入语言包"),
            color = Palette.Accent, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clickable { picker() }.padding(vertical = 6.dp),
        )
    }
}
