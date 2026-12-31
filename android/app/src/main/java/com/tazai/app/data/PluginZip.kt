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
 * 附件收图片，其余文件忽略并计数提示。后端会再校验一遍。
 *
 * 0.2.0 混合格式：内容可以是 Markdown 文档，manifest 仍是 JSON
 * （plugin.json，或无 checksums 时的 manifest.json）。zip 里的
 * .md/.markdown 文件收集后以 markdown_files 文本数组
 * （[{path, content}]，后端契约）送后端，不进 attachments
 * （那是图片的 base64 通道）；条目数以后端预览为准；不再把
 * MD 报成「已忽略」。后端只认 .md 路径，.markdown 在收集时
 * 归一成 .md（manifest 引用与 checksums 也须用 .md 路径）。
 */
object PluginZip {
    const val MAX_FILES = 200
    const val MAX_TOTAL_BYTES = 32L * 1024 * 1024
    const val MAX_FILE_BYTES = 8L * 1024 * 1024
    const val MAX_PLUGIN_JSON_BYTES = 16L * 1024 * 1024
    // 与后端 markdown_files 上限对齐（plugins.rs MAX_MARKDOWN_*）：
    // 前端先拦，免得整包送到后端才被拒。
    const val MAX_MARKDOWN_FILES = 50
    const val MAX_MARKDOWN_FILE_BYTES = 1024L * 1024
    const val MAX_MARKDOWN_TOTAL_BYTES = 4L * 1024 * 1024

    private val IMAGE_EXTS = setOf("png", "jpg", "jpeg", "webp", "gif")
    private val MARKDOWN_EXTS = setOf("md", "markdown")

    data class Attachment(val path: String, val data: ByteArray)

    data class Result(
        val pluginJson: String,
        val attachments: List<Attachment>,
        val ignoredCount: Int,
        // 0.2.0：zip 里的 Markdown 内容文件（随 markdown_files 送后端）。
        val markdownFiles: List<Attachment> = emptyList(),
    ) {
        val totalBytes: Long get() = attachments.sumOf { it.data.size.toLong() }
        val markdownCount: Int get() = markdownFiles.size

        /** 转成后端 attachments 数组（path + data_base64，只放图片）。 */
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

        /** 转成后端 markdown_files 数组（path + content 文本）。 */
        fun markdownFilesJson(): JSONArray = PluginZip.markdownFilesJson(markdownFiles)
    }

