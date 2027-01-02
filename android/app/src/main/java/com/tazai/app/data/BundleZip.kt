package com.tazai.app.data

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * 扩展合集导入（0.5.0 功能批③）：一个 zip 含多个扩展，
 * 格式与朝守暮候工具 0.7.0 合集打包对齐——根目录 bundle.json
 * 清单（format=chaoshou-bundle，packs 列表含文件名/包名/类型/
 * 版本/适用范围/大小/SHA-256），子包原文件在 packs/ 下。
 *
 * 安卓侧拆包：逐个核对清单（子包在不在、大小与指纹对不对），
 * 坏的单个标记跳过并说明，不整包失败；拆出的每个子包再走
 * 现有单包导入链路（预览、给谁用、指令勾选、签名提醒），
 * 单包导入不回归。防压缩炸弹：条目数/总解压/单子包大小限额，
 * 逐字节计数不信 zip 声明；路径穿越条目跳过并说明。
 */
object BundleZip {
    const val FORMAT = "chaoshou-bundle"
    const val MANIFEST_NAME = "bundle.json"
    const val MAX_ENTRIES = 120
    const val MAX_SUB_PACKS = 50
    const val MAX_TOTAL_BYTES = 64L * 1024 * 1024
    const val MAX_SUB_PACK_BYTES = 40L * 1024 * 1024
    const val MAX_MANIFEST_BYTES = 1024L * 1024

    /** 合集里一个子包。problem 非空 = 这一包跳过，原因给用户看。 */
    data class SubPack(
        val fileName: String,
        val name: String,
        val packageType: String,
        val version: String,
        val appliesText: String,
        val bytes: ByteArray,
        val problem: String? = null,
    ) {
        val importable: Boolean get() = problem == null && bytes.isNotEmpty()
    }

    data class Result(
        val name: String,
        val version: String,
        val subPacks: List<SubPack>,
        /** 合集层面的提醒（清单外多出文件等），不挡导入。 */
        val problems: List<String>,
    )

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** 是否合集：根目录有 bundle.json 且 format 对得上。读不出按否。 */
    fun isBundle(bytes: ByteArray): Boolean {
        if (!PluginZip.isZipMagic(bytes.copyOf(minOf(4, bytes.size)))) return false
        return runCatching {
            val manifest = readManifest(bytes) ?: return false
            JSONObject(manifest).optString("format") == FORMAT
        }.getOrDefault(false)
    }

