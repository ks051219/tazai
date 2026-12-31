package com.tazai.app.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import kotlin.math.roundToLong

/** 一个可下载的新版本（来自 GitHub Release 的 APK 资产）。 */
data class UpdateInfo(
    val versionName: String,
    val downloadUrl: String,
    val assetName: String,
    val sizeBytes: Long,
    val notes: String,
)

/** releases.atom 里的一条发布记录。 */
data class ReleaseEntry(
    val tag: String,
    val title: String,
    val versionName: String,
    val notes: String,
)

/**
 * 应用内升级：不走 GitHub REST API（未登录按 IP 限流，共享出口很容易 403），
 * 改读公开的 releases.atom 找最新版，再读 expanded_assets 页面解析真实 APK 直链；
 * 资产页解析不到时，按现有命名规则拼 releases/download 直链兜底。
 * 请求带明确 UA；启动检查用 6 小时缓存 + ETag 条件请求，手动检查强制刷新。
 * 下载到缓存目录后经 FileProvider 调系统安装器覆盖安装。
 */
object AppUpdate {
    private const val REPO_WEB_URL = "https://github.com/ks051219/tazai"
    private const val RELEASES_ATOM_URL = "$REPO_WEB_URL/releases.atom"
    private const val CACHE_PREFS = "app_update_cache"
    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1000L

    fun currentVersionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull().orEmpty().ifBlank { "0.0.0" }

    private fun userAgent(context: Context): String =
        "TAzai-Android/${currentVersionName(context)} (+$REPO_WEB_URL)"

    /**
     * 版本号比较：先比基础版（0.1.5），再比 -plugin.N 后缀序号；
     * 同基础版下正式版高于测试版（0.1.5 > 0.1.5-plugin.9），
     * 测试版之间按 N 递增（plugin.3 < plugin.4）。
     */
    fun compareVersions(a: String, b: String): Int {
        fun base(v: String) = v.substringBefore('-').split('.')
            .map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        fun pluginNo(v: String): Int? =
            Regex("""-plugin\.(\d+)""").find(v)?.groupValues?.get(1)?.toIntOrNull()
        val pa = base(a); val pb = base(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }; val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        val na = pluginNo(a); val nb = pluginNo(b)
        return when {
            na == null && nb == null -> 0
            na == null -> 1
            nb == null -> -1
            else -> na.compareTo(nb)
        }
    }

    /** 双通道：测试包（.test）只认 -plugin 测试版，正式包只认正式版，互不串。 */
    fun isTestChannel(packageName: String): Boolean = packageName.endsWith(".test")

    fun versionInChannel(versionName: String, testChannel: Boolean): Boolean =
        versionName.contains("-plugin") == testChannel

    /** 按通道过滤后取最新一条（entries 已按版本高到低排序）。 */
    fun latestInChannel(entries: List<ReleaseEntry>, testChannel: Boolean): ReleaseEntry? =
        entries.firstOrNull { versionInChannel(it.versionName, testChannel) }

