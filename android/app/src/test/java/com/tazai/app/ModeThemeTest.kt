package com.tazai.app

import com.tazai.app.data.ThemeSpec
import com.tazai.app.data.defaultModeSwitches
import com.tazai.app.data.isFestivalThemeActive
import com.tazai.app.data.normalizeCharacterMode
import com.tazai.app.data.parseCharacterDetail
import com.tazai.app.data.parseInstalledPlugin
import com.tazai.app.data.parseModeSwitches
import com.tazai.app.data.parsePluginPreview
import com.tazai.app.data.pluginCountsText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.1.15：模式预设、主题包解析、节日窗、随机事件/主题计数。 */
class ModeThemeTest {

    @Test
    fun modeNormalizeAndDefaults() {
        assertEquals("long", normalizeCharacterMode(""))
        assertEquals("long", normalizeCharacterMode("bogus"))
        assertEquals("light", normalizeCharacterMode("LIGHT"))
        assertEquals("oneshot", normalizeCharacterMode("one_shot"))
        assertTrue(defaultModeSwitches("long").proactive)
        assertFalse(defaultModeSwitches("light").proactive)
        assertTrue(defaultModeSwitches("light").memory)
        assertFalse(defaultModeSwitches("oneshot").memory)
        assertFalse(defaultModeSwitches("oneshot").randomEvents)
    }

    @Test
    fun modeSwitchesTolerantParsing() {
        // 缺失 → 预设默认；字符串布尔/数字也认；单项缺失按预设补。
        assertEquals(defaultModeSwitches("light"), parseModeSwitches(null, "light"))
        val parsed = parseModeSwitches(
            JSONObject("""{"proactive":"true","diary":0,"random_events":false}"""),
            "long",
        )
        assertTrue(parsed.proactive)
        assertFalse(parsed.diary)
        assertFalse(parsed.randomEvents)
        assertTrue(parsed.memory)
        val fromString = parseModeSwitches("""{"memory":false}""", "long")
        assertFalse(fromString.memory)
        assertTrue(fromString.diary)
        // toJson 字段名与接口约定一致
        val json = defaultModeSwitches("oneshot").toJson()
        assertEquals(false, json.getBoolean("proactive"))
        assertTrue(json.has("hearts") && json.has("life_events"))
    }

    @Test
    fun characterDetailParsesModeAndSwitches() {
        val d = parseCharacterDetail(
            JSONObject(
                """{"id":3,"name":"小满","mode":"light",
                    "mode_switches":{"proactive":true,"diary":true}}"""
            )
        )
        assertEquals("light", d.mode)
        assertTrue(d.modeSwitches.proactive)
        assertTrue(d.modeSwitches.diary)
        // 旧后端缺字段：长期养成全开，不崩
        val old = parseCharacterDetail(JSONObject("""{"id":4,"name":"旧角色"}"""))
        assertEquals("long", old.mode)
        assertTrue(old.modeSwitches.memory)
    }

    @Test
    fun themesParsedFromManifestContents() {
        val plugin = parseInstalledPlugin(
            JSONObject(
                """
                {"id":"com.example.theme","name":"樱花包",
                 "counts":{"random_events":5},
                 "manifest":{"contents":{
                   "themes":[
                     {"id":"sakura","name":"樱花粉",
                      "colors":{"primary":"#E88CA0","background":"#FFF5F7",
                                "surface":"#FFFFFF","text":"#4A2C35","muted":"#A87C88"},
                      "font":"serif","corner_radius":22,
                      "bubble":{"style":"round","radius":20,"own":"#FBDCE6"},
                      "background_image":"/data/bg.png",
                      "festival":{"date":"03-20","advance_days":7}},
                     {"name":"无 id 用名字"},
                     {"id":"sakura","name":"重复 id 去重"},
                     "坏条目"
                   ],
                   "random_events":[{"id":"r1"},{"id":"r2"}]
                 }}}
                """.trimIndent()
            )
        )!!
        assertEquals(2, plugin.themes.size)
        assertEquals(2, plugin.themeCount)
        // counts 优先于数组长度
        assertEquals(5, plugin.randomEventCount)
        val sakura = plugin.themes[0]
        assertEquals("com.example.theme/sakura", sakura.key)
        assertEquals("#E88CA0", sakura.primary)
        assertEquals(22, sakura.cornerRadius)
        assertEquals("round", sakura.bubbleStyle)
        assertEquals(20, sakura.bubbleRadius)
        assertEquals("#FBDCE6", sakura.bubbleOwnColor)
        assertEquals("03-20", sakura.festivalDate)
        assertEquals(7, sakura.festivalAdvanceDays)
    }

    @Test
    fun previewCountsRandomEventsAndThemesWithoutCounts() {
        // 后端 counts 没跟上时，数 contents 数组，不瞎报 0
        val preview = parsePluginPreview(
            JSONObject(
                """{"id":"a.b","contents":{
                     "random_events":[{"id":"r1"},{"id":"r2"},{"id":"r3"}],
                     "themes":[{"id":"t1","name":"主题一"}]}}"""
            )
        )
        assertEquals(3, preview.randomEventCount)
        assertEquals(1, preview.themeCount)
        val text = pluginCountsText(
            0, 0, 0, 0, 0, randomEvents = 3, themes = 1,
        )
        assertEquals("随机事件 3 条 · 主题 1 套", text)
    }

    @Test
    fun festivalWindow() {
        val spec = ThemeSpec(
            id = "newyear", name = "新年", festivalDate = "01-01",
            festivalAdvanceDays = 3,
        )
        assertTrue(isFestivalThemeActive(spec, 2026, 1, 1))
        assertTrue(isFestivalThemeActive(spec, 2025, 12, 30)) // 跨年提前窗
        assertFalse(isFestivalThemeActive(spec, 2025, 12, 27))
        assertFalse(isFestivalThemeActive(spec, 2026, 1, 2))
        val dated = spec.copy(festivalDate = "2026-02-17", festivalAdvanceDays = 0)
        assertTrue(isFestivalThemeActive(dated, 2026, 2, 17))
        assertFalse(isFestivalThemeActive(dated, 2027, 2, 17))
        val plain = ThemeSpec(id = "x", name = "普通")
        assertFalse(isFestivalThemeActive(plain, 2026, 1, 1))
    }
}
