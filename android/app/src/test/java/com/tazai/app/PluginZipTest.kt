package com.tazai.app

import com.tazai.app.data.PluginZip
import org.junit.Assert.assertEquals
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
}