    private fun readManifest(bytes: ByteArray): String? {
        ZipInputStream(ByteArrayInputStream(bytes).buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: return null
                val name = entry.name.replace('\\', '/').trim()
                    .split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
                if (name == MANIFEST_NAME && !entry.isDirectory) {
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val n = zip.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_MANIFEST_BYTES) return null
                        out.write(buf, 0, n)
                    }
                    return out.toString(Charsets.UTF_8.name())
                }
            }
        }
    }

    /**
     * 拆合集。不是合集/清单损坏/超限整包抛 IllegalArgumentException
     * （中文原因）；单个子包的问题记在 SubPack.problem 里跳过。
     */
    fun read(bytes: ByteArray): Result {
        val files = linkedMapOf<String, ByteArray>()
        val entryProblems = mutableListOf<String>()
        var entryCount = 0
        var totalBytes = 0L
        ZipInputStream(ByteArrayInputStream(bytes).buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                entryCount++
                if (entryCount > MAX_ENTRIES) {
                    throw IllegalArgumentException(
                        "这个合集里文件太多（超过 $MAX_ENTRIES 个），已拒绝导入。"
                    )
                }
                val rawName = entry.name
                val name = rawName.replace('\\', '/').trim()
                    .split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
                val traversal = rawName.startsWith("/") || rawName.contains('\\') ||
                    rawName.split('/').any { it == ".." } || name.contains(':')
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var size = 0L
                while (true) {
                    val n = zip.read(buf)
                    if (n <= 0) break
                    size += n
                    totalBytes += n
                    if (totalBytes > MAX_TOTAL_BYTES) {
                        throw IllegalArgumentException(
                            "这个合集解开后太大了（超过 64MB），已拒绝导入。"
                        )
                    }
                    if (size > MAX_SUB_PACK_BYTES) {
                        throw IllegalArgumentException(
                            "这个合集里有单个子包太大了（超过 40MB），已拒绝导入。"
                        )
                    }
                    out.write(buf, 0, n)
                }
                if (traversal) {
                    entryProblems += "合集里有个路径不安全的文件「$rawName」，已跳过。"
                    continue
                }
                if (files.put(name, out.toByteArray()) != null) {
                    entryProblems += "合集里有重名文件「$name」，后面的覆盖了前面的。"
                }
                zip.closeEntry()
            }
        }
        val manifestText = files[MANIFEST_NAME]
            ?: throw IllegalArgumentException(
                "这个 zip 根目录没有 bundle.json 清单，不是扩展合集。"
            )
        if (manifestText.size > MAX_MANIFEST_BYTES) {
            throw IllegalArgumentException("这个合集的清单太大了，已拒绝导入。")
        }
        val root = runCatching { JSONObject(manifestText.toString(Charsets.UTF_8)) }
            .getOrElse {
                throw IllegalArgumentException("这个合集的 bundle.json 清单读不出来，合集可能损坏。")
            }
        if (root.optString("format") != FORMAT) {
            throw IllegalArgumentException(
                "这个 zip 的清单格式不是朝守暮候扩展合集，已拒绝导入。"
            )
        }
        val problems = entryProblems.toMutableList()
        val subPacks = mutableListOf<SubPack>()
        val listedPaths = mutableSetOf<String>()
        val packs = root.optJSONArray("packs")
        if (packs != null) {
            for (i in 0 until packs.length()) {
                val p = packs.optJSONObject(i) ?: continue
                val path = p.optString("file", "")
                    .replace('\\', '/').trim()
                    .split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
                val fileName = p.optString("file_name", "")
                    .ifBlank { path.substringAfterLast('/') }
                listedPaths += path
                val data = files[path]
                val applies = p.optJSONObject("applies_to")
                val base = SubPack(
                    fileName = fileName,
                    name = p.optString("name", "").ifBlank { fileName },
                    packageType = p.optString("package_type", "unknown"),
                    version = p.optString("version", ""),
                    appliesText = applies?.optString("description", "") ?: "",
                    bytes = data ?: ByteArray(0),
                )
                subPacks += when {
                    data == null -> base.copy(
                        problem = "清单里有这个子包，但合集里不见了，已跳过。"
                    )
                    data.isEmpty() -> base.copy(problem = "这个子包是空文件，已跳过。")
                    !path.startsWith("packs/") || path.count { it == '/' } != 1 ->
                        base.copy(problem = "这个子包不在 packs/ 目录下，已跳过。")
                    else -> {
                        val listedSha = p.optString("sha256", "")
                        val listedSize = p.optInt("size", -1)
                        when {
                            listedSha.isNotBlank() && sha256Hex(data) != listedSha ->
                                base.copy(problem = "这个子包指纹和清单对不上，可能被改动过，已跳过。")
                            listedSize >= 0 && data.size != listedSize ->
                                base.copy(problem = "这个子包大小和清单对不上，可能被改动过，已跳过。")
                            isNestedBundle(data) ->
                                base.copy(problem = "这个子包本身是合集，合集套合集要先拆开，已跳过。")
                            else -> base
                        }
                    }
                }
            }
        }
        // 清单外多出的 packs/ 子包：列出来逐个确认，不静默忽略。
        for ((path, data) in files) {
            if (path == MANIFEST_NAME || path in listedPaths) continue
            if (!path.startsWith("packs/") || path.count { it == '/' } != 1) {
                problems += "合集里有个清单没写的文件「$path」，已忽略。"
                continue
            }
            val fileName = path.substringAfterLast('/')
            problems += "合集里多出一个清单没写的子包「$fileName」，会列出来逐个确认。"
            subPacks += SubPack(
                fileName = fileName,
                name = fileName.removeSuffix(".zip").removeSuffix(".json"),
                packageType = "unknown",
                version = "",
                appliesText = "清单没写，导入时逐个确认",
                bytes = data,
                problem = if (isNestedBundle(data)) {
                    "这个子包本身是合集，合集套合集要先拆开，已跳过。"
                } else {
                    null
                },
            )
        }
        if (subPacks.size > MAX_SUB_PACKS) {
            throw IllegalArgumentException(
                "这个合集子包太多了（超过 $MAX_SUB_PACKS 个），已拒绝导入。"
            )
        }
        if (subPacks.isEmpty()) {
            throw IllegalArgumentException("这个合集清单里一个子包都没有，没什么可导入的。")
        }
        return Result(
            name = root.optString("name", "").ifBlank { "扩展合集" },
            version = root.optString("version", ""),
            subPacks = subPacks,
            problems = problems,
        )
    }

    /** 子包本身是合集（有 bundle.json、无 plugin/manifest）。 */
    private fun isNestedBundle(bytes: ByteArray): Boolean =
        PluginZip.isZipMagic(bytes.copyOf(minOf(4, bytes.size))) &&
            PluginZip.hasRootEntry(bytes, MANIFEST_NAME) &&
            !PluginZip.hasRootEntry(bytes, "plugin.json") &&
            !PluginZip.hasRootEntry(bytes, "manifest.json")
}
