package com.tazai.app

import com.tazai.app.core.generateLocalServerToken
import com.tazai.app.data.ModelProfile
import com.tazai.app.data.ModeSwitches
import com.tazai.app.data.ThemeSpec
import com.tazai.app.data.defaultModeSwitches
import com.tazai.app.data.modelProfilesReady
import com.tazai.app.data.parseModeSwitches
import com.tazai.app.data.pickEffectiveTheme
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 0.1.17：随机事件/心事/生活事件三开关拆分、主题按角色关闭、
 * 模型就绪判定、本地服务 token 生成。
 */
class ModeThemeRandomSplitTest {

    @Test
    fun randomEventsSplitFromHeartsAndLifeEvents() {
        // 只关随机事件：hearts/life_events 保持开，toJson 三字段各写各的。
        val switches = ModeSwitches(randomEvents = false)
        val json = switches.toJson()
        assertFalse(json.getBoolean("random_events"))
        assertTrue(json.getBoolean("hearts"))
        assertTrue(json.getBoolean("life_events"))
        // 回读同样互不干扰。
        val parsed = parseModeSwitches(json, "long")
        assertFalse(parsed.randomEvents)
        assertTrue(parsed.hearts)
        assertTrue(parsed.lifeEvents)
        // 反过来只关心事，随机事件不受影响。
        val heartsOff = parseModeSwitches(
            JSONObject("""{"random_events":true,"hearts":false,"life_events":true}"""),
            "long",
        )
        assertTrue(heartsOff.randomEvents)
        assertFalse(heartsOff.hearts)
        assertTrue(heartsOff.lifeEvents)
    }

    @Test
    fun legacySwitchesRestoreRandomAndResetHeartsLife() {
        // 旧数据没有 random_events，hearts/life_events 是旧随机开关的影子：
        // 还原随机=关，心事/生活事件回到长期养成默认开，不陪关。
        val legacy = parseModeSwitches(
            JSONObject("""{"hearts":false,"life_events":false}"""),
            "long",
        )
        assertFalse(legacy.randomEvents)
        assertTrue(legacy.hearts)
        assertTrue(legacy.lifeEvents)
        // 一次性模式随机事件默认关。
        assertFalse(defaultModeSwitches("oneshot").randomEvents)
        assertFalse(defaultModeSwitches("oneshot").toJson().getBoolean("random_events"))
    }

    @Test
    fun themeDisabledForCharacterFallsThrough() {
        val festival = ThemeSpec(
            id = "fest", name = "节日", pluginId = "p.fest",
            festivalDate = "01-01",
        )
        val bound = ThemeSpec(id = "bound", name = "绑定", pluginId = "p.bound")
        val global = ThemeSpec(id = "global", name = "全局", pluginId = "p.global")
        val themes = listOf(festival, bound, global)
        val disabled = mapOf(7L to setOf("p.fest", "p.bound"))
        // 节日与绑定都对 7 号角色关了 → 落到全局。
        assertEquals(
            global,
            pickEffectiveTheme(
                themes, bound.key, global.key, 7L, disabled,
            ) { it.id == "fest" },
        )
        // 全局也关了 → 无主题（退回暖纸/深茶墨）。
        assertNull(
            pickEffectiveTheme(
                themes, bound.key, global.key, 7L,
                mapOf(7L to setOf("p.fest", "p.bound", "p.global")),
            ) { it.id == "fest" },
        )
        // 不在角色页（characterId=null）不受按角色关闭影响，节日优先。
        assertEquals(
            festival,
            pickEffectiveTheme(themes, bound.key, global.key, null, disabled) {
                it.id == "fest"
            },
        )
        // 别的角色没关，绑定正常生效（无节日时）。
        assertEquals(
            bound,
            pickEffectiveTheme(themes, bound.key, global.key, 8L, disabled) { false },
        )
    }

    private fun profile(
        id: Long, primary: Boolean = false, fallback: Boolean = false,
        keySet: Boolean = false,
    ) = ModelProfile(
        id = id, name = "p$id", baseUrl = "https://example.invalid/v1",
        model = "m", apiKeyMasked = if (keySet) "····" else "",
        apiKeySet = keySet, isPrimary = primary, isFallback = fallback,
    )

    @Test
    fun modelReadyNeedsPrimaryOrFallbackWithKey() {
        assertFalse(modelProfilesReady(emptyList()))
        // 非主用非备用有密钥不算就绪（引导测连接失败留下的坏配置）。
        assertFalse(modelProfilesReady(listOf(profile(1, keySet = true))))
        // 主用没密钥、备用有密钥 → 就绪。
        assertTrue(
            modelProfilesReady(
                listOf(
                    profile(1, primary = true),
                    profile(2, fallback = true, keySet = true),
                )
            )
        )
        assertTrue(modelProfilesReady(listOf(profile(1, primary = true, keySet = true))))
        assertFalse(modelProfilesReady(listOf(profile(1, primary = true))))
    }

    @Test
    fun localServerTokenShape() {
        val a = generateLocalServerToken()
        val b = generateLocalServerToken()
        assertEquals(64, a.length)
        assertTrue(a.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(a == b)
    }
}
