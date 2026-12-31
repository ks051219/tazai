package com.tazai.app

import com.tazai.app.ui.EN_STRINGS
import com.tazai.app.ui.LangStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class I18nTest {
    @Test
    fun chineseIsDefaultAndUnchanged() {
        LangStore.code.value = "zh"
        assertEquals("对话", LangStore.translate("对话"))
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
    fun englishTableHasNoBlankValues() {
        assertTrue(EN_STRINGS.size > 1000)
        assertTrue(EN_STRINGS.values.none { it.isBlank() })
    }
}
