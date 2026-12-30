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
     * Release 正文里给人看的更新说明：去掉构建元信息行（分支/提交/签名等），
     * 只留修复/新增/改动条目。解析不到返回空，弹窗不显示、更新不受影响。
     */
    fun cleanReleaseNotes(notes: String): String = notes.lines()
        .map { it.trim() }
        .filter { line ->
            line.isNotEmpty() &&
                !line.startsWith("- 分支") && !line.startsWith("- 提交") &&
                !line.startsWith("- 构建号") && !line.startsWith("- 签名") &&
                !line.startsWith("- 校验") && !line.startsWith("下载 APK") &&
                !((line.startsWith("《朝守暮候》") || line.startsWith("《TA在》")) && line.contains("versionCode"))
        }
        .joinToString("\n")
        .take(1500)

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
            .replace(Regex("""(?s)<[^>]+>"""), "")
            .lines().map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString("\n")
            .take(2000)

    private fun tagValue(block: String, tag: String): String? =
        Regex("""(?is)<$tag(?:\s[^>]*)?>(.*?)</$tag>""")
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
                conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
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
