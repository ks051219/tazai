package com.tazai.app

import com.tazai.app.data.AppliesTo
import com.tazai.app.data.PluginCharacterState
import com.tazai.app.data.ScopeCharacter
import com.tazai.app.data.appliesToHintText
import com.tazai.app.data.appliesToScopeLabel
import com.tazai.app.data.authorSignatureText
import com.tazai.app.data.contentCategories
import com.tazai.app.data.countsText
import com.tazai.app.data.inPluginCategory
import com.tazai.app.data.isSignatureMismatch
import com.tazai.app.data.isThemeOnly
import com.tazai.app.data.isThemeOnlyPreview
import com.tazai.app.data.parseCharacterExtensionPreview
import com.tazai.app.data.parseInstalledPlugin
import com.tazai.app.data.parsePluginPreview
import com.tazai.app.data.pluginCategoriesText
import com.tazai.app.data.preselectedCharacterIds
import com.tazai.app.data.scopedPluginCharacters
import com.tazai.app.data.signatureStatusText
import com.tazai.app.data.visibleScopeCharacters
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 扩展包范围/签名/类别（0.2.0 定版）：没声明不猜不全开不写死。 */
class PluginScopeTest {

    private val all = listOf(1L, 2L, 3L)
    private val characters = listOf(
        ScopeCharacter(1, "小满"), ScopeCharacter(2, "阿青"), ScopeCharacter(3, "老周"),
    )

    @Test
    fun preselectFollowsDeclaration() {
        // 没声明的旧包：预选全部（界面明示可取消）
        assertEquals(all, preselectedCharacterIds(null, emptyList(), all))
        // 声明全部：后端预选优先，没给就全部
        assertEquals(listOf(2L),
            preselectedCharacterIds(AppliesTo("all"), listOf(2L), all))
        assertEquals(all,
            preselectedCharacterIds(AppliesTo("all"), emptyList(), all))
        // 声明挑人：只认后端预选，不替用户多勾
        assertEquals(emptyList<Long>(),
            preselectedCharacterIds(AppliesTo("selected"), emptyList(), all))
        assertEquals(listOf(1L, 3L),
            preselectedCharacterIds(AppliesTo("selected"), listOf(3L, 1L, 99L), all))
        // 指定角色包：只预选符合的 TA
        assertEquals(listOf(2L), preselectedCharacterIds(
            AppliesTo("character_packages", listOf("com.example.char")),
            listOf(2L), all,
        ))
        // 没看懂的模式：不猜，只认后端预选
        assertEquals(listOf(1L),
            preselectedCharacterIds(AppliesTo("weird"), listOf(1L), all))
    }

    @Test
    fun visibleCharactersScopedForCharacterPackages() {
        assertEquals(characters,
            visibleScopeCharacters(null, emptyList(), characters))
        assertEquals(characters,
            visibleScopeCharacters(AppliesTo("selected"), emptyList(), characters))
        // 指定角色包只列符合的 TA
        assertEquals(listOf(characters[1]), visibleScopeCharacters(
            AppliesTo("character_packages", listOf("p")), listOf(2L), characters,
        ))
        assertEquals(emptyList<ScopeCharacter>(), visibleScopeCharacters(
            AppliesTo("character_packages", listOf("p")), emptyList(), characters,
        ))
    }

    @Test
    fun hintAndScopeTextPlainLanguage() {
        assertTrue(appliesToHintText(null).contains("没声明范围"))
        assertTrue(appliesToHintText(null).contains("可取消"))
        assertTrue(appliesToHintText(AppliesTo("selected")).contains("挑"))
        assertTrue(appliesToHintText(
            AppliesTo("character_packages", listOf("p"))).contains("只列符合"))
        assertEquals("范围：全部 TA", appliesToScopeLabel(AppliesTo("all")))
        assertEquals("范围：包里没声明", appliesToScopeLabel(null))
    }

    @Test
    fun signatureTextThreeStates() {
        assertEquals("签名已验证", signatureStatusText("verified"))
        assertEquals("未签名", signatureStatusText("unsigned"))
        assertEquals("未签名", signatureStatusText(""))
        assertEquals("签名对不上，可能被改过", signatureStatusText("mismatch"))
        assertTrue(isSignatureMismatch("mismatch"))
        assertFalse(isSignatureMismatch("verified"))
        assertEquals("作者 阿明 · 签名已验证",
            authorSignatureText("阿明", "verified"))
        // 没写作者不编作者
        assertEquals("未签名", authorSignatureText("", "unsigned"))
    }

