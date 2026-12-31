package com.tazai.app

import com.tazai.app.core.KeepAlive
import com.tazai.app.core.brandComponentCandidates
import com.tazai.app.core.brandGuide
import com.tazai.app.data.CardFile
import com.tazai.app.data.isGenderKnown
import com.tazai.app.data.normalizeGender
import com.tazai.app.data.parseCharacterExtensionPreview
import com.tazai.app.data.parseImportPreview
import com.tazai.app.data.parseSettings
import com.tazai.app.data.parseTheaterPersona
import com.tazai.app.data.pronounForGender
import com.tazai.app.data.userGenderLabel
import com.tazai.app.data.userGenderValue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.1.18 分工C：身份字段、性别未知不默认女、保活纯逻辑。 */
class IdentityKeepAliveTest {

    @Test
    fun genderNormalizeExpandedUnknownStaysUnknown() {
        assertEquals("女", normalizeGender("女性"))
        assertEquals("女", normalizeGender(" Female "))
        assertEquals("女", normalizeGender("她"))
        assertEquals("男", normalizeGender("男生"))
        assertEquals("男", normalizeGender("MALE"))
        assertEquals("男", normalizeGender("他"))
        assertEquals("其他", normalizeGender("非二元"))
        assertEquals("其他", normalizeGender("other"))
        // 判不出：未知/不填/空/怪值都保持未知，绝不静默变女。
        assertEquals("", normalizeGender("未知"))
        assertEquals("", normalizeGender("不填"))
        assertEquals("", normalizeGender(""))
        assertEquals("", normalizeGender("???"))
        assertFalse(isGenderKnown(""))
        assertTrue(isGenderKnown("男"))
        assertEquals("TA", pronounForGender(""))
        assertEquals("TA", pronounForGender("未知"))
    }

    @Test
    fun userGenderLabelValue() {
        assertEquals("不填", userGenderLabel(""))
        assertEquals("男", userGenderLabel("男"))
        assertEquals("", userGenderValue("不填"))
        assertEquals("女", userGenderValue("女"))
    }

    @Test
    fun settingsIdentityFieldsParseAndEcho() {
        val s = parseSettings(
            JSONObject(
                """{"user_name":"阿哲","user_gender":"男","user_pronoun":"他","user_intro":"夜猫子"}""",
            ),
        )
        assertEquals("男", s.userGender)
        assertEquals("他", s.userPronoun)
        assertEquals("夜猫子", s.userIntro)
        val empty = parseSettings(JSONObject("{}"))
        assertEquals("", empty.userGender)
        assertEquals("", empty.userPronoun)
        assertEquals("", empty.userIntro)
    }

    @Test
    fun personaGenderPronounParse() {
        val p = parseTheaterPersona(
            JSONObject(
                """{"id":1,"name":"陈主管","description":"部门主管","gender":"女","pronoun":"她"}""",
            ),
        )
        assertEquals("女", p.gender)
        assertEquals("她", p.pronoun)
        assertEquals("部门主管", p.description)
        val legacy = parseTheaterPersona(JSONObject("""{"id":2,"name":"旧身份"}"""))
        assertEquals("", legacy.gender)
        assertEquals("", legacy.pronoun)
    }

    @Test
    fun importPreviewGenderUnknownNotFemale() {
        assertEquals("男", parseImportPreview(JSONObject("""{"gender":"male"}""")).gender)
        assertEquals("", parseImportPreview(JSONObject("{}")).gender)
        assertEquals(
            "",
            parseCharacterExtensionPreview(JSONObject("""{"name":"x"}""")).gender,
        )
    }

    @Test
    fun cardDetectGenderExplicitOnly() {
        assertEquals(
            "男",
            CardFile.detectGender(JSONObject("""{"data":{"name":"x","gender":"男"}}""")),
        )
        assertEquals(
            "女",
            CardFile.detectGender(
                JSONObject("""{"data":{"name":"x","description":"性别：女，花店老板"}}"""),
            ),
        )
        // 只出现代词不猜性别。
        assertEquals(
            "",
            CardFile.detectGender(
                JSONObject("""{"data":{"name":"x","description":"她笑起来有酒窝"}}"""),
            ),
        )
    }

    @Test
    fun keepAlivePureLogic() {
        assertFalse(KeepAlive.notificationPermissionNeeded(32))
        assertTrue(KeepAlive.notificationPermissionNeeded(33))
        assertTrue(brandComponentCandidates("HONOR").isNotEmpty())
        assertTrue(brandComponentCandidates("Xiaomi").isNotEmpty())
        assertTrue(brandComponentCandidates("unknown-brand").isEmpty())
        assertTrue(brandGuide("honor").contains("应用启动管理"))
        assertTrue(brandGuide("").isNotBlank())
    }
}
