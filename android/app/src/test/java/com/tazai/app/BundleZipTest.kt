package com.tazai.app

import com.tazai.app.data.BundleZip
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 0.5.0 扩展合集导入：清单核对、坏包单个跳过、防穿越/炸弹。 */
class BundleZipTest {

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

    private fun pluginPack(id: String, name: String): ByteArray = zipOf(
        listOf(
            "plugin.json" to """{"id":"$id","name":"$name","package_type":"story","version":"1.0.0"}"""
                .toByteArray(),
        )
    )

    private fun bundleOf(
        packs: List<Triple<String, String, ByteArray>>,
        extraEntries: List<Pair<String, ByteArray>> = emptyList(),
        corruptShaFor: String? = null,
        omitFromZip: String? = null,
    ): ByteArray {
        val packsArray = JSONArray()
        val entries = mutableListOf<Pair<String, ByteArray>>()
        for ((fileName, packName, bytes) in packs) {
            packsArray.put(
                JSONObject()
                    .put("file", "packs/$fileName")
                    .put("file_name", fileName)
                    .put("name", packName)
                    .put("package_type", "story")
                    .put("version", "1.0.0")
                    .put(
                        "applies_to",
                        JSONObject().put("mode", "all").put("description", "全部 TA"),
                    )
                    .put("size", bytes.size)
                    .put(
                        "sha256",
                        if (fileName == corruptShaFor) "0".repeat(64)
                        else BundleZip.sha256Hex(bytes),
                    )
                    .put("status", "ok")
            )
            if (fileName != omitFromZip) entries += "packs/$fileName" to bytes
        }
        val manifest = JSONObject()
            .put("format", "chaoshou-bundle")
            .put("format_version", 1)
            .put("name", "测试合集")
            .put("version", "1.0.0")
            .put("packs", packsArray)
        return zipOf(
            listOf("bundle.json" to manifest.toString().toByteArray()) +
                entries + extraEntries
        )
    }

    @Test
    fun readsToolBundleAndListsSubPacks() {
        val bundle = bundleOf(
            listOf(
                Triple("a.zip", "包A", pluginPack("a.b", "包A")),
                Triple("b.zip", "包B", pluginPack("c.d", "包B")),
            )
        )
        assertTrue(BundleZip.isBundle(bundle))
        val result = BundleZip.read(bundle)
        assertEquals("测试合集", result.name)
        assertEquals(2, result.subPacks.size)
        assertTrue(result.subPacks.all { it.importable })
        assertEquals("全部 TA", result.subPacks[0].appliesText)
    }

    @Test
    fun badSubPacksSkipIndividually() {
        val bundle = bundleOf(
            listOf(
                Triple("good.zip", "好包", pluginPack("a.b", "好包")),
                Triple("bad.zip", "坏包", pluginPack("c.d", "坏包")),
                Triple("gone.zip", "不见包", pluginPack("e.f", "不见包")),
            ),
            corruptShaFor = "bad.zip",
            omitFromZip = "gone.zip",
        )
        val result = BundleZip.read(bundle)
        assertEquals(3, result.subPacks.size)
        assertTrue(result.subPacks[0].importable)
        assertFalse(result.subPacks[1].importable)
        assertTrue(result.subPacks[1].problem!!.contains("指纹"))
        assertFalse(result.subPacks[2].importable)
        assertTrue(result.subPacks[2].problem!!.contains("不见了"))
    }

    @Test
    fun traversalAndUnlistedEntriesHandled() {
        val bundle = bundleOf(
            listOf(Triple("a.zip", "包A", pluginPack("a.b", "包A"))),
            extraEntries = listOf(
                "../evil.zip" to pluginPack("x.y", "恶意"),
                "packs/extra.zip" to pluginPack("g.h", "清单外包"),
                "readme.txt" to "说明".toByteArray(),
            ),
        )
        val result = BundleZip.read(bundle)
        // 穿越条目跳过并说明；清单外子包列出逐个确认。
        assertTrue(result.problems.any { it.contains("路径不安全") })
        assertTrue(result.problems.any { it.contains("清单没写") })
        assertEquals(2, result.subPacks.size)
        assertTrue(result.subPacks[1].importable)
    }

    @Test
    fun nestedBundleSkippedAndNonBundleRejected() {
        val inner = bundleOf(
            listOf(Triple("a.zip", "包A", pluginPack("a.b", "包A")))
        )
        val outer = bundleOf(listOf(Triple("inner.zip", "内层合集", inner)))
        val result = BundleZip.read(outer)
        assertFalse(result.subPacks[0].importable)
        assertTrue(result.subPacks[0].problem!!.contains("合集套合集"))

        val plain = pluginPack("a.b", "单包")
        assertFalse(BundleZip.isBundle(plain))
        try {
            BundleZip.read(plain)
            fail("非合集应拒绝")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("bundle.json"))
        }
    }
}