    /**
     * Release 正文里给人看的更新说明：只留 CHANGELOG 段的人话条目
     * （修复/新增/改动等），剥离分支/提交/构建号/签名指纹/校验等技术行，
     * 以及标题行、下载安装套话。解析不到返回空，弹窗不显示、更新不受影响。
     *
     * 注意正文经 releases.atom 的 HTML 转纯文本后，列表的「- 」会消失
     * （<li>分支：main</li> →「分支：main」），所以技术行判定不能依赖
     * 行首横杠，要按去掉列表符号后的标签判定；同理人话条目里提到
     * 「作者签名」「覆盖安装」不能误杀，只认行首标签。
     */
    fun cleanReleaseNotes(notes: String): String {
        // 行首标签是这些词的整行都是构建元信息，不是给人看的更新内容。
        val techLabels = setOf(
            "分支", "提交", "提交号", "构建号", "构建", "签名指纹", "签名",
            "校验", "校验和", "版本", "版本号", "versioncode", "包名",
            "branch", "commit", "build", "build number", "sha", "sha-256",
            "sha256", "fingerprint", "checksum", "apk", "package",
            "applicationid", "full changelog", "下载地址", "下载链接", "完整更新日志",
        )
        // 人话条目标签：带这些标签的行即使提到 versionCode 也只摘掉技术词、保留整行。
        val humanLabels = setOf(
            "新增", "修复", "改动", "优化", "调整", "移除", "删除", "注意", "说明",
        )
        // 星号列表必须带空格（「* 条目」），否则「**Full Changelog**: …」
        // 这类加粗行会被误吞第一个星号、剩「*Full Changelog」躲过技术行判定。
        val bulletRegex = Regex("""^(?:[-•·]\s*|\*\s+)""")
        val headingRegex = Regex("""^#{1,6}\s*(.+)$""")
        val versionRegex = """v?\d+\.\d+\.\d+(?:-plugin\.\d+)?"""
        val versionHeadingRegex = Regex("""^$versionRegex\b.*""")
        val titleRegex = Regex("""^(《[^》]+》\s*)?$versionRegex\s*([（(·].*)?$""")
        val fingerprintRegex = Regex(
            """([0-9A-Fa-f]{2}:){15,}[0-9A-Fa-f]{2}|\b[0-9A-Fa-f]{40,64}\b""" +
                // 注意：不能写 [:：]——安卓 ICU 正则把 [: 当 POSIX 字符类
                // 解析会抛 PatternSyntaxException（0.2.3/0.2.6 检查更新闪退根因，
                // JVM 单测不复现）。半角/全角冒号一律写 (?::|：)。
                """|(?i)SHA-?256\s*(?::|：)?\s*[0-9A-Fa-f:]{16,}""",
        )
        val boilerplateRegex = Regex(
            """^(下载\s*APK|下载后|覆盖安装即可|若提示签名不一致|安装包\s*(?::|：))""",
        )

        fun stripMarkdown(text: String): String = text
            .replace(Regex("""\[([^\]]+)]\([^)]*\)"""), "$1")
            .replace("**", "")
            .replace("`", "")
            .trim()

        val kept = mutableListOf<String>()
        var inChangelog = false // 已进入显式 CHANGELOG / 版本号段
        var inTechSection = false // 正在「构建信息」之类技术段里，整段跳过
        for (rawLine in notes.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line == "---" || line == "***") continue

            val heading = headingRegex.matchEntire(line)?.groupValues?.get(1)
                ?.let { stripMarkdown(it) }
            if (heading != null) {
                when {
                    // 第二个版本段是旧版更新日志，整段不要，直接结束。
                    versionHeadingRegex.matches(heading) && (inChangelog || kept.isNotEmpty()) ->
                        return joinReleaseNotes(kept)
                    versionHeadingRegex.matches(heading) ||
                        heading in setOf("更新内容", "更新日志", "本次更新", "CHANGELOG") -> {
                        inChangelog = true
                        inTechSection = false
                    }
                    heading.startsWith("构建") || heading.startsWith("技术") ||
                        heading.startsWith("校验") || heading == "下载" -> {
                        inTechSection = true
                    }
                    // 新增/修复等小标题保留作分类，其余未知标题只丢标题行本身。
                    heading in humanLabels -> if (!inTechSection) kept += heading
                    else -> inTechSection = false
                }
                continue
            }
            if (inTechSection) continue

            val hasBullet = bulletRegex.containsMatchIn(line)
            var body = stripMarkdown(line.replaceFirst(bulletRegex, ""))
            if (body.isEmpty()) continue
            // 没写 # 的段标题同理：更新段只作标记，技术段整段跳过。
            if (body in setOf("更新内容", "更新日志", "本次更新", "CHANGELOG")) {
                inChangelog = true
                continue
            }
            if (body.startsWith("构建信息") || body.startsWith("技术信息")) {
                inTechSection = true
                continue
            }
            val label = body.substringBefore('：').substringBefore(':')
                .trim().lowercase()
            // 技术行：行首标签命中（含「签名指纹 SHA-256」这类带后缀的标签）。
            if (label in techLabels || label.startsWith("签名指纹") ||
                label.startsWith("构建号") ||
                Regex(
                    """^(分支|提交|构建号|签名指纹|校验|branch|commit|build|sha-?256)\s""",
                    RegexOption.IGNORE_CASE,
                ).containsMatchIn(body)
            ) continue
            if (titleRegex.matches(body)) continue
            if (boilerplateRegex.containsMatchIn(body)) continue
            // 指纹/提交哈希无论出现在哪一行都不给人看。
            if (fingerprintRegex.containsMatchIn(body)) continue
            if (body.contains("versionCode", ignoreCase = true)) {
                if (label !in humanLabels) continue
                body = body
                    .replace(Regex("""[（(]\s*versionCode\s*\d+\s*[）)]""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("""versionCode\s*\d+""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("""\s+"""), " ").trim()
                if (body.isEmpty()) continue
            }
            // 弹窗里链接点不了，裸链接只会占地方；整行只剩链接时上面已变空。
            body = body.replace(Regex("""https?://\S+"""), "")
                .replace(Regex("""\s+"""), " ").trim().trimEnd('：', ':')
            if (body.isEmpty()) continue
            kept += if (hasBullet) "- $body" else body
        }
        return joinReleaseNotes(kept)
    }