    /**
     * MD 文件转后端 markdown_files 数组：[{path, content}]，content
     * 是 UTF-8 原文（不 base64）。非法 UTF-8 直接拒绝——静默替换
     * 字符会让内容走样、角色包指纹也对不上，不如明说。
     */
    fun markdownFilesJson(files: List<Attachment>): JSONArray {
        val arr = JSONArray()
        for (f in files) {
            val content = try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(f.data)).toString()
            } catch (e: java.nio.charset.CharacterCodingException) {
                throw IllegalArgumentException(
                    "这个包里的 Markdown 文件「${f.path}」不是 UTF-8 文本，已拒绝导入。"
                )
            }
            arr.put(JSONObject().put("path", f.path).put("content", content))
        }
        return arr
    }

    /** MD 数量/合计大小与后端上限对齐，超限整包拒绝。 */
    private fun checkMarkdownLimits(files: List<Attachment>) {
        if (files.size > MAX_MARKDOWN_FILES) {
            throw IllegalArgumentException(
                "这个包里 Markdown 文件太多（超过 $MAX_MARKDOWN_FILES 个），已拒绝导入。"
            )
        }
        if (files.sumOf { it.data.size.toLong() } > MAX_MARKDOWN_TOTAL_BYTES) {
            throw IllegalArgumentException(
                "这个包里 Markdown 文件合计太大了（超过 4MB），已拒绝导入。"
            )
        }
    }

    /** 附件路径校验：拒绝绝对路径、盘符、.. 穿越；归一化 ./ 与空段。 */
    fun normalizeAttachmentPath(raw: String): String? =
        normalizePathWithExts(raw, IMAGE_EXTS)

    /**
     * Markdown 内容文件路径校验（0.2.0）：同附件的安全规则。
     * 后端 markdown_files 只认 .md 结尾，.markdown 归一成 .md
     * 再送（否则整包被后端拒）；.MD 大小写后端认，原样保留，
     * 免得和 manifest 引用/checksums 的路径对不上。
     */
    fun normalizeMarkdownPath(raw: String): String? {
        val path = normalizePathWithExts(raw, MARKDOWN_EXTS) ?: return null
        return if (path.lowercase().endsWith(".markdown")) {
            path.dropLast(".markdown".length) + ".md"
        } else {
            path
        }
    }

    private fun normalizePathWithExts(raw: String, exts: Set<String>): String? {
        val replaced = raw.replace('\\', '/').trim()
        if (replaced.isEmpty() || replaced.startsWith("/") || replaced.contains(':')) return null
        val parts = replaced.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        val path = parts.joinToString("/")
        if (path.length > 200) return null
        val ext = path.substringAfterLast('.', "").lowercase()
        if (ext !in exts) return null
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
        var manifestJson: String? = null
        val attachments = mutableListOf<Attachment>()
        val markdownFiles = mutableListOf<Attachment>()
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
                val isManifestJson = normalizedName == "manifest.json"
                val attachmentPath = if (isPluginJson || isManifestJson) {
                    null
                } else {
                    normalizeAttachmentPath(name)
                }
                val markdownPath = if (isPluginJson || isManifestJson ||
                    attachmentPath != null
                ) {
                    null
                } else {
                    normalizeMarkdownPath(name)
                }
                // 不收的文件也必须把流读完并计数，防压缩炸弹绕过限额。
                val cap = when {
                    isPluginJson || isManifestJson -> MAX_PLUGIN_JSON_BYTES
                    markdownPath != null -> MAX_MARKDOWN_FILE_BYTES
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
                    isManifestJson -> {
                        if (manifestJson != null) {
                            throw IllegalArgumentException("这个 zip 里有多个 manifest.json，已拒绝导入。")
                        }
                        manifestJson = bytes.toString(Charsets.UTF_8)
                    }
                    attachmentPath != null -> {
                        if (!seenPaths.add(attachmentPath)) {
                            throw IllegalArgumentException("这个 zip 里有重名的附件「$attachmentPath」，已拒绝导入。")
                        }
                        attachments += Attachment(attachmentPath, bytes)
                    }
                    markdownPath != null -> {
                        if (!seenPaths.add(markdownPath)) {
                            throw IllegalArgumentException("这个 zip 里有重名的 Markdown 文件「$markdownPath」，已拒绝导入。")
                        }
                        markdownFiles += Attachment(markdownPath, bytes)
                    }
                    else -> ignored++
                }
                zip.closeEntry()
            }
        }
        if (pluginJson != null && manifestJson != null) {
            throw IllegalArgumentException(
                "这个 zip 里 plugin.json 和 manifest.json 都有，分不清哪个是包说明，已拒绝导入。"
            )
        }
        val json = pluginJson ?: manifestJson
            ?: throw IllegalArgumentException(
                "这个 zip 根目录没有 plugin.json 或 manifest.json，不是扩展包。" +
                    "Markdown 内容包也要带 JSON 的包说明一起打包。"
            )
        if (json.isBlank()) {
            throw IllegalArgumentException("这个 zip 里的包说明是空的，已拒绝导入。")
        }
        checkMarkdownLimits(markdownFiles)
        return Result(json, attachments, ignored, markdownFiles)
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

    /**
     * 角色扩展包（0.1.10）：manifest.json + checksums.json + 可选头像。
     * 0.2.0 起可带 Markdown 内容文件（manifest 顶层 markdown 引用、
     * checksums 覆盖其指纹，后端复算），随 markdown_files 文本数组
     * 送预览/入住；没带 MD 的旧包请求体不变。
     */
    data class CharacterResult(
        val manifestRaw: String,
        val checksumsJson: String,
        val avatarBase64: String?,
        val markdownFiles: List<Attachment> = emptyList(),
    ) {
        val markdownCount: Int get() = markdownFiles.size

        fun bodyJson(): JSONObject {
            val body = JSONObject()
                .put("manifest_raw", manifestRaw)
                .put("checksums", JSONObject(checksumsJson))
            if (avatarBase64 != null) body.put("avatar_base64", avatarBase64)
            if (markdownFiles.isNotEmpty()) {
                body.put("markdown_files", PluginZip.markdownFilesJson(markdownFiles))
            }
            return body
        }
    }

    /** zip 里是否有某个根目录文件。 */
    fun hasRootEntry(bytes: ByteArray, fileName: String): Boolean {
        ZipInputStream(java.io.ByteArrayInputStream(bytes).buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: return false
                val name = entry.name.replace('\\', '/').trim()
                    .split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
                if (name == fileName) return true
            }
        }
    }

    /** zip 里是否有 manifest.json。 */
    fun hasManifest(bytes: ByteArray): Boolean = hasRootEntry(bytes, "manifest.json")

    /**
     * 是否角色扩展包：manifest.json + checksums.json 都在才算。
     * 0.2.0 起内容包也可用 manifest.json（配 Markdown 内容），
     * 没有 checksums 的不走角色入住的严格解包。
     */
    fun hasCharacterPack(bytes: ByteArray): Boolean =
        hasManifest(bytes) && hasRootEntry(bytes, "checksums.json")

    /**
     * 读角色扩展 zip：非 MD 文件 ≤10 个、MD 文件 ≤50 个（与后端
     * markdown_files 上限对齐）、解压总 ≤25MB、头像 ≤2MB、单个
     * MD ≤1MB，路径穿越整包拒绝；指纹由后端复算，这里只负责
     * 安全解包。0.2.0：.md/.markdown 是合法内容文件，收集后随
     * markdown_files 送后端，不再按「不认识的文件」拒绝；其余
     * 不认识的文件仍整包拒绝（严格解包不变）。
     */
    fun readCharacter(input: InputStream): CharacterResult {
        var manifest: String? = null
        var checksums: String? = null
        var avatar: ByteArray? = null
        val markdownFiles = mutableListOf<Attachment>()
        val seenMarkdownPaths = mutableSetOf<String>()
        var fileCount = 0
        var totalBytes = 0L
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val rawName = entry.name
                if (rawName.contains('\\') || rawName.startsWith("/") ||
                    rawName.split('/').any { it == ".." }
                ) {
                    throw IllegalArgumentException("这个角色包路径不安全，已拒绝导入。")
                }
                val name = rawName.trim().split('/')
                    .filter { it.isNotEmpty() && it != "." }.joinToString("/")
                val markdownPath = normalizeMarkdownPath(name)
                if (markdownPath != null) {
                    if (markdownFiles.size >= MAX_MARKDOWN_FILES) {
                        throw IllegalArgumentException(
                            "这个角色包里 Markdown 文件太多（超过 $MAX_MARKDOWN_FILES 个），已拒绝导入。"
                        )
                    }
                } else {
                    fileCount++
                    if (fileCount > 10) {
                        throw IllegalArgumentException("这个角色包里文件太多（超过 10 个），已拒绝导入。")
                    }
                }
                val cap = when {
                    name == "avatar.png" || name == "avatar.jpg" || name == "avatar.jpeg" ->
                        2L * 1024 * 1024
                    markdownPath != null -> MAX_MARKDOWN_FILE_BYTES
                    else -> 20L * 1024 * 1024
                }
                val bytes = readEntry(zip, cap) { chunk ->
                    totalBytes += chunk
                    if (totalBytes > 25L * 1024 * 1024) {
                        throw IllegalArgumentException("这个角色包太大了（超过 25MB），已拒绝导入。")
                    }
                }
                when {
                    name == "manifest.json" -> manifest = bytes.toString(Charsets.UTF_8)
                    name == "checksums.json" -> checksums = bytes.toString(Charsets.UTF_8)
                    name == "avatar.png" || name == "avatar.jpg" ||
                        name == "avatar.jpeg" -> avatar = bytes
                    name == "original_card.json" -> Unit // 原卡只作留存，不送后端生效
                    markdownPath != null -> {
                        if (!seenMarkdownPaths.add(markdownPath)) {
                            throw IllegalArgumentException(
                                "这个角色包里有重名的 Markdown 文件「$markdownPath」，已拒绝导入。"
                            )
                        }
                        markdownFiles += Attachment(markdownPath, bytes)
                    }
                    else -> throw IllegalArgumentException(
                        "这个角色包里有不认识的文件「$name」，已拒绝导入。"
                    )
                }
                zip.closeEntry()
            }
        }
        checkMarkdownLimits(markdownFiles)
        val m = manifest
            ?: throw IllegalArgumentException("这个 zip 根目录没有 manifest.json，不是角色扩展包。")
        val c = checksums
            ?: throw IllegalArgumentException("这个角色包缺少校验文件 checksums.json，已拒绝导入。")
        return CharacterResult(
            manifestRaw = m,
            checksumsJson = c,
            avatarBase64 = avatar?.let { java.util.Base64.getEncoder().encodeToString(it) },
            markdownFiles = markdownFiles,
        )
    }
}
