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
 * 界面语言（0.2.5）：中文与英文内置，其他语言走功能扩展语言包导入。
 * 词条表以中文原文为键；查不到就回退中文原文，绝不显示空白或键名。
 * 只翻界面文案，TA 的回复语言跟角色设定走，不跟界面。
 */
object LangStore {
    /** 当前语言代码："zh" / "en" / 语言包 code。读它即订阅重组。 */
    val code = mutableStateOf("zh")
    /** 已导入语言包：code -> 显示名。 */
    val packs = mutableStateOf<Map<String, String>>(emptyMap())
    private var custom: Map<String, String> = emptyMap()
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
            if (custom.isEmpty()) code.value = "zh"
        }
    }

    fun set(context: Context, newCode: String) {
        if (newCode != "zh" && newCode != "en") {
            custom = loadPack(context, newCode) ?: emptyMap()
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
     * 导入语言包（功能扩展）：JSON 形如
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

    fun translate(source: String): String = when (code.value) {
        "zh" -> source
        "en" -> EN_STRINGS[source] ?: source
        else -> custom[source] ?: EN_STRINGS[source] ?: source
    }
}

/** 界面文案翻译：中文原文进、当前语言出，缺词回退中文。 */
fun t(source: String): String = LangStore.translate(source)

/** 语言区（0.2.5）：中文/英文内置，其他语言导入语言包（功能扩展）。 */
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
