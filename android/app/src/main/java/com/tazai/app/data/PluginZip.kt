package com.tazai.app.data

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * 插件 zip 容器（0.1.9）：根目录 plugin.json + 附件目录（图片）。
 * 安卓端流式解包并限流防压缩炸弹，不信 zip 声明大小，逐字节计数：
 * 文件数 ≤200、总解压 ≤32MB、单文件 ≤8MB；路径穿越拒绝；
 * 附件只收图片，其余文件忽略并计数提示。后端会再校验一遍。
 */
object PluginZip {
    const val MAX_FILES = 200
    const val MAX_TOTAL_BYTES = 32L * 1024 * 1024
    const val MAX_FILE_BYTES = 8L * 1024 * 1024
    const val MAX_PLUGIN_JSON_BYTES = 16L * 1024 * 1024

    private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp", "gif")

    data class Attachment(val path: String, val data: ByteArray)

    data class Result(
        val pluginJson: String,
        val attachments: List<Attachment>,
        val ignoredCount: Int,
    ) {
        val totalBytes: Long get() = attachments.sumOf { it.data.size.toLong() }

        /** 转成后端 attachments 数组（path + data_base64）。 */
        fun attachmentsJson(): JSONArray {
            val arr = JSONArray()
            for (a in attachments) {
                arr.put(
                    JSONObject()
                        .put("path", a.path)
                        .put("data_base64", Base64.encodeToString(a.data, Base64.NO_WRAP))
                )
            }
            return arr
        }
    }

    /** 附件路径校验：拒绝绝对路径、盘符、.. 穿越；归一化 ./ 与空段。 */
    fun normalizeAttachmentPath(raw: String): String? {
        val replaced = raw.replace('\\', '/').trim()
        if (replaced.isEmpty() || replaced.startsWith("/") || replaced.contains(':')) return null
        val parts = replaced.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        val path = parts.joinToString("/")
        if (path.length > 200) return null
        val ext = path.substringAfterLast('.', "").lowercase()
        if (ext !in IMAGE_EXTS) return null
        return path
    }

    fun isZipMagic(head: ByteArray): Boolean =
        head.size >= 4 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() &&
            head[2].toInt() == 3 && head[3].toInt() == 4

    /**
     * 流式读 zip。失败抛 IllegalArgumentException（中文原因，直接给用户看）。
     */
    fun read(input: InputStream): Result {
        var pluginJson: String? = null
        val attachments = mutableListOf<Attachment>()
        val seenPaths = mutableSetOf<String>()
        var fileCount = 0
        var totalBytes = 0L
        var ignored = 0
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                fileCount++
                if (fileCount > MAX_FILES) {
                    throw IllegalArgumentException("这个 zip 里文件太多（超过 $MAX_FILES 个），已拒绝导入。")
                }
                val name = entry.name.replace('\\', '/').trim()
                val normalizedName = name.split('/')
                    .filter { it.isNotEmpty() && it != "." }.joinToString("/")
                val isPluginJson = normalizedName == "plugin.json"
                val attachmentPath = if (isPluginJson) null else normalizeAttachmentPath(name)
                // 不收的文件也必须把流读完并计数，防压缩炸弹绕过限额。
                val cap = when {
                    isPluginJson -> MAX_PLUGIN_JSON_BYTES
                    attachmentPath != null -> MAX_FILE_BYTES
                    else -> MAX_FILE_BYTES
                }
                val bytes = readEntry(zip, cap) { chunk ->
                    totalBytes += chunk
                    if (totalBytes > MAX_TOTAL_BYTES) {
                        throw IllegalArgumentException("这个 zip 解开后太大了（超过 32MB），已拒绝导入。")
                    }
                }
                when {
                    isPluginJson -> {
                        if (pluginJson != null) {
                            throw IllegalArgumentException("这个 zip 里有多个 plugin.json，已拒绝导入。")
                        }
                        pluginJson = bytes.toString(Charsets.UTF_8)
                    }
                    attachmentPath != null -> {
                        if (!seenPaths.add(attachmentPath)) {
                            throw IllegalArgumentException("这个 zip 里有重名的附件「$attachmentPath」，已拒绝导入。")
                        }
                        attachments += Attachment(attachmentPath, bytes)
                    }
                    else -> ignored++
                }
                zip.closeEntry()
            }
        }
        val json = pluginJson
            ?: throw IllegalArgumentException("这个 zip 根目录没有 plugin.json，不是插件包。")
        if (json.isBlank()) {
            throw IllegalArgumentException("这个 zip 里的 plugin.json 是空的，已拒绝导入。")
        }
        return Result(json, attachments, ignored)
    }

    private fun readEntry(
        zip: ZipInputStream,
        cap: Long,
        onChunk: (Int) -> Unit,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var size = 0L
        while (true) {
            val n = zip.read(buf)
            if (n <= 0) break
            size += n
            onChunk(n)
            if (size > cap) {
                throw IllegalArgumentException(
                    "这个 zip 里有单个文件太大了（超过 ${cap / 1024 / 1024}MB），已拒绝导入。"
                )
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