    @Test
    fun previewParsesScopeSignatureMemories() {
        val preview = parsePluginPreview(JSONObject("""
            {"id":"a.b","name":"包","version":"1","author":"阿明",
             "signature_status":"verified","category":"rule",
             "applies_to":{"mode":"character_packages",
                           "package_ids":["com.example.char"]},
             "preselected_character_ids":[2,"3",0,2],
             "initial_memories":["第一次见面在雨天",
                                {"title":"约定","content":"每周三去看海"},
                                {"text":"她怕打雷"},""],
             "markdown_count":4,
             "counts":{"scenes":1,"life_events":2,"themes":1}}
        """.trimIndent()))
        assertEquals("character_packages", preview.appliesTo?.mode)
        assertEquals(listOf("com.example.char"), preview.appliesTo?.packageIds)
        assertEquals(listOf(2L, 3L), preview.preselectedCharacterIds)
        assertEquals("verified", preview.signatureStatus)
        assertEquals("rule", preview.category)
        assertEquals(3, preview.initialMemories.size)
        assertEquals("约定", preview.initialMemories[1].title)
        assertEquals(4, preview.markdownCount)
        // 混装明示
        assertEquals(listOf("剧情", "生活", "规则", "主题"),
            preview.contentCategories())
        assertTrue(pluginCategoriesText(preview.contentCategories())
            .contains("混装"))
        assertTrue(preview.countsText().contains("Markdown 内容文件 4 个"))
        assertFalse(preview.isThemeOnlyPreview())
    }

    @Test
    fun previewWithoutDeclarationStaysUndeclared() {
        val preview = parsePluginPreview(JSONObject("""{"id":"a.b"}"""))
        assertNull(preview.appliesTo)
        assertEquals(emptyList<Long>(), preview.preselectedCharacterIds)
        assertEquals("", preview.signatureStatus)
        assertEquals("没有内容", preview.countsText())
        // 纯 Markdown 包：明说文件数，不写「没有内容」
        val md = parsePluginPreview(
            JSONObject("""{"id":"a.b","markdown_count":3}"""))
        assertEquals("Markdown 内容文件 3 个", md.countsText())
    }

    @Test
    fun installedRulePackAndScopedSwitches() {
        val plugin = parseInstalledPlugin(JSONObject("""
            {"id":"a.b","name":"规则包","author":"阿明",
             "signature_status":"mismatch","category":"rule",
             "applies_to":{"mode":"selected","package_ids":[]},
             "counts":{"world_entries":2},
             "characters":[{"character_id":1,"name":"小满","enabled":true,
                            "in_scope":true},
                           {"character_id":2,"name":"阿青","enabled":false,
                            "in_scope":false},
                           {"character_id":3,"name":"老周","enabled":true}]}
        """.trimIndent()))!!
        assertEquals("rule", plugin.category)
        assertEquals("selected", plugin.appliesTo?.mode)
        assertTrue(isSignatureMismatch(plugin.signatureStatus))
        // 规则包只进规则/全部，不串进生活
        assertTrue(plugin.inPluginCategory("规则"))
        assertTrue(plugin.inPluginCategory("全部"))
        assertFalse(plugin.inPluginCategory("生活"))
        // 管理页只列范围内开关；没标 in_scope 的照列
        assertEquals(listOf(1L, 3L),
            scopedPluginCharacters(plugin.characters).map { it.characterId })
        assertFalse(plugin.isThemeOnly())
    }

    @Test
    fun themeOnlyPackDetected() {
        val plugin = parseInstalledPlugin(JSONObject("""
            {"id":"a.theme","name":"主题","counts":{"themes":2},
             "characters":[{"character_id":1,"name":"小满","enabled":true}]}
        """.trimIndent()))!!
        assertTrue(plugin.isThemeOnly())
        assertTrue(plugin.inPluginCategory("功能"))
        val mixed = parseInstalledPlugin(JSONObject("""
            {"id":"a.mix","name":"混装","counts":{"themes":1,"scenes":1}}
        """.trimIndent()))!!
        assertFalse(mixed.isThemeOnly())
    }

    @Test
    fun characterPreviewParsesAuthorSignatureMemories() {
        val preview = parseCharacterExtensionPreview(JSONObject("""
            {"name":"小满","author":"阿明","signature_status":"unsigned",
             "initial_memories":[{"title":"初见","content":"在车站躲雨"}]}
        """.trimIndent()))
        assertEquals("阿明", preview.author)
        assertEquals("unsigned", preview.signatureStatus)
        assertEquals(1, preview.initialMemories.size)
        assertEquals("在车站躲雨", preview.initialMemories[0].content)
        // 旧后端缺字段容错
        val old = parseCharacterExtensionPreview(JSONObject("""{"name":"x"}"""))
        assertEquals("", old.author)
        assertEquals(0, old.initialMemories.size)
        assertEquals(
            listOf(PluginCharacterState(1, "a", true)),
            scopedPluginCharacters(listOf(PluginCharacterState(1, "a", true))),
        )
    }
}