    /** 拼回多行并按整行截断到 1500 字，不把最后一行截一半。 */
    private fun joinReleaseNotes(lines: List<String>): String {
        val out = StringBuilder()
        for (line in lines) {
            val extra = if (out.isEmpty()) line.length else line.length + 1
            if (out.length + extra > 1500) break
            if (out.isNotEmpty()) out.append('\n')
            out.append(line)
        }
        return out.toString()
    }

    fun isNewer(candidate: String, current: String): Boolean =
        compareVersions(candidate, current) > 0

    private val assetVersionRegex = Regex("""tazai-(\d+\.\d+\.\d+(?:-plugin\.\d+)?)-build""")
    private val titleVersionRegex = Regex("""(\d+\.\d+\.\d+(?:-plugin\.\d+)?)""")

    /** 从资产名（tazai-0.0.5-build-6.apk）或发布标题里抠版本号。 */
    fun extractVersion(assetName: String, releaseTitle: String): String? =
        assetVersionRegex.find(assetName)?.groupValues?.get(1)
            ?: titleVersionRegex.find(releaseTitle)?.groupValues?.get(1)

    fun isCacheFresh(checkedAtMs: Long, nowMs: Long): Boolean =
        checkedAtMs > 0 && nowMs >= checkedAtMs && nowMs - checkedAtMs < CACHE_TTL_MS

    private fun decodeEntities(text: String): String {
        var result = text
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
        result = Regex("""&#(\d+);""").replace(result) { match ->
            match.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: match.value
        }
        result = Regex("""&#x([0-9a-fA-F]+);""").replace(result) { match ->
            match.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: match.value
        }
        // &amp; 最后解，避免把 &amp;lt; 这类双重转义提前展开。
        return result.replace("&amp;", "&")
    }

    private fun stripHtml(text: String): String =
        decodeEntities(text)
            .replace(Regex("""(?is)<br\s*/?>"""), "\n")
            .replace(Regex("""(?is)</(p|li|h[1-6])>"""), "\n")
            .replace(Regex("""(?s)<[^<>]+>"""), "")
            .lines().map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString("\n")
            .take(2000)

    private fun tagValue(block: String, tag: String): String? =
        Regex("""(?is)<$tag(?:\s[^<>]*)?>(.*?)</$tag>""")
            .find(block)?.groupValues?.get(1)
            ?.removePrefix("<![CDATA[")?.removeSuffix("]]>")
            ?.trim()

