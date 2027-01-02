package com.tazai.app

import com.tazai.app.data.Tts
import com.tazai.app.data.normalizeTtsFrequency
import com.tazai.app.data.normalizeTtsProvider
import com.tazai.app.data.parseSettings
import com.tazai.app.data.shouldAutoVoice
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsTest {
    @Test fun providerAndFrequencyNormalize() {
        assertEquals("volcano", normalizeTtsProvider("VOLCANO"))
        assertEquals("fish", normalizeTtsProvider("fish"))
        assertEquals("volcano", normalizeTtsProvider("unknown"))
        assertEquals("occasional", normalizeTtsFrequency(""))
        assertEquals("many", normalizeTtsFrequency("many"))
    }

    @Test fun autoVoiceByFrequency() {
        // 0.4.1：三档只管主动语音，日常回复永不自动带语音。
        assertFalse(shouldAutoVoice("text", proactive = true, messageId = 3))
        assertFalse(shouldAutoVoice("text", proactive = false, messageId = 3))
        // 偶尔：约三分之一主动消息（id 能被 3 整除的）。
        assertTrue(shouldAutoVoice("occasional", proactive = true, messageId = 3))
        assertTrue(shouldAutoVoice("occasional", proactive = true, messageId = 6))
        assertFalse(shouldAutoVoice("occasional", proactive = true, messageId = 4))
        assertFalse(shouldAutoVoice("occasional", proactive = true, messageId = 5))
        assertFalse(shouldAutoVoice("occasional", proactive = false, messageId = 3))
        // 多语音：每条主动都带，日常回复仍不带。
        assertTrue(shouldAutoVoice("many", proactive = true, messageId = 4))
        assertFalse(shouldAutoVoice("many", proactive = false, messageId = 4))
    }

    @Test fun cacheKeyStableAndScoped() {
        val a = Tts.cacheKey("volcano", "seed-tts-2.0", "v1", 1L, "你好")
        assertEquals(a, Tts.cacheKey("volcano", "seed-tts-2.0", "v1", 1L, "你好"))
        assertNotEquals(a, Tts.cacheKey("volcano", "seed-tts-2.0", "v2", 1L, "你好"))
        assertNotEquals(a, Tts.cacheKey("volcano", "seed-tts-2.0", "v1", 2L, "你好"))
        assertNotEquals(a, Tts.cacheKey("fish", "s3-pro", "v1", 1L, "你好"))
    }

    @Test fun settingsParseTts() {
        val s = parseSettings(JSONObject(
            """{"tts_provider":"minimax","tts_frequency":"many",
                "tts_api_key":"sk-****1234","tts_api_key_set":true,
                "tts_model":"speech-02-turbo","tts_voice":"female-shaonv"}"""))
        assertEquals("minimax", s.ttsProvider)
        assertEquals("many", s.ttsFrequency)
        assertTrue(s.ttsApiKeySet)
        assertEquals("speech-02-turbo", s.ttsModel)
        assertEquals("female-shaonv", s.ttsVoice)
    }
}
