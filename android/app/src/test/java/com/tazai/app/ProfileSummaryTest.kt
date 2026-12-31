package com.tazai.app

import com.tazai.app.data.defaultModeSwitches
import com.tazai.app.ui.profileBasicSummary
import com.tazai.app.ui.profileCallSummary
import com.tazai.app.ui.profileMeetDays
import com.tazai.app.ui.profileModeSummary
import com.tazai.app.ui.profileSettingSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

/** 角色资料页五区折叠：收起时摘要行报当前值，一次性剧情称呼明示默认 {{user}}。 */
class ProfileSummaryTest {

    @Test
    fun basicSummaryShowsCurrentValues() {
        assertEquals(
            "林小满 · 24 岁 · 女 · 杭州",
            profileBasicSummary("林小满", "24", "女", "杭州"),
        )
        assertEquals("未命名 · 未填城市", profileBasicSummary("", "", "", ""))
    }

    @Test
    fun modeSummaryCountsVisibleSwitches() {
        assertEquals(
            "伴侣 · 一次性剧情 · 单项开关开 0/7",
            profileModeSummary("伴侣", "oneshot", defaultModeSwitches("oneshot")),
        )
        assertEquals(
            "朋友 · 长期养成 · 单项开关开 7/7",
            profileModeSummary("朋友", "long", defaultModeSwitches("long")),
        )
    }

    @Test
    fun oneshotCallSummaryShowsDefaultUser() {
        assertEquals(
            "一次性剧情 · 默认 {{user}}，不用填",
            profileCallSummary(
                "oneshot",
                listOf("", "", "", "", "亲爱的"),
                List(5) { "你" },
                currentStage = 4,
            ),
        )
    }

    @Test
    fun callSummaryShowsFilledCountAndCurrent() {
        assertEquals(
            "已填 1/5 个阶段 · 当前叫你「小满」",
            profileCallSummary(
                "long",
                listOf("", "", "", "", "小满"),
                listOf("你", "你", "名字", "昵称", "亲爱的"),
                currentStage = 4,
            ),
        )
        assertEquals(
            "全部自动 · 当前叫你「亲爱的」",
            profileCallSummary(
                "light",
                List(5) { "" },
                listOf("你", "你", "名字", "昵称", "亲爱的"),
                currentStage = 4,
            ),
        )
    }

    @Test
    fun settingSummaryShowsCounts() {
        assertEquals(
            "长设定 3 字 · 剧场提示词已填 · 开场白 6 条",
            profileSettingSummary(" abc ", "提示", 6),
        )
        assertEquals(
            "长设定未填 · 剧场提示词未填 · 开场白 0 条",
            profileSettingSummary("", "", 0),
        )
    }

    @Test
    fun meetDaysFromDateOrFallback() {
        assertEquals(3, profileMeetDays(LocalDate.now().minusDays(2).toString(), 99))
        assertEquals(99, profileMeetDays("", 99))
        assertEquals(99, profileMeetDays("不是日期", 99))
        assertNull(profileMeetDays("", null))
    }
}
