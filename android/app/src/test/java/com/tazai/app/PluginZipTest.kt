package com.tazai.app

import com.tazai.app.data.PluginZip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 插件 zip 容器（0.1.9）：根 plugin.json、附件限额、路径穿越拒绝。 */
class PluginZipTest {

    private fun zipOf(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private val png = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3,
    )

    @Test
    fun readsPluginJsonAndImageAttachments() {
        val bytes = zipOf(
            listOf(
                "plugin.json" to """{"id":"a.b"}""".toByteArray(),
                "assets/cover.png" to png,
                "./assets/rain.jpg" to png,
                "readme.txt" to "说明".toByteArray(),
            )
        )
        assertTrue(PluginZip.isZipMagic(bytes.copyOf(4)))
        val result = PluginZip.read(ByteArrayInputStream(bytes))
        assertEquals("""{"id":"a.b"}""", result.pluginJson)
        assertEquals(listOf("assets/cover.png", "assets/rain.jpg"),
            result.attachments.map { it.path })
        assertEquals(1, result.ignoredCount)
    }

    @Test
    fun rejectsTraversalAndMissingPluginJson() {
        assertNull(PluginZip.normalizeAttachmentPath("../evil.png"))
        assertNull(PluginZip.normalizeAttachmentPath("assets/../../evil.png"))
        assertNull(PluginZip.normalizeAttachmentPath("/abs/cover.png"))
        assertNull(PluginZip.normalizeAttachmentPath("assets/notes.txt"))
        assertEquals("assets/cover.png",
            PluginZip.normalizeAttachmentPath("./assets//cover.png"))

        val noJson = zipOf(listOf("assets/cover.png" to png))
        try {
            PluginZip.read(ByteArrayInputStream(noJson))
            fail("没有 plugin.json 应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("plugin.json"))
        }
        // 穿越路径的附件被忽略计数，不进附件列表
        val traversal = zipOf(
            listOf(
                "plugin.json" to """{"id":"a.b"}""".toByteArray(),
                "../evil.png" to png,
            )
        )
        val result = PluginZip.read(ByteArrayInputStream(traversal))
        assertEquals(0, result.attachments.size)
        assertEquals(1, result.ignoredCount)
    }

    @Test
    fun rejectsTooManyFilesAndOversizedEntry() {
        val many = mutableListOf("plugin.json" to """{"id":"a.b"}""".toByteArray())
        repeat(PluginZip.MAX_FILES) { i -> many += "assets/$i.png" to png }
        try {
            PluginZip.read(ByteArrayInputStream(zipOf(many)))
            fail("文件数超限应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("文件太多"))
        }
        val big = zipOf(
            listOf(
                "plugin.json" to """{"id":"a.b"}""".toByteArray(),
                "assets/big.png" to ByteArray((PluginZip.MAX_FILE_BYTES + 1).toInt()),
            )
        )
        try {
            PluginZip.read(ByteArrayInputStream(big))
            fail("单文件超限应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("太大了"))
        }
    }

    @Test
    fun readsCharacterExtensionZip() {
        val bytes = zipOf(
            listOf(
                "manifest.json" to """{"format":"tazai-extension"}""".toByteArray(),
                "checksums.json" to """{"algorithm":"SHA-256","files":{}}""".toByteArray(),
                "avatar.png" to png,
            )
        )
        assertTrue(PluginZip.hasManifest(bytes))
        val result = PluginZip.readCharacter(ByteArrayInputStream(bytes))
        assertTrue(result.manifestRaw.contains("tazai-extension"))
        assertTrue(result.avatarBase64 != null)
        // 路径穿越整包拒绝。
        val evil = zipOf(
            listOf(
                "manifest.json" to "{}".toByteArray(),
                "checksums.json" to "{}".toByteArray(),
                "../evil.png" to png,
            )
        )
        try {
            PluginZip.readCharacter(ByteArrayInputStream(evil))
            fail("穿越路径应被拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("不安全"))
        }
    }

    @Test
    fun readsMarkdownContentPack() {
        // 0.2.0 混合格式：manifest.json（无 checksums）+ Markdown 内容，
        // MD 收集转发、不报忽略；无 checksums 不算角色包。
        val bytes = zipOf(
            listOf(
                "manifest.json" to """{"id":"a.md","name":"MD包"}""".toByteArray(),
                "content/第一个场景.md" to "# 第一个场景".toByteArray(),
                "content/日常.markdown" to "# 日常".toByteArray(),
                "assets/cover.png" to png,
                "notes.txt" to "说明".toByteArray(),
            )
        )
        assertTrue(PluginZip.hasManifest(bytes))
        assertFalse(PluginZip.hasCharacterPack(bytes))
        val result = PluginZip.read(ByteArrayInputStream(bytes))
        assertTrue(result.pluginJson.contains("a.md"))
        assertEquals(2, result.markdownCount)
        // 后端 markdown_files 只认 .md：.markdown 收集时归一成 .md。
        assertEquals(
            listOf("content/第一个场景.md", "content/日常.md"),
            result.markdownFiles.map { it.path },
        )
        assertEquals(1, result.attachments.size)
        assertEquals(1, result.ignoredCount)
        // MD 走 markdown_files 文本数组（path+content），不进
        // attachments 的 base64 通道；attachments 只剩图片。
        val mdJson = result.markdownFilesJson()
        assertEquals(2, mdJson.length())
        assertEquals("content/第一个场景.md", mdJson.getJSONObject(0).getString("path"))
        assertEquals("# 第一个场景", mdJson.getJSONObject(0).getString("content"))
        assertFalse(mdJson.getJSONObject(0).has("data_base64"))
        val attJson = result.attachmentsJson()
        assertEquals(1, attJson.length())
        assertEquals("assets/cover.png", attJson.getJSONObject(0).getString("path"))
        // plugin.json + MD 同样收集
        val legacy = zipOf(
            listOf(
                "plugin.json" to """{"id":"a.b"}""".toByteArray(),
                "story.md" to "# 故事".toByteArray(),
            )
        )
        val legacyResult = PluginZip.read(ByteArrayInputStream(legacy))
        assertEquals(1, legacyResult.markdownCount)
        assertEquals(0, legacyResult.ignoredCount)
        // 穿越的 MD 不收、计数忽略
        assertNull(PluginZip.normalizeMarkdownPath("../evil.md"))
        assertEquals("content/a.md",
            PluginZip.normalizeMarkdownPath("./content//a.md"))
        // plugin.json 与 manifest.json 并存分不清，拒绝
        val both = zipOf(
            listOf(
                "plugin.json" to "{}".toByteArray(),
                "manifest.json" to "{}".toByteArray(),
            )
        )
        try {
            PluginZip.read(ByteArrayInputStream(both))
            fail("两个包说明并存应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("分不清"))
        }
        // 角色包（manifest+checksums）仍判角色包
        val character = zipOf(
            listOf(
                "manifest.json" to "{}".toByteArray(),
                "checksums.json" to "{}".toByteArray(),
            )
        )
        assertTrue(PluginZip.hasCharacterPack(character))
        // a.md 与 a.markdown 归一后重名，整包拒绝不猜哪个算数
        val dupMd = zipOf(
            listOf(
                "plugin.json" to "{}".toByteArray(),
                "a.md" to "# 甲".toByteArray(),
                "a.markdown" to "# 乙".toByteArray(),
            )
        )
        try {
            PluginZip.read(ByteArrayInputStream(dupMd))
            fail("归一后重名的 MD 应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("重名"))
        }
        // 非 UTF-8 的 MD 转 markdown_files 时明说拒绝，不静默替换字符
        val badUtf8 = PluginZip.read(
            ByteArrayInputStream(
                zipOf(
                    listOf(
                        "plugin.json" to "{}".toByteArray(),
                        "bad.md" to byteArrayOf(0xFF.toByte(), 0xFE.toByte()),
                    )
                )
            )
        )
        try {
            badUtf8.markdownFilesJson()
            fail("非 UTF-8 MD 应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("UTF-8"))
        }
    }

    @Test
    fun readsCharacterPackWithMarkdown() {
        // 0.2.0 角色包带 MD：严格解包收 .md/.markdown（归一 .md），
        // bodyJson 以 markdown_files 文本数组送后端，checksums 原样；
        // 不认识的文件仍整包拒绝。
        val bytes = zipOf(
            listOf(
                "manifest.json" to """{"format":"chaoshou-extension"}""".toByteArray(),
                "checksums.json" to
                    """{"algorithm":"SHA-256","files":{"persona.md":"abc"}}""".toByteArray(),
                "persona.md" to "# 日常人设\n\n性格明快。".toByteArray(),
                "content/world.markdown" to "# 世界书".toByteArray(),
                "avatar.png" to png,
            )
        )
        assertTrue(PluginZip.hasCharacterPack(bytes))
        val result = PluginZip.readCharacter(ByteArrayInputStream(bytes))
        assertEquals(2, result.markdownCount)
        assertEquals(
            listOf("persona.md", "content/world.md"),
            result.markdownFiles.map { it.path },
        )
        val body = result.bodyJson()
        val mdJson = body.getJSONArray("markdown_files")
        assertEquals(2, mdJson.length())
        assertEquals("persona.md", mdJson.getJSONObject(0).getString("path"))
        assertEquals(
            "# 日常人设\n\n性格明快。",
            mdJson.getJSONObject(0).getString("content"),
        )
        assertFalse(mdJson.getJSONObject(0).has("data_base64"))
        assertTrue(body.getJSONObject("checksums").has("files"))
        assertFalse(body.has("attachments"))
        // 没带 MD 的旧角色包请求体不带 markdown_files
        val legacy = PluginZip.readCharacter(
            ByteArrayInputStream(
                zipOf(
                    listOf(
                        "manifest.json" to "{}".toByteArray(),
                        "checksums.json" to "{}".toByteArray(),
                    )
                )
            )
        )
        assertEquals(0, legacy.markdownCount)
        assertFalse(legacy.bodyJson().has("markdown_files"))
        // 不认识的文件仍拒绝（严格解包不变）
        val unknown = zipOf(
            listOf(
                "manifest.json" to "{}".toByteArray(),
                "checksums.json" to "{}".toByteArray(),
                "script.js" to "alert(1)".toByteArray(),
            )
        )
        try {
            PluginZip.readCharacter(ByteArrayInputStream(unknown))
            fail("不认识的文件应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("不认识"))
        }
    }
}
