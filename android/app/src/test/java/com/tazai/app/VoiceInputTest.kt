package com.tazai.app

import android.speech.SpeechRecognizer
import com.tazai.app.ui.mergeVoiceText
import com.tazai.app.ui.voiceErrorMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.5.0 语音转文字：拼进输入框不覆盖已打内容，错误说人话。 */
class VoiceInputTest {
    @Test
    fun mergeIntoEmptyInput() {
        assertEquals("你好", mergeVoiceText("", " 你好 "))
        assertEquals("你好", mergeVoiceText("  ", "你好"))
    }

    @Test
    fun mergeKeepsTypedText() {
        assertEquals("先打的字 你好", mergeVoiceText("先打的字", "你好"))
        assertEquals("先打的字 你好", mergeVoiceText("先打的字 ", "你好"))
        assertEquals("先打的字", mergeVoiceText("先打的字", "  "))
    }

    @Test
    fun errorMessagesAreHumanAndActionable() {
        assertTrue(voiceErrorMessage(SpeechRecognizer.ERROR_NO_MATCH).contains("没听清"))
        assertTrue(
            voiceErrorMessage(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
                .contains("系统设置"),
        )
        assertTrue(voiceErrorMessage(SpeechRecognizer.ERROR_NETWORK).contains("键盘"))
        assertTrue(voiceErrorMessage(999).isNotBlank())
    }
}
