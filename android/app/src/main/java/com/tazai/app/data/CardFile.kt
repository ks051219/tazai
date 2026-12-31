package com.tazai.app.data

import android.util.Base64
import org.json.JSONObject

/** 酒馆角色卡文件解析：JSON 直读；PNG 读 tEXt/iTXt 的 chara 块（base64 JSON）。 */
object CardFile {

    fun parse(bytes: ByteArray): JSONObject {
        if (bytes.isEmpty()) {
            throw IllegalArgumentException("这个文件是空的，请重新选一张角色卡。")
        }
        // 先判 PNG 头再决定怎么读：大图绝不先整文件转字符串（费内存、易闪退）。
        if (isPng(bytes)) {
            // V2 用 chara 块，V3 用 ccv3 块，两个都认。
            val encoded = readPngTextChunk(bytes, "chara")
                ?: readPngTextChunk(bytes, "ccv3")
                ?: throw IllegalArgumentException(
                    "这张 PNG 里没有角色卡数据，可能只是普通图片。请选酒馆导出的角色卡 PNG 或 JSON。"
                )
            val decoded = runCatching {
                Base64.decode(encoded, Base64.DEFAULT)
            }.getOrNull() ?: throw IllegalArgumentException(
                "这张角色卡的数据读不出来，可能文件损坏了。换一张再试。"
            )
            return parseJsonObject(decoded.toString(Charsets.UTF_8))
        }
        return parseJsonObject(bytes.toString(Charsets.UTF_8))
    }

    private fun parseJsonObject(raw: String): JSONObject {
        // 去掉 BOM 和首尾空白；不是对象形状就给中文提示，不抛原始解析异常。
        val text = raw.trim().trimStart('\uFEFF').trim()
        if (!text.startsWith("{")) {
            throw IllegalArgumentException("认不出这个文件，请选酒馆角色卡 JSON 或 PNG。")
        }
        return runCatching { JSONObject(text) }.getOrElse {
            throw IllegalArgumentException("这个文件不是完整的角色卡 JSON，可能损坏了。换一张再试。")
        }
    }

    /** 预览名：V2/V3 在 data.name，V1 扁平 name。字段形状再怪也不崩。 */
    fun previewName(card: JSONObject): String = runCatching {
        card.optJSONObject("data")?.optSafeText("name").orEmpty().trim()
            .ifBlank { card.optSafeText("name").trim() }
            .ifBlank { card.optJSONObject("data")?.optSafeText("char_name").orEmpty().trim() }
            .ifBlank { card.optSafeText("char_name").trim() }
            .ifBlank { "未命名角色" }
            .take(40)
    }.getOrDefault("未命名角色")

    /** 预览摘要：description 优先，退到 summary/personality；压掉换行和宏标记。 */
    fun previewSummary(card: JSONObject): String = runCatching {
        val data = card.optJSONObject("data") ?: card
        val raw = data.optSafeText("description")
            .ifBlank { data.optSafeText("summary") }
            .ifBlank { data.optSafeText("personality") }
            .ifBlank { card.optSafeText("description") }
        // 预览简介同样跳过【外貌】等标题，只显示第一句正文。
        cleanCharacterSummary(raw)
    }.getOrDefault("")

    /**
     * 卡里明写的性别（0.1.18）：只认显式字段（gender/sex，含
     * extensions 里）与设定里「性别：女」这类明写，不从代词猜；
     * 判不出返回 ""，导入页弹确认让用户选，绝不默认女。
     * 后端预览若也判了性别，以后端为准、这里只作前端兜底。
     */
    fun detectGender(card: JSONObject): String = runCatching {
        val data = card.optJSONObject("data") ?: card
        val candidates = listOf(
            data.optSafeText("gender"), data.optSafeText("sex"),
            card.optSafeText("gender"), card.optSafeText("sex"),
            data.optJSONObject("extensions")?.optSafeText("gender").orEmpty(),
            card.optJSONObject("extensions")?.optSafeText("gender").orEmpty(),
        )
        for (raw in candidates) {
            val g = normalizeGender(raw)
            if (g.isNotEmpty()) return@runCatching g
        }
        val text = data.optSafeText("description")
            .ifBlank { data.optSafeText("personality") }
        val match = Regex(
            // (?::|：) 不能写 [:：]：安卓 ICU 把 [: 当 POSIX 类会抛错。
            "(?:性别|gender|sex)\\s*(?::|：)\\s*([A-Za-z\\u4e00-\\u9fa5]{1,12})",
            RegexOption.IGNORE_CASE,
        ).find(text)
        normalizeGender(match?.groupValues?.getOrNull(1).orEmpty())
    }.getOrDefault("")

    private fun isPng(b: ByteArray): Boolean =
        b.size > 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() &&
            b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()

    private fun readPngTextChunk(b: ByteArray, keyword: String): String? {
        var pos = 8
        while (pos + 8 <= b.size) {
            val length = readInt(b, pos)
            if (length < 0 || pos + 12 + length > b.size) return null
            val type = b.copyOfRange(pos + 4, pos + 8).toString(Charsets.US_ASCII)
            val dataStart = pos + 8
            if (type == "tEXt" || type == "iTXt") {
                val data = b.copyOfRange(dataStart, dataStart + length)
                val nul = data.indexOf(0)
                if (nul > 0) {
                    val key = data.copyOfRange(0, nul).toString(Charsets.US_ASCII)
                    if (key == keyword) {
                        return if (type == "tEXt") {
                            data.copyOfRange(nul + 1, data.size).toString(Charsets.UTF_8).trim()
                        } else {
                            parseITxt(data, nul)
                        }
                    }
                }
            }
            if (type == "IEND") break
            pos += 12 + length
        }
        return null
    }

    /** iTXt: keyword\0 compressionFlag compressionMethod language\0 translated\0 text */
    private fun parseITxt(data: ByteArray, keywordEnd: Int): String? {
        var p = keywordEnd + 1
        if (p + 2 > data.size) return null
        val compressed = data[p].toInt() != 0
        p += 2
        // language tag
        while (p < data.size && data[p].toInt() != 0) p++
        p++
        // translated keyword
        while (p < data.size && data[p].toInt() != 0) p++
        p++
        if (p >= data.size || compressed) return null
        return data.copyOfRange(p, data.size).toString(Charsets.UTF_8).trim()
    }

    private fun readInt(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)
}
