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
        assertFalse(shouldAutoVoice("text", proactive = true))
        assertFalse(shouldAutoVoice("text", proactive = false))
        assertTrue(shouldAutoVoice("occasional", proactive = true))
        assertFalse(shouldAutoVoice("occasional", proactive = false))
        assertTrue(shouldAutoVoice("many", proactive = true))
        assertTrue(shouldAutoVoice("many", proactive = false))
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