    /**
     * 解析 releases.atom，返回带版本号的发布记录（新到旧、版本高到低）。
     * 纯函数，方便单测。
     */
    fun parseReleaseAtom(atomXml: String): List<ReleaseEntry> {
        val entries = Regex("""(?is)<entry>(.*?)</entry>""")
            .findAll(atomXml)
            .mapNotNull { match ->
                val block = match.groupValues[1]
                val title = decodeEntities(tagValue(block, "title").orEmpty()).trim()
                val href = Regex("""(?is)<link[^>]*href="([^"]+)"""")
                    .findAll(block)
                    .map { decodeEntities(it.groupValues[1]) }
                    .firstOrNull { "/releases/tag/" in it }
                    ?: return@mapNotNull null
                val rawTag = href.substringAfter("/releases/tag/")
                    .substringBefore('/').substringBefore('?').substringBefore('#')
                if (rawTag.isBlank()) return@mapNotNull null
                val tag = runCatching {
                    URLDecoder.decode(rawTag, Charsets.UTF_8.name())
                }.getOrDefault(rawTag)
                val version = extractVersion("", title) ?: return@mapNotNull null
                val notes = stripHtml(
                    tagValue(block, "content") ?: tagValue(block, "summary").orEmpty()
                )
                ReleaseEntry(tag = tag, title = title, versionName = version, notes = notes)
            }
            .toList()
        // atom 本身新到旧；同版本多构建时取构建号大的，版本回退的旧包不抢最新。
        return entries.sortedWith(
            Comparator<ReleaseEntry> { x, y -> compareVersions(y.versionName, x.versionName) }
                .thenByDescending { buildNumber(it.tag) }
        )
    }

    private fun buildNumber(tag: String): Int =
        Regex("""build-(\d+)""").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /**
     * 按现有发布命名规则拼下载直链：
     * tag=build-13、version=0.0.7 → .../releases/download/build-13/tazai-0.0.7-build-13.apk
     * 命名不合规则时返回 null。
     */
    fun directDownloadUrl(tag: String, versionName: String): Pair<String, String>? {
        val build = buildNumber(tag)
        if (build <= 0 || titleVersionRegex.matchEntire(versionName) == null) return null
        val assetName = "tazai-$versionName-build-$build.apk"
        val encodedTag = URLEncoder.encode(tag, Charsets.UTF_8.name()).replace("+", "%20")
        return assetName to "$REPO_WEB_URL/releases/download/$encodedTag/$assetName"
    }

    /**
     * 解析 expanded_assets 页面里的 APK 链接，优先与目标版本一致的资产。
     * 返回（资产名， 绝对下载地址， 大小字节；解析不到大小为 0）。纯函数，方便单测。
     */
    fun parseExpandedAssets(
        html: String,
        preferredVersion: String,
    ): Triple<String, String, Long>? {
        val hrefRegex = Regex("""(?is)href="([^"]+\.apk(?:\?[^"]*)?)"""")
        val candidates = hrefRegex.findAll(html).map { match ->
            val href = decodeEntities(match.groupValues[1])
            val absolute = when {
                href.startsWith("http://") || href.startsWith("https://") -> href
                href.startsWith("/") -> "https://github.com$href"
                else -> "$REPO_WEB_URL/$href"
            }
            val rawName = absolute.substringBefore('?').substringAfterLast('/')
            val name = runCatching {
                URLDecoder.decode(rawName, Charsets.UTF_8.name())
            }.getOrDefault(rawName)
            // 资产大小通常紧跟在链接后的同一行里（如 14.8 MB）。
            val tail = html.substring(
                match.range.last + 1,
                minOf(html.length, match.range.last + 1200),
            )
            val size = Regex("""(\d+(?:\.\d+)?)\s*(KB|MB|GB)\b""", RegexOption.IGNORE_CASE)
                .find(tail)?.let { sizeMatch ->
                    val value = sizeMatch.groupValues[1].toDoubleOrNull() ?: 0.0
                    val factor = when (sizeMatch.groupValues[2].uppercase()) {
                        "GB" -> 1024.0 * 1024 * 1024
                        "MB" -> 1024.0 * 1024
                        else -> 1024.0
                    }
                    (value * factor).roundToLong()
                } ?: 0L
            Triple(name, absolute, size)
        }.toList()
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { extractVersion(it.first, "") == preferredVersion }
            ?: candidates.firstOrNull { it.first.startsWith("tazai-") }
            ?: candidates.first()
    }

    private data class CachedUpdate(val checkedAtMs: Long, val etag: String?, val info: UpdateInfo?)

    private fun readCache(context: Context): CachedUpdate {
        val prefs = context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val version = prefs.getString("version", null)
        val url = prefs.getString("download_url", null)
        val asset = prefs.getString("asset_name", null)
        val info = if (!version.isNullOrBlank() && !url.isNullOrBlank() && !asset.isNullOrBlank()) {
            UpdateInfo(
                versionName = version,
                downloadUrl = url,
                assetName = asset,
                sizeBytes = prefs.getLong("size", 0L),
                notes = prefs.getString("notes", "").orEmpty(),
            )
        } else null
        return CachedUpdate(
            checkedAtMs = prefs.getLong("checked_at", 0L),
            etag = prefs.getString("etag", null),
            info = info,
        )
    }

    private fun writeCache(context: Context, etag: String?, info: UpdateInfo?) {
        context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE).edit()
            .putLong("checked_at", System.currentTimeMillis())
            .putString("etag", etag)
            .putString("version", info?.versionName)
            .putString("download_url", info?.downloadUrl)
            .putString("asset_name", info?.assetName)
            .putLong("size", info?.sizeBytes ?: 0L)
            .putString("notes", info?.notes)
            .apply()
    }

    private data class FetchResult(val status: Int, val text: String, val etag: String?)

    private fun fetchText(
        context: Context,
        url: String,
        accept: String,
        etag: String? = null,
    ): FetchResult {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", userAgent(context))
            if (!etag.isNullOrBlank()) setRequestProperty("If-None-Match", etag)
        }
        try {
            val status = conn.responseCode
            val text = if (status in 200..299) {
                // 响应上限 512KB：畸形/超大响应不进正则解析，防卡死与 OOM。
                val bytes = conn.inputStream.readBytes()
                if (bytes.size > 512 * 1024) throw IllegalStateException("检查更新失败，稍后再试。")
                bytes.toString(Charsets.UTF_8)
            } else ""
            return FetchResult(status, text, conn.getHeaderField("ETag") ?: etag)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 查最新版本；比当前新才返回，否则 null。网络失败抛中文异常。
     * 启动检查（forceRefresh=false）先用 6 小时缓存，手动检查传 true 强制刷新；
     * 刷新失败时若缓存里有更新版本，退回缓存结果而不是直接报错。
     */
    suspend fun checkForUpdate(
        context: Context,
        forceRefresh: Boolean = false,
    ): UpdateInfo? = withContext(Dispatchers.IO) {
        // 双通道自更新：测试包只升 -plugin 测试版，正式包只升正式版。
        val testChannel = isTestChannel(context.packageName)
        val current = currentVersionName(context)
        val cache = readCache(context)
        val cachedNewer = cache.info?.takeIf {
            versionInChannel(it.versionName, testChannel) && isNewer(it.versionName, current)
        }
        if (!forceRefresh && isCacheFresh(cache.checkedAtMs, System.currentTimeMillis())) {
            return@withContext cachedNewer
        }
        try {
            val atom = fetchText(
                context, RELEASES_ATOM_URL,
                accept = "application/atom+xml, application/xml;q=0.9, */*;q=0.8",
                etag = cache.etag,
            )
            if (atom.status == HttpURLConnection.HTTP_NOT_MODIFIED) {
                writeCache(context, cache.etag, cache.info)
                return@withContext cachedNewer
            }
            if (atom.status !in 200..299) {
                throw IllegalStateException("检查更新失败（${atom.status}），稍后再试。")
            }
            val latest = latestInChannel(parseReleaseAtom(atom.text), testChannel)
                ?: throw IllegalStateException("没读到最新版本信息，稍后再试。")
            if (!isNewer(latest.versionName, current)) {
                writeCache(context, atom.etag, null)
                return@withContext null
            }
            // 先读资产页拿真实直链；读不到就按命名规则拼直链兜底。
            val encodedTag = URLEncoder.encode(latest.tag, Charsets.UTF_8.name())
                .replace("+", "%20")
            val asset = runCatching {
                val page = fetchText(
                    context,
                    "$REPO_WEB_URL/releases/expanded_assets/$encodedTag",
                    accept = "text/html, */*;q=0.8",
                )
                if (page.status in 200..299) {
                    parseExpandedAssets(page.text, latest.versionName)
                } else null
            }.getOrNull()
            val info = if (asset != null) {
                UpdateInfo(
                    versionName = latest.versionName,
                    downloadUrl = asset.second,
                    assetName = asset.first,
                    sizeBytes = asset.third,
                    notes = latest.notes,
                )
            } else {
                val (assetName, url) = directDownloadUrl(latest.tag, latest.versionName)
                    ?: throw IllegalStateException("新版下载地址没读到，稍后再试。")
                UpdateInfo(
                    versionName = latest.versionName,
                    downloadUrl = url,
                    assetName = assetName,
                    sizeBytes = 0L,
                    notes = latest.notes,
                )
            }
            writeCache(context, atom.etag, info)
            info
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 网络抖动/被限流时，有缓存新版就先用缓存，不让升级入口直接死掉。
            cachedNewer ?: throw e
        }
    }

    /**
     * 下载 APK 到缓存目录，onProgress 回报 0..1（总大小未知时回报 -1）。
     * 跟随 GitHub 的重定向到资产存储。
     */
    suspend fun downloadApk(
        context: Context,
        info: UpdateInfo,
        onProgress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, info.assetName)
        val tmp = File(dir, info.assetName + ".part")
        var url = info.downloadUrl
        var redirects = 0
        while (true) {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/vnd.android.package-archive, */*;q=0.8")
                setRequestProperty("User-Agent", userAgent(context))
            }
            try {
                val status = conn.responseCode
                if (status in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IllegalStateException("下载地址跳转异常，稍后再试。")
                    if (++redirects > 5) throw IllegalStateException("下载跳转太多次，稍后再试。")
                    url = URL(URL(url), location).toString()
                    continue
                }
                if (status !in 200..299) {
                    throw IllegalStateException("下载失败（$status），稍后再试。")
                }
                val total = conn.contentLengthLong.takeIf { it > 0 } ?: info.sizeBytes
                var done = 0L
                conn.inputStream.use { input ->
                    tmp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            done += read
                            onProgress(
                                if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f)
                                else -1f
                            )
                        }
                    }
                }
                if (done == 0L) throw IllegalStateException("下载到的文件是空的，稍后再试。")
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                return@withContext target
            } finally {
                conn.disconnect()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw IllegalStateException("下载失败，稍后再试。")
    }

    /** 是否已获「安装未知应用」许可（Android 8+ 需要逐应用授权）。 */
    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    /** 跳到系统设置页让用户给本应用开安装许可。 */
    fun openInstallPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** 调系统安装器覆盖安装已下载的 APK。 */
    fun installApk(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", file,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
