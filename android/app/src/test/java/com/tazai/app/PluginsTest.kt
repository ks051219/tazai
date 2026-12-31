package com.tazai.app

import com.tazai.app.data.parseInstalledPlugin
import com.tazai.app.data.parsePluginList
import com.tazai.app.data.parsePluginPreview
import com.tazai.app.data.parseSerialProgress
import com.tazai.app.data.parseTheaterReply
import com.tazai.app.data.parseTheaterScene
import com.tazai.app.data.pluginCountsText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginsTest {

    @Test
    fun previewParsesCountsInstructionsWarnings() {
        val preview = parsePluginPreview(
            JSONObject(
                """
                {"id":"com.example.pack","name":"示例包","version":"1.0.0","author":"作者",
                 "description":"说明",
                 "counts":{"scenes":2,"world_entries":3,"prompt_packs":1,
                           "personality_templates":1,"status_field_templates":1},
                 "instructions":[{"id":"jb","name":"指令","kind":"instruction","level":"L2",
                                  "preview":"放开写"}],
                 "warnings":["不认识的内容类型会被忽略。"],
                 "already_installed":true,"installed_version":"0.9.0"}
                """.trimIndent()
            )
        )
        assertEquals("com.example.pack", preview.id)
        assertEquals(2, preview.sceneCount)
        assertEquals(1, preview.instructions.size)
        assertEquals("instruction", preview.instructions[0].kind)
        assertEquals(1, preview.warnings.size)
        assertTrue(preview.alreadyInstalled)
        assertEquals("0.9.0", preview.installedVersion)
    }

    @Test
    fun installedPluginParsesCharactersAndTemplates() {
        val plugin = parseInstalledPlugin(
            JSONObject(
                """
                {"id":"com.example.pack","name":"示例包","version":"1.0.0",
                 "counts":{"scenes":1,"world_entries":1,"prompt_packs":1,
                           "personality_templates":1,"status_field_templates":1},
                 "instructions":[{"id":"st","name":"文风","kind":"style","level":"L0","preview":"短句"}],
                 "enabled_instructions":["st"],
                 "personality_templates":[{"id":"p1","name":"毒舌","summary":"嘴硬心软"}],
                 "status_field_templates":[{"id":"s1","name":"日常",
                     "fields":[{"label":"心情"},{"label":"场景"}]}],
                 "characters":[{"character_id":7,"name":"小满","enabled":false},
                               {"character_id":0,"name":"坏行","enabled":true}]}
                """.trimIndent()
            )
        )!!
        assertEquals(listOf("st"), plugin.enabledInstructions)
        assertEquals("毒舌", plugin.personalityTemplates[0].name)
        assertEquals("心情、场景", plugin.statusTemplates[0].detail)
        // 坏行（id=0）被过滤，不拖死整表
        assertEquals(1, plugin.characters.size)
        assertEquals(false, plugin.characters[0].enabled)
    }

    @Test
    fun tolerantParsing() {
        assertNull(parseInstalledPlugin(JSONObject("""{"name":"没id"}""")))
        assertEquals(0, parsePluginList(JSONObject("""{}""")).size)
        val preview = parsePluginPreview(JSONObject("""{"id":"a.b"}"""))
        assertEquals(0, preview.sceneCount)
        assertEquals(0, preview.instructions.size)
        assertEquals("剧场场景 1 · 词包 2", pluginCountsText(1, 0, 2, 0, 0))
        assertEquals("没有内容", pluginCountsText(0, 0, 0, 0, 0))
    }

    @Test
    fun v019AttachmentCountsSettlementAndProgress() {
        val preview = parsePluginPreview(
            JSONObject(
                """{"id":"a.b","attachment_count":2,"attachment_total_bytes":2048}"""
            )
        )
        assertEquals(2, preview.attachmentCount)
        assertEquals(2048L, preview.attachmentTotalBytes)
        // 旧后端缺字段容错
        assertEquals(0, parsePluginPreview(JSONObject("""{"id":"a.b"}""")).attachmentCount)

        val scene = parseTheaterScene(
            JSONObject(
                """{"id":"plugin:a.b:ch2","title":"第二章","level":"L0","locked":true,
                    "lock_reason":"先把第一章演完","chapter":2,"goal":"找钥匙",
                    "completed":false,"plugin_id":"a.b","image_path":"assets/cover.png"}"""
            )
        )
        assertEquals(2, scene.chapter)
        assertEquals("assets/cover.png", scene.imagePath)
        assertTrue(scene.locked)

        val reply = parseTheaterReply(
            JSONObject(
                """{"reply":"好。","choices":[],"settlement":{"completed":true,"chapter":1,
                    "title":"第一章","key_choice":"明早去","flags":["决定明早去"],
                    "ending":"","next_scene_id":"plugin:a.b:ch2","next_title":"第二章"}}"""
            )
        )
        assertEquals("明早去", reply.settlement!!.keyChoice)
        assertEquals("plugin:a.b:ch2", reply.settlement!!.nextSceneId)
        assertNull(parseTheaterReply(JSONObject("""{"reply":"好。"}""")).settlement)

        val progress = parseSerialProgress(
            JSONObject(
                """{"serial_progress":[{"plugin_id":"a.b","plugin_name":"连载包",
                    "completed":[{"chapter":1,"title":"第一章","key_choice":"明早去","ending":""}],
                    "flags":[{"id":"go_morning","label":"决定明早去"}],
                    "endings":["钥匙结局"]}]}"""
            )
        )
        assertEquals(1, progress.size)
        assertEquals("明早去", progress[0].completed[0].keyChoice)
        assertEquals(listOf("决定明早去"), progress[0].flagLabels)
        assertEquals(listOf("钥匙结局"), progress[0].endings)
        assertEquals(0, parseSerialProgress(JSONObject("""{}""")).size)
    }
}
