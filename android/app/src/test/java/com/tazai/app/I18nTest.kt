package com.tazai.app

import com.tazai.app.ui.EN_STRINGS
import com.tazai.app.ui.EN_TEMPLATES
import com.tazai.app.ui.LangStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class I18nTest {
    @Test
    fun chineseIsDefaultAndUnchanged() {
        LangStore.code.value = "zh"
        assertEquals("对话", LangStore.translate("对话"))
        // 中文模式下模板句也原样返回
        assertEquals("共 3 条", LangStore.translate("共 3 条"))
    }

    @Test
    fun englishTranslatesAndFallsBackToChinese() {
        LangStore.code.value = "en"
        assertEquals("Conversation", LangStore.translate("对话"))
        // 缺词回退中文原文，不显示空白
        assertEquals("不存在的词条", LangStore.translate("不存在的词条"))
        LangStore.code.value = "zh"
    }

    @Test
    fun languagePackMissingWordFallsBackToChineseNotEnglish() {
        // 语言包缺词回退中文原文（文档承诺），不能回退英文表。
        LangStore.setCustomPackForTest("ja", mapOf("主题" to "テーマ"))
        assertEquals("テーマ", LangStore.translate("主题"))
        assertEquals("对话", LangStore.translate("对话"))
        LangStore.code.value = "zh"
    }

    @Test
    fun englishTableHasNoBlankValues() {
        assertTrue(EN_STRINGS.size > 1000)
        assertTrue(EN_STRINGS.values.none { it.isBlank() })
    }

    @Test
    fun templateEntriesFillVariables() {
        LangStore.code.value = "en"
        // 带变量的固定文案整句进 t() 也能译（开场白共 N 条不再中英混）
        assertEquals("0 in total", LangStore.translate("共 0 条"))
        assertEquals("Day 12 since you met", LangStore.translate("相识第 12 天"))
        // 捕获片段再查词条：日期、关系名自动翻
        assertEquals("Every year on 3/5", LangStore.translate("每年 3月5日"))
        assertEquals(
            "Your relationship: Girlfriend · called “Dear”",
            LangStore.translate("你们是女朋友，叫你「亲爱的」"),
        )
        LangStore.code.value = "zh"
    }

    @Test
    fun pronounCapturesChangeCase() {
        LangStore.code.value = "en"
        assertEquals("Days she wrote", LangStore.translate("她写下的日子"))
        assertEquals("his setting book", LangStore.translate("他的设定集"))
        assertEquals("TA's setting book", LangStore.translate("TA的设定集"))
        LangStore.code.value = "zh"
    }

    @Test
    fun joinedFixedPhrasesTranslatePerSegment() {
        LangStore.code.value = "en"
        // 状态行：关系 + 亲近人话；自填关系名保留，只翻固定段
        assertEquals("Girlfriend · Very close", LangStore.translate("女朋友 · 很亲近"))
        assertEquals(
            "自定义关系名 · Slowly getting familiar",
            LangStore.translate("自定义关系名 · 慢慢熟起来"),
        )
        assertEquals("Story + Life", LangStore.translate("剧情 + 生活"))
        assertEquals(
            "Everyday persona, TA's daily life",
            LangStore.translate("日常人设、TA的日常"),
        )
        LangStore.code.value = "zh"
    }

    @Test
    fun backendFixedPhrasesAndMistranslations() {
        LangStore.code.value = "en"
        // 心事已实现不是 Implemented；九宫格短词
        assertEquals("Fulfilled", LangStore.translate("已实现"))
        assertEquals("Dates", LangStore.translate("纪念日"))
        assertEquals("World", LangStore.translate("世界书"))
        assertEquals("Theater", LangStore.translate("小剧场"))
        assertEquals("Status", LangStore.translate("状态字段"))
        // 后端动态心情 / 解锁说明 / 底部关系提示 / 作息状态
        assertEquals(
            "In a good mood, a little buoyant",
            LangStore.translate("心情不错，带一点雀跃"),
        )
        assertEquals(
            "Forms of address relax a little; she starts sharing everyday things",
            LangStore.translate("称呼随意了些，她会主动分享日常小事"),
        )
        assertEquals(
            "A little closer, and she'll want to invite you to do something together",
            LangStore.translate("再亲近一点，她会愿意约你一起做点什么"),
        )
        assertEquals("Having breakfast", LangStore.translate("在吃早餐"))
        // 模式卡三档与说明
        assertEquals("Long-term raising", LangStore.translate("长期养成"))
        assertEquals("Light companionship", LangStore.translate("轻陪伴"))
        assertEquals("One-off story", LangStore.translate("一次性剧情"))
        // 纪念日副标题碎片拼接带空格，不再粘成一串
        assertEquals(
            "With 蒋娜 · remembered together",
            LangStore.translate("和") + "蒋娜" + LangStore.translate("一起记着"),
        )
        LangStore.code.value = "zh"
    }

    @Test
    fun backendWhitespaceIsNormalizedForLookup() {
        LangStore.code.value = "en"
        // 后端固定文案里成串空格不影响查词条
        assertEquals(
            "Your provider account balance is too low and this didn't send. " +
                "Top up a little and come back to chat; your message is still here.",
            LangStore.translate(
                "服务商账户余额不足，这次没有发成功。充一点小额再回来聊，" +
                    "             你的话还留着。",
            ),
        )
        LangStore.code.value = "zh"
    }

    @Test
    fun templateRegexPatternsAreIcuSafe() {
        // 0.3.0 启动闪退回归：安卓 ICU 正则不接受未转义的 }，
        // JVM 接受所以单测抓不到。占位符正则必须写成 \{...\}；
        // 模板 pattern 由 Regex.escape 生成（\Q...\E），不含裸 }。
        // 这里锁住模板表能编译且 pattern 不含未转义花括号，
        // 真机 ICU 合法性另由发版前 ICU 实测核对。
        assertTrue(EN_TEMPLATES.isNotEmpty())
        for (entry in EN_TEMPLATES) {
            val pattern = entry.regex.pattern
            assertTrue(pattern, !pattern.contains('{') && !pattern.contains('}'))
        }
        LangStore.code.value = "en"
        assertEquals("0 in total", LangStore.translate("共 0 条"))
        LangStore.code.value = "zh"
    }
}
