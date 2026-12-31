package com.tazai.app

import com.tazai.app.core.AppLock
import com.tazai.app.core.AppUpdate
import com.tazai.app.ui.theaterPromptSourceLabel
import com.tazai.app.data.CardFile
import com.tazai.app.data.alignedGrowthTexts
import com.tazai.app.data.alignedStatusLine
import com.tazai.app.data.chineseErrorText
import com.tazai.app.data.cleanCharacterSummary
import com.tazai.app.data.parseAnniversaryInfo
import com.tazai.app.data.parseCharacterDetail
import com.tazai.app.data.parseCharacterItem
import com.tazai.app.data.parseMessage
import com.tazai.app.data.normalizeGender
import com.tazai.app.data.pronounForGender
import com.tazai.app.data.statusCapsuleInnerWidthDp
import com.tazai.app.data.statusCapsuleOverflowPx
import com.tazai.app.data.statusCapsuleWidthDp
import com.tazai.app.data.TheaterSegment
import com.tazai.app.data.TheaterSegmentKind
import com.tazai.app.data.journalGridColumns
import com.tazai.app.data.parseImportPreview
import com.tazai.app.data.parsePrefs
import com.tazai.app.data.parseSettings
import com.tazai.app.data.parseStatusNumeric
import com.tazai.app.data.splitTheaterParagraph
import com.tazai.app.data.parseRelationshipEvents
import com.tazai.app.data.parseTheaterReply
import com.tazai.app.data.parseTheaterScene
import com.tazai.app.data.parseTheaterStart
import com.tazai.app.data.parseWorldEntry
import com.tazai.app.data.diaryDateLabel
import com.tazai.app.data.diaryIsToday
import com.tazai.app.data.diaryMoodFromContent
import com.tazai.app.data.DEFAULT_MODEL_NAME
import com.tazai.app.data.levelLabel
import com.tazai.app.data.modelErrorChinese
import com.tazai.app.data.normalizeLevel
import com.tazai.app.data.parseCustomStatusField
import com.tazai.app.data.parseCustomStatusFields
import com.tazai.app.data.parseMemories
import com.tazai.app.data.parseModelNames
import com.tazai.app.data.parseModelProfile
import com.tazai.app.data.parseModelProfiles
import com.tazai.app.data.parseModelTestResult
import com.tazai.app.data.parseMessageTimeMillis
import com.tazai.app.data.timeSeparatorLabel
import com.tazai.app.data.proactiveLabel
import com.tazai.app.data.sanitizeLogText
import com.tazai.app.data.backupMarkedIncomplete
import com.tazai.app.data.backupSkippedCount
import com.tazai.app.data.parseBackupImportResult
import com.tazai.app.data.TheaterGreeting
import com.tazai.app.data.greetingPreviewText
import com.tazai.app.data.parseTheaterGreeting
import com.tazai.app.data.regexImportMessage
import com.tazai.app.data.stripAsteriskMarkers
import com.tazai.app.data.addressTermInputValue
import com.tazai.app.data.mergeOpenings
import com.tazai.app.data.openingPreview
import com.tazai.app.data.openingUpdateFields
import com.tazai.app.data.parseAlternateGreetings
import com.tazai.app.data.removeOpening
import com.tazai.app.data.replaceOpening
import com.tazai.app.data.splitOpenings
import org.json.JSONArray
import com.tazai.app.ui.DOCUMENT_PICKER_MIME_TYPES
import com.tazai.app.ui.IMAGE_PICKER_MIME_TYPES
import com.tazai.app.ui.pickerMimeAttempts
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Test

class ModelsTest {
    @Test
    fun genderAndPronoun() {
        assertEquals("", normalizeGender(""))
        assertEquals("男", normalizeGender("男"))
        assertEquals("其他", normalizeGender("其他"))
        assertEquals("她", pronounForGender("女"))
        assertEquals("他", pronounForGender("男"))
        assertEquals("TA", pronounForGender("其他"))
        val item = parseCharacterItem(JSONObject(
            "{\"id\":1,\"name\":\"阿澈\",\"gender\":\"男\"," +
            "\"journal_update\":\"💭 记下了一件新事\"}"
        ))
        assertEquals("他", item.pronoun)
        assertEquals("💭 记下了一件新事", item.journalUpdate)
        val legacy = parseCharacterItem(JSONObject("{\"id\":2,\"name\":\"旧\"}"))
        // 0.1.18：判不出保持未知、代词 TA，绝不静默变女/她。
        assertEquals("", legacy.gender)
        assertEquals("TA", legacy.pronoun)
        assertEquals("", legacy.journalUpdate)
        val detail = parseCharacterDetail(JSONObject(
            "{\"id\":3,\"name\":\"小满\",\"gender\":\"其他\"}"
        ))
        assertEquals("TA", detail.pronoun)
    }

    @Test
    fun messageQuoteParses() {
        val msg = parseMessage(JSONObject(
            "{\"id\":9,\"kind\":\"daily\",\"role\":\"user\"," +
            "\"content\":\"好\",\"level\":\"L0\"," +
            "\"created_at\":\"2026-12-28T00:00:00Z\"," +
            "\"quote_content\":\"明天见\",\"quote_role\":\"assistant\"}"
        ))
        assertEquals("明天见", msg.quoteContent)
        assertEquals("assistant", msg.quoteRole)
    }

    @Test
    fun levelLabelsAreHuman() {
        assertEquals("日常", levelLabel("L0"))
        assertEquals("暧昧", levelLabel("L1"))
        assertEquals("只在剧场", levelLabel("L2"))
        assertEquals("日常", levelLabel("unknown"))
    }

    @Test
    fun proactiveLabelsAreHuman() {
        assertEquals("不要主动找我", proactiveLabel("off"))
        assertEquals("偶尔想起我", proactiveLabel("rare"))
        assertEquals("像日常一样", proactiveLabel("normal"))
        assertEquals("经常找我", proactiveLabel("often"))
        assertEquals("像日常一样", proactiveLabel("bogus"))
    }

    @Test
    fun diaryDatesAreHuman() {
        assertEquals("2026年12月28日 21:30", diaryDateLabel("2026-12-28 21:30"))
        assertEquals("2026年1月5日", diaryDateLabel("2026-01-05"))
        assertTrue(diaryIsToday("2026-12-28 21:30", "2026-12-28"))
        assertFalse(diaryIsToday("2026-12-27 21:30", "2026-12-28"))
    }

    @Test
    fun diaryMoodOnlyFromExplicitWords() {
        // 正文明确写了才有心情，按出现先后取第一个。
        assertEquals("开心", diaryMoodFromContent("今天很开心，晚上有点想你。"))
        assertEquals("想你", diaryMoodFromContent("有点想你，不过心里很安心。"))
        // 被否定掉的不算；没写情绪词就省略，不编造。
        assertEquals("", diaryMoodFromContent("今天不开心。"))
        assertEquals("", diaryMoodFromContent("去了趟超市，买了牛奶和鸡蛋。"))
        assertEquals("", diaryMoodFromContent(""))
    }

    @Test
    fun filePickerMimeFallbackOrder() {
        // 先具体 MIME（荣耀机型可匹配），找不到选择器再通配兜底。
        val documentAttempts = pickerMimeAttempts(DOCUMENT_PICKER_MIME_TYPES)
        assertEquals(2, documentAttempts.size)
        assertArrayEquals(DOCUMENT_PICKER_MIME_TYPES, documentAttempts[0])
        assertTrue(documentAttempts[0].contains("application/json"))
        assertTrue(documentAttempts[0].contains("image/png"))
        assertArrayEquals(arrayOf("*/*"), documentAttempts[1])

        val imageAttempts = pickerMimeAttempts(IMAGE_PICKER_MIME_TYPES)
        assertArrayEquals(arrayOf("image/*"), imageAttempts[0])
        assertArrayEquals(arrayOf("*/*"), imageAttempts[1])

        // 已是通配时不重复尝试。
        assertEquals(1, pickerMimeAttempts(arrayOf("*/*")).size)
    }

    @Test
    fun backupSkippedCountTolerant() {
        // 后端带计数时如实读出，界面据此明示不完整。
        assertEquals(3, backupSkippedCount(JSONObject("""{"export_skipped":3}""")))
        // 旧后端没这个字段：按 0 处理，不误报、不报错。
        assertEquals(0, backupSkippedCount(JSONObject("""{"characters":[]}""")))
        // 类型不对/负数一律按 0。
        assertEquals(0, backupSkippedCount(JSONObject("""{"skipped":"x"}""")))
        assertEquals(0, backupSkippedCount(JSONObject("""{"skipped":-2}""")))

        assertTrue(backupMarkedIncomplete(JSONObject("""{"export_complete":false}""")))
        assertFalse(backupMarkedIncomplete(JSONObject("""{"export_complete":true}""")))
        assertFalse(backupMarkedIncomplete(JSONObject("""{}""")))

        val result = parseBackupImportResult(
            JSONObject("""{"imported_characters":2,"skipped":5}""")
        )
        assertEquals(2, result.importedCharacters)
        assertEquals(5, result.skippedCount)
        val legacy = parseBackupImportResult(JSONObject("""{"imported_characters":1}"""))
        assertEquals(1, legacy.importedCharacters)
        assertEquals(0, legacy.skippedCount)
    }

    @Test
    fun pinRulesAndHashing() {
        assertTrue(AppLock.isValidPin("1234"))
        assertTrue(AppLock.isValidPin("123456"))
        assertFalse(AppLock.isValidPin("123"))
        assertFalse(AppLock.isValidPin("1234567"))
        assertFalse(AppLock.isValidPin("12a4"))
        // 同盐同 PIN 摘要一致，换盐或换 PIN 摘要不同，且摘要不是明文。
        assertEquals(AppLock.hashPin("salt", "1234"), AppLock.hashPin("salt", "1234"))
        assertFalse(AppLock.hashPin("salt", "1234") == AppLock.hashPin("other", "1234"))
        assertFalse(AppLock.hashPin("salt", "1234").contains("1234"))
    }

    @Test
    fun versionCompareAndParse() {
        assertTrue(AppUpdate.isNewer("0.0.5", "0.0.4"))
        assertTrue(AppUpdate.isNewer("0.1.0", "0.0.9"))
        assertFalse(AppUpdate.isNewer("0.0.4", "0.0.4"))
        assertFalse(AppUpdate.isNewer("0.0.3", "0.0.4"))
        assertEquals("0.0.5", AppUpdate.extractVersion("tazai-0.0.5-build-6.apk", ""))
        assertEquals("0.1.0", AppUpdate.extractVersion("app-debug.apk", "《TA在》0.1.0 · 构建 9"))
        // 不走 GitHub REST API：解析 releases.atom 找最新版。
        val atom = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <title>《她在》0.0.6（versionCode 6）</title>
                <link rel="alternate" type="text/html"
                      href="https://github.com/ks051219/tazai/releases/tag/build-12"/>
                <content type="html">&lt;p&gt;旧版说明&lt;/p&gt;</content>
              </entry>
              <entry>
                <title>《她在》0.0.7（versionCode 7）</title>
                <link rel="alternate" type="text/html"
                      href="https://github.com/ks051219/tazai/releases/tag/build-13"/>
                <content type="html">&lt;p&gt;模型补强 &amp; 稳定&lt;/p&gt;</content>
              </entry>
              <entry>
                <title>没有版本号的发布</title>
                <link href="https://github.com/ks051219/tazai/releases/tag/build-99"/>
              </entry>
            </feed>
        """.trimIndent()
        val entries = AppUpdate.parseReleaseAtom(atom)
        assertEquals(2, entries.size)
        assertEquals("0.0.7", entries.first().versionName)
        assertEquals("build-13", entries.first().tag)
        assertTrue(entries.first().notes.contains("模型补强 & 稳定"))
        assertTrue(AppUpdate.parseReleaseAtom("not xml").isEmpty())
        // 更新说明清洗：只留人话条目，去掉构建元信息
        val cleaned = AppUpdate.cleanReleaseNotes(
            "《TA在》0.1.7（versionCode 44）\n- 修复：选项不变\n- 分支：main\n- 签名指纹 SHA-256：abc\n下载 APK 后覆盖安装即可")
        assertEquals("- 修复：选项不变", cleaned)
        assertEquals("", AppUpdate.cleanReleaseNotes(""))

        // 双通道：测试版递增、正式版高于同基础测试版、通道互不串。
        assertTrue(AppUpdate.isNewer("0.1.5-plugin.4", "0.1.5-plugin.3"))
        assertFalse(AppUpdate.isNewer("0.1.5-plugin.3", "0.1.5-plugin.4"))
        assertTrue(AppUpdate.isNewer("0.1.5", "0.1.5-plugin.9"))
        assertTrue(AppUpdate.isNewer("0.1.6-plugin.1", "0.1.5-plugin.9"))
        assertEquals(
            "0.1.5-plugin.4",
            AppUpdate.extractVersion("tazai-0.1.5-plugin.4-build-56.apk", ""),
        )
        assertEquals(
            "0.1.5-plugin.4",
            AppUpdate.extractVersion("", "《TA在》0.1.5-plugin.4 · 构建 56"),
        )
        assertEquals(
            "tazai-0.1.5-plugin.4-build-56.apk" to
                "https://github.com/ks051219/tazai/releases/download/build-56/tazai-0.1.5-plugin.4-build-56.apk",
            AppUpdate.directDownloadUrl("build-56", "0.1.5-plugin.4"),
        )
        val mixed = AppUpdate.parseReleaseAtom(
            """
            <feed>
              <entry><title>《TA在》0.1.6 · 构建 60</title>
                <link href="https://github.com/ks051219/tazai/releases/tag/build-60"/></entry>
              <entry><title>《TA在》0.1.5-plugin.5 · 构建 57</title>
                <link href="https://github.com/ks051219/tazai/releases/tag/build-57"/></entry>
              <entry><title>《TA在》0.1.5-plugin.4 · 构建 56</title>
                <link href="https://github.com/ks051219/tazai/releases/tag/build-56"/></entry>
            </feed>
            """.trimIndent(),
        )
        assertEquals("0.1.5-plugin.5", AppUpdate.latestInChannel(mixed, true)?.versionName)
        assertEquals("0.1.6", AppUpdate.latestInChannel(mixed, false)?.versionName)
        assertTrue(AppUpdate.isTestChannel("com.tazai.app.test"))
        assertFalse(AppUpdate.isTestChannel("com.tazai.app"))

        // expanded_assets 页面解析真实 APK 直链与大小，优先目标版本。
        val assetsHtml = """
            <a href="/ks051219/tazai/releases/download/build-13/tazai-0.0.7-build-13.apk">
              <span>tazai-0.0.7-build-13.apk</span></a>
            <span>14.8 MB</span>
            <a href="/ks051219/tazai/archive/refs/tags/build-13.zip">Source code</a>
        """.trimIndent()
        val asset = AppUpdate.parseExpandedAssets(assetsHtml, "0.0.7")
        assertEquals("tazai-0.0.7-build-13.apk", asset?.first)
        assertEquals(
            "https://github.com/ks051219/tazai/releases/download/build-13/tazai-0.0.7-build-13.apk",
            asset?.second,
        )
        assertTrue((asset?.third ?: 0L) > 14_000_000L)
        assertEquals(null, AppUpdate.parseExpandedAssets("<p>none</p>", "0.0.7"))

        // 资产页读不到时按命名规则拼直链；不合规则不乱拼。
        assertEquals(
            "tazai-0.0.7-build-13.apk" to
                "https://github.com/ks051219/tazai/releases/download/build-13/tazai-0.0.7-build-13.apk",
            AppUpdate.directDownloadUrl("build-13", "0.0.7"),
        )
        assertEquals(null, AppUpdate.directDownloadUrl("v0.0.7", "0.0.7"))

        // 启动检查缓存 6 小时内有效，过期/未来时间不算新鲜。
        val now = 1_000_000_000L
        assertTrue(AppUpdate.isCacheFresh(now - 60_000L, now))
        assertFalse(AppUpdate.isCacheFresh(now - 7 * 60 * 60 * 1000L, now))
        assertFalse(AppUpdate.isCacheFresh(0L, now))
        assertFalse(AppUpdate.isCacheFresh(now + 60_000L, now))
    }


    @Test
    fun summarySkipsSectionHeadings() {
        assertEquals(
            "长发及腰，笑起来有酒窝。",
            cleanCharacterSummary("【外貌】长发及腰，笑起来有酒窝。【性格】嘴硬心软。"),
        )
        assertEquals(
            "住在海边小镇的插画师。",
            cleanCharacterSummary("【外貌】", "【外貌】\n住在海边小镇的插画师。\n【性格】开朗。"),
        )
        assertEquals("花店老板", cleanCharacterSummary("花店老板"))
        assertEquals(
            "清冷，熟了之后很粘人",
            cleanCharacterSummary("性格：清冷，熟了之后很粘人"),
        )
        val card = JSONObject(
            """{"data":{"name":"小满","description":"【外貌】短发，眼睛弯弯的。\n【性格】开朗。"}}"""
        )
        assertEquals("短发，眼睛弯弯的。", CardFile.previewSummary(card))
    }

    @Test
    fun growthTextsAlignWithRelationship() {
        val lover = alignedGrowthTexts("恋人", "还不熟", "还有防备", "很少主动")
        assertEquals("很亲近", lover.closeness)
        assertEquals("愿意说心里话", lover.trust)
        assertEquals("常主动找你", lover.initiative)
        // 后端程度更高时不往下压；陌生人不抬。
        assertEquals(
            "亲密无间",
            alignedGrowthTexts("恋人", "亲密无间", "无话不谈", "总想找你说话").closeness,
        )
        assertEquals(
            "还不熟",
            alignedGrowthTexts("陌生人", "还不熟", "还有防备", "很少主动").closeness,
        )
        assertEquals("恋人 · 很亲近", alignedStatusLine("恋人", "恋人 · 还不熟", ""))
    }

    @Test
    fun englishErrorsBecomeChinese() {
        val coroutine = chineseErrorText(
            "The coroutine scope left the composition", "操作失败。",
        )
        assertTrue(coroutine.contains("页面刚切换"))
        assertFalse(coroutine.contains("coroutine"))
        assertEquals("操作失败。", chineseErrorText("Something went wrong", "操作失败。"))
        assertEquals("保存失败。", chineseErrorText("保存失败。", "操作失败。"))
        assertEquals(
            "保存失败。",
            chineseErrorText("保存失败。(IllegalStateException: boom)", "操作失败。"),
        )
    }

    @Test
    fun theaterChoicesKeepBackendLines() {
        val start = parseTheaterStart(
            JSONObject(
                """{"session_id":1,"title":"雨夜","level":"L1","opening":"她站在屋檐下。",
                    "choices":["把伞往她那边倾过去","问她冷不冷，要不要喝热的"]}"""
            )
        )
        assertEquals(
            listOf("把伞往她那边倾过去", "问她冷不冷，要不要喝热的"),
            start.choices,
        )
        // 后端若改成对象数组，具体台词照样原样读出来。
        val reply = parseTheaterReply(
            JSONObject(
                """{"reply":"她笑了。","choices":[{"text":"握住她冰凉的手"},
                    {"line":"把热奶茶塞进她掌心"}]}"""
            )
        )
        assertEquals(listOf("握住她冰凉的手", "把热奶茶塞进她掌心"), reply.choices)
        assertTrue(
            parseTheaterScene(
                JSONObject(
                    """{"id":"card_opening","title":"卡片开场","level":"L0",
                        "locked":false,"is_card_opening":true}"""
                )
            ).isCardOpening
        )
        assertFalse(
            parseTheaterScene(
                JSONObject("""{"id":"preset_1","title":"预设","level":"L0"}""")
            ).isCardOpening
        )
    }

    @Test
    fun worldEntryLevelIsNormalizedForDisplay() {
        val entry = parseWorldEntry(
            JSONObject(
                """{"id":1,"character_id":2,"keywords":["雨夜","打雷"],
                    "content":"怕打雷","level":"l2","enabled":1}"""
            )
        )
        assertEquals("雨夜,打雷", entry.keywords)
        assertEquals("L2", entry.level)
        assertEquals("只在剧场", levelLabel(entry.level))
        assertTrue(entry.enabled)
        // 深触发字段（0.0.23）
        val deep = parseWorldEntry(
            JSONObject(
                """{"id":2,"character_id":2,"keywords":"雨夜","secondary_keywords":"打雷",
                    "content":"怕打雷","level":"L0","enabled":true,
                    "is_constant":true,"probability":50,"depth":2}"""
            )
        )
        assertEquals("打雷", deep.secondaryKeywords)
        assertTrue(deep.isConstant)
        assertEquals(50.0, deep.probability, 0.001)
        assertEquals(2, deep.depth)
        // 续演台词与身份（0.0.23）
        val resumed = parseTheaterStart(
            JSONObject(
                """{"session_id":9,"title":"市集","level":"L0","opening":"",
                    "persona_name":"陈主管",
                    "lines":[{"id":1,"role":"assistant","content":"你来了。"}],
                    "choices":["你认真的？"]}"""
            )
        )
        assertEquals("陈主管", resumed.personaName)
        assertEquals(1, resumed.lines.size)
    }

    @Test
    fun memoryFourLayersAndLegacyCompat() {
        val four = parseMemories(
            JSONObject(
                """{"quick":[{"id":1,"content":"刚聊到雨"}],
                    "long_term":[{"id":2,"content":"怕打雷"}],
                    "fading":[{"id":3,"content":"上周的电影"}],
                    "archived":[{"id":4,"content":"很久以前的事"}]}"""
            )
        )
        assertEquals("刚聊到雨", four.quick.single().content)
        assertEquals("怕打雷", four.longTerm.single().content)
        assertEquals("上周的电影", four.fading.single().content)
        assertEquals("很久以前的事", four.archived.single().content)
        assertFalse(four.isEmpty)

        // 旧三层字段：strong 进长期，forgotten 进归档，缺层为空不崩。
        val legacy = parseMemories(
            JSONObject(
                """{"strong":[{"id":1,"content":"记得牢"}],
                    "forgotten":[{"id":2,"content":"已淡忘"}]}"""
            )
        )
        assertEquals("记得牢", legacy.longTerm.single().content)
        assertEquals("已淡忘", legacy.archived.single().content)
        assertTrue(legacy.quick.isEmpty())
        assertTrue(legacy.fading.isEmpty())
        assertTrue(parseMemories(JSONObject("{}")).isEmpty)
    }

    @Test
    fun customStatusFieldParsing() {
        val field = parseCustomStatusField(
            JSONObject(
                """{"id":7,"character_id":3,"label":"心情","value":"有点想你",
                    "enabled":1,"level":"l2"}"""
            )
        )
        assertEquals(7L, field.id)
        assertEquals(3L, field.characterId)
        assertEquals("心情", field.label)
        assertTrue(field.enabled)
        assertEquals("L2", field.level)
        assertEquals("L0", normalizeLevel("bogus"))

        val list = parseCustomStatusFields(
            """[{"id":1,"character_id":3,"label":"地点","value":"花店",
                "enabled":false,"level":"L0"}]"""
        )
        assertEquals(1, list.size)
        assertFalse(list.single().enabled)
        assertTrue(parseCustomStatusFields("not json").isEmpty())
        assertTrue(parseCustomStatusFields("").isEmpty())
    }

    @Test
    fun cardPreviewToleratesOddShapes() {
        val v2 = JSONObject(
            """{"data":{"name":"小满","description":"{{char}} 是花店老板。\n第二行"}}"""
        )
        assertEquals("小满", CardFile.previewName(v2))
        assertEquals("是花店老板。", CardFile.previewSummary(v2))
        // 字段是对象/缺失时预览不崩，给兜底文案。
        val odd = JSONObject("""{"data":{"name":{"x":1},"description":[1,2]}}""")
        assertEquals("未命名角色", CardFile.previewName(odd))
        assertEquals("", CardFile.previewSummary(odd))
        assertEquals("未命名角色", CardFile.previewName(JSONObject("{}")))
    }

    @Test
    fun modelProfileParsing() {
        assertEquals("deepseek-flash", DEFAULT_MODEL_NAME)
        val profile = parseModelProfile(
            JSONObject(
                """{"id":3,"name":"DeepSeek","base_url":"https://api.deepseek.com/v1",
                    "model":"deepseek-flash","api_key_masked":"sk-…1234",
                    "api_key_set":true,"is_primary":true,"is_fallback":false}"""
            )
        )
        assertEquals(3L, profile.id)
        assertEquals("deepseek-flash", profile.model)
        assertEquals("sk-…1234", profile.apiKeyMasked)
        assertTrue(profile.apiKeySet)
        assertTrue(profile.isPrimary)
        assertFalse(profile.isFallback)

        // 没填密钥、字段缺失也不崩；列表容忍包装形状。
        val bare = parseModelProfile(JSONObject("""{"id":4,"name":"本地"}"""))
        assertFalse(bare.apiKeySet)
        assertEquals("", bare.apiKeyMasked)
        val wrapped = parseModelProfiles(
            """{"profiles":[{"id":1,"name":"主","is_primary":1},
                {"id":2,"name":"备","is_fallback":"true"}]}"""
        )
        assertEquals(2, wrapped.size)
        assertTrue(wrapped[0].isPrimary)
        assertTrue(wrapped[1].isFallback)
        assertTrue(parseModelProfiles("not json").isEmpty())
        assertTrue(parseModelProfiles("").isEmpty())
    }

    @Test
    fun modelNamesParsing() {
        // OpenAI 式 {data:[{id}]}、裸字符串数组、{models:[...]} 都能读，去重保序。
        assertEquals(
            listOf("deepseek-flash", "deepseek-reasoner"),
            parseModelNames(
                """{"data":[{"id":"deepseek-flash"},{"id":"deepseek-reasoner"},
                    {"id":"deepseek-flash"},{"id":"  "}]}"""
            ),
        )
        assertEquals(listOf("a", "b"), parseModelNames("""["a"," b ","a"]"""))
        assertEquals(
            listOf("x"),
            parseModelNames("""{"models":[{"name":"x"}]}"""),
        )
        assertTrue(parseModelNames("{}").isEmpty())
        assertTrue(parseModelNames("not json").isEmpty())
    }

    @Test
    fun modelTestResultIsChinese() {
        val ok = parseModelTestResult(
            """{"ok":true,"model":"deepseek-flash","latency_ms":1234}"""
        )
        assertTrue(ok.ok)
        assertTrue(ok.message.contains("连接正常"))
        assertTrue(ok.message.contains("deepseek-flash"))

        // 后端中文原样用；空体 200 视为连接正常。
        assertEquals(
            "连接正常，模型可用。",
            parseModelTestResult("""{"success":true,"message":"连接正常，模型可用。"}""").message,
        )
        assertTrue(parseModelTestResult("").ok)

        // 英文报错翻成中文人话，不把原文甩给用户。
        val badKey = parseModelTestResult(
            """{"ok":false,"message":"401 Unauthorized: invalid api key"}"""
        )
        assertFalse(badKey.ok)
        assertTrue(badKey.message.contains("密钥"))
        assertFalse(badKey.message.contains("Unauthorized"))
        val noModel = parseModelTestResult(
            """{"ok":false,"error":{"code":"model_not_found","message":"model not found"}}"""
        )
        assertTrue(noModel.message.contains("模型名"))
        assertTrue(modelErrorChinese("request timed out").contains("等太久"))
        assertEquals("后端中文提示。", modelErrorChinese("后端中文提示。"))
    }

    @Test
    fun modelTestFailureKindsAreHumanWithoutCodes() {
        // 0.2.2：测连接失败按 kind 给人话，四类分得清、不报错误码。
        val cases = mapOf(
            "auth" to "密钥不对",
            "balance" to "余额不足",
            "unreachable" to "接口连不上",
            "network" to "网络没通",
            "no_key" to "还没填密钥",
        )
        for ((kind, needle) in cases) {
            val r = parseModelTestResult(
                "{\"ok\":false,\"kind\":\"$kind\"," +
                    "\"message\":\"上游状态 401：invalid api key\"}"
            )
            assertFalse(r.ok)
            assertTrue("$kind: ${r.message}", r.message.contains(needle))
            assertFalse(r.message.contains("401"))
            assertFalse(r.message.contains("invalid"))
        }
        // 余额优先于限流：429 夹 insufficient_quota 是余额问题不是太频繁。
        assertTrue(
            modelErrorChinese("429 insufficient_quota: exceeded your quota")
                .contains("余额")
        )
        assertTrue(modelErrorChinese("402 Insufficient Balance").contains("余额"))
        // 旧后端中文里夹的状态码括号剥掉，人话保留。
        val stripped = modelErrorChinese("密钥不对，这次没有发成功。（上游状态 401：invalid）")
        assertTrue(stripped.contains("密钥不对"))
        assertFalse(stripped.contains("401"))
        assertFalse(stripped.contains("invalid"))
    }

    @Test
    fun logTextIsSanitized() {
        // 密钥/令牌/密码形状一律抹掉，排查信息（事件、计数、id）保留。
        val raw = "backup_import_failed api_key=sk-abcdefgh12345678 " +
            "Authorization: Bearer abc.def-123 " +
            "\"token\":\"tok-secret-999\" password=hunter2 " +
            "url=https://example.com/v1?access_token=zzz999&model=deepseek-flash"
        val clean = sanitizeLogText(raw)
        assertFalse(clean.contains("sk-abcdefgh"))
        assertFalse(clean.contains("abc.def-123"))
        assertFalse(clean.contains("tok-secret-999"))
        assertFalse(clean.contains("hunter2"))
        assertFalse(clean.contains("zzz999"))
        assertTrue(clean.contains("backup_import_failed"))
        assertTrue(clean.contains("model=deepseek-flash"))
        // 普通日志原样保留：时间、事件、人数、角色 id 不误伤。
        val normal = "2026-12-28 [INFO] characters.load 角色列表返回 3 位 ids=[1, 2, 3]"
        assertEquals(normal, sanitizeLogText(normal))
    }

    @Test
    fun characterItemParseNeverDropsWholeList() {
        // 回归：0.0.12 简介清洗正则在安卓 ICU 抛错，全部角色解析失败消失。
        // 备份样本形状（蒋娜/沈清岚）与怪字段都必须解析出角色，绝不抛错。
        val jiangna = parseCharacterItem(JSONObject(
            """{"id":1,"name":"蒋娜","age":35,"summary":"短视频运营","avatar_path":"",
            "relationship":"暧昧","address_term":"你","status_line":"挺亲近的",
            "has_theater_opening":false,"theater_opening_level":"L0"}"""))
        assertEquals(1L, jiangna.id)
        assertEquals("蒋娜", jiangna.name)
        val shen = parseCharacterItem(JSONObject(
            """{"id":2,"name":"沈清岚","age":18,"summary":"【外貌】","avatar_path":"",
            "relationship":"陌生人","address_term":"你","status_line":"还不熟",
            "has_theater_opening":true,"theater_opening_level":"L2"}"""))
        assertEquals(2L, shen.id)
        assertFalse(shen.summary.contains("外貌"))
        // null/数字/对象等怪字段只降级，不抛错。
        val weird = parseCharacterItem(JSONObject(
            """{"id":3,"name":null,"age":"x","summary":{"a":1},"avatar_path":123,
            "relationship":null,"address_term":null,"status_line":null}"""))
        assertEquals(3L, weird.id)
        assertTrue(weird.name.isNotBlank())
        // 宏占位简介清洗不抛错。
        assertTrue(cleanCharacterSummary("{{char}} 是短视频运营。").contains("短视频运营"))
    }
    @Test
    fun routineAndAnniversaryParseTolerant() {
        // 0.0.17 新字段正常解析；缺字段/坏形状降级为空，绝不抛错拖死列表
        val item = parseCharacterItem(JSONObject(
            """{"id":3,"name":"小满","relationship":"朋友","routine_status":"在看剧","days_together":31}"""
        ))
        assertEquals("在看剧", item.routineStatus)
        assertEquals(31, item.daysTogether)
        val legacy = parseCharacterItem(JSONObject("""{"id":4,"name":"旧角色"}"""))
        assertEquals("", legacy.routineStatus)
        assertEquals(null, legacy.daysTogether)

        val info = parseAnniversaryInfo(JSONObject(
            """{"anniversaries":[
                {"id":1,"character_id":3,"title":"第一次见面","month":12,"day":28,"is_today":true},
                {"id":2,"character_id":3,"title":"","month":1,"day":1},
                {"id":3,"character_id":3,"title":"坏日期","month":13,"day":40}
            ],"met_date":"2026-11-28","days_together":31}"""
        ))
        assertEquals(1, info.anniversaries.size)
        assertEquals("12月28日", info.anniversaries[0].dateLabel)
        assertTrue(info.anniversaries[0].isToday)
        assertEquals(31, info.daysTogether)
        assertTrue(parseAnniversaryInfo(JSONObject("{}")).anniversaries.isEmpty())
    }

    @Test
    fun stageAndRelationshipEventsParseTolerant() {
        // 0.0.18 阶段字段正常解析；缺字段降级为初识空文案，不抛错
        val detail = parseCharacterDetail(JSONObject(
            """{"id":5,"name":"阿竹","relationship":"恋人","stage":3,"stage_name":"交心",
            "stage_unlock_text":"愿意说秘密","stage_next_hint":"再专属一点"}"""
        ))
        assertEquals(3, detail.stage)
        assertEquals("交心", detail.stageName)
        val legacy = parseCharacterDetail(JSONObject("""{"id":6,"name":"旧角色"}"""))
        assertEquals(0, legacy.stage)
        assertEquals("", legacy.stageName)

        val events = parseRelationshipEvents(JSONObject(
            """{"events":[
                {"id":1,"from_stage":1,"to_stage":3,"note":"你们走到了交心","created_at":"2026-12-28T00:00:00Z"},
                {"id":2,"from_stage":0,"to_stage":1,"note":""}
            ]}"""
        ))
        assertEquals(1, events.size)
        assertEquals(3, events[0].toStage)
        assertTrue(parseRelationshipEvents(JSONObject("{}")).isEmpty())

        val scene = parseTheaterScene(JSONObject(
            """{"id":"date_cooking","title":"一起做饭","level":"L0","locked":true,
            "lock_reason":"再亲近一点","min_stage":2,"category":"date"}"""
        ))
        assertEquals(2, scene.minStage)
        assertEquals("date", scene.category)
        assertTrue(scene.locked)
    }

    @Test
    fun timeSeparatorWechatStyle() {
        // 北京时间 2026-12-28 22:00 = UTC 14:00
        val now = parseMessageTimeMillis("2026-12-28T14:00:00.000Z")!!
        val first = parseMessageTimeMillis("2026-12-28T13:00:00.000Z")!! // 北京 21:00
        assertEquals("今天 21:00", timeSeparatorLabel(null, first, now))
        // 间隔 10 分钟不显示
        val soon = first + 10 * 60 * 1000L
        assertEquals(null, timeSeparatorLabel(first, soon, now))
        // 间隔超过 30 分钟显示
        val later = first + 31 * 60 * 1000L
        assertEquals("今天 21:31", timeSeparatorLabel(first, later, now))
        // 昨天 / 更早 / 跨年
        val yesterday = parseMessageTimeMillis("2026-12-27T14:30:00.000Z")!!
        assertEquals("昨天 22:30", timeSeparatorLabel(null, yesterday, now))
        val earlier = parseMessageTimeMillis("2026-12-20T02:05:00.000Z")!!
        assertEquals("12月20日 10:05", timeSeparatorLabel(null, earlier, now))
        val lastYear = parseMessageTimeMillis("2024-12-31T16:00:00.000Z")!!
        assertEquals("2025年1月1日 00:00", timeSeparatorLabel(null, lastYear, now))
        // 跨天即使间隔短也显示
        val beforeMidnight = parseMessageTimeMillis("2026-12-27T15:50:00.000Z")!! // 北京 23:50
        val afterMidnight = parseMessageTimeMillis("2026-12-27T16:10:00.000Z")!! // 北京次日 00:10
        assertEquals("今天 00:10", timeSeparatorLabel(beforeMidnight, afterMidnight, now))
        assertEquals(null, timeSeparatorLabel(null, null, now))
        assertEquals(null, parseMessageTimeMillis(""))
    }

    @Test
    fun statusCapsuleFitsFiveChineseCharsAndScrollsBeyond() {
        // 5 个中文字符（12sp，0.1.15 列表压扁）必须完整放下：内宽 >= 5*12*fontScale。
        for (scale in listOf(0.85f, 1.0f, 1.15f, 1.3f)) {
            val inner = statusCapsuleInnerWidthDp(scale)
            assertTrue(
                "fontScale=$scale inner=$inner",
                inner >= 5 * 12f * scale,
            )
            assertEquals(inner + 12f, statusCapsuleWidthDp(scale), 0.01f)
        }
        // 不超出不滚动，超出才滚动且距离等于超出量。
        assertEquals(0f, statusCapsuleOverflowPx(60, 67f), 0.01f)
        assertEquals(0f, statusCapsuleOverflowPx(67, 67f), 0.01f)
        assertEquals(33f, statusCapsuleOverflowPx(100, 67f), 0.01f)
    }

    @Test
    fun theaterParagraphSplitsNarrationAndDialogueInSameParagraph() {
        // 同段混合：括号旁白 + 「」台词，台词不再被误认旁白。
        val mixed = splitTheaterParagraph("（把书递过去。）「你来看这本。」")
        assertEquals(2, mixed.size)
        assertEquals(TheaterSegmentKind.NARRATION, mixed[0].kind)
        assertEquals("（把书递过去。）", mixed[0].text)
        assertEquals(TheaterSegmentKind.DIALOGUE, mixed[1].kind)
        assertEquals("「你来看这本。」", mixed[1].text)
        // 纯旁白 / 纯台词 / 无标记正文
        assertEquals(
            listOf(TheaterSegment(TheaterSegmentKind.NARRATION, "（她笑了笑。）")),
            splitTheaterParagraph("（她笑了笑。）"),
        )
        assertEquals(
            listOf(TheaterSegment(TheaterSegmentKind.DIALOGUE, "「嗯，认真的。」")),
            splitTheaterParagraph("「嗯，认真的。」"),
        )
        assertEquals(
            listOf(TheaterSegment(TheaterSegmentKind.PLAIN, "夜色慢慢沉下来。")),
            splitTheaterParagraph("夜色慢慢沉下来。"),
        )
        // 台词在前、旁白在后，中间正文保留
        val reversed = splitTheaterParagraph("「走吧。」她站起身。（拎起包。）")
        assertEquals(
            listOf(
                TheaterSegmentKind.DIALOGUE,
                TheaterSegmentKind.PLAIN,
                TheaterSegmentKind.NARRATION,
            ),
            reversed.map { it.kind },
        )
    }

    @Test
    fun theaterParagraphNestedQuotesAndUnclosedAreTolerant() {
        // 台词里嵌『』、旁白里嵌「」：内层原样保留，不切碎。
        val nested = splitTheaterParagraph("「他说『明天见』，就走了。」")
        assertEquals(1, nested.size)
        assertEquals(TheaterSegmentKind.DIALOGUE, nested[0].kind)
        val inNarration = splitTheaterParagraph("（她想起那句「别走」，停了停。）「……算了。」")
        assertEquals(2, inNarration.size)
        assertEquals(TheaterSegmentKind.NARRATION, inNarration[0].kind)
        assertEquals(TheaterSegmentKind.DIALOGUE, inNarration[1].kind)
        // 同类括号嵌套按深度配对
        val deep = splitTheaterParagraph("（她（小声）说。）「好。」")
        assertEquals(2, deep.size)
        assertEquals("（她（小声）说。）", deep[0].text)
        // 未闭合容错到段尾，不丢字
        val unclosed = splitTheaterParagraph("（她转过身，声音放轻")
        assertEquals(1, unclosed.size)
        assertEquals(TheaterSegmentKind.NARRATION, unclosed[0].kind)
        assertEquals("（她转过身，声音放轻", unclosed[0].text)
        // 星号动作是旁白；落单星号按正文
        assertEquals(
            TheaterSegmentKind.NARRATION,
            splitTheaterParagraph("*她笑了*")[0].kind,
        )
        assertEquals(
            TheaterSegmentKind.PLAIN,
            splitTheaterParagraph("3 * 5")[0].kind,
        )
    }

    @Test
    fun journalGridColumnsAdaptToWidthAndFontScale() {
        assertEquals(3, journalGridColumns(360f, 1.0f))
        assertEquals(3, journalGridColumns(412f, 1.15f))
        // 小屏两格
        assertEquals(2, journalGridColumns(320f, 1.0f))
        // 系统字号调大两格
        assertEquals(2, journalGridColumns(360f, 1.3f))
        assertEquals(2, journalGridColumns(412f, 1.5f))
    }
    @Test
    fun statusNumericWithNoteStillBar() {
        // 0.1.0 前置修复：带尾注也成条，尾注保留
        val withNote = parseStatusNumeric("82/100（本轮 0：交易进行中）")
        assertEquals(82, withNote?.first)
        assertEquals("（本轮 0：交易进行中）", withNote?.second)
        assertEquals(15, parseStatusNumeric("15/100")?.first)
        assertEquals("", parseStatusNumeric("15/100")?.second)
        assertEquals(62, parseStatusNumeric("62")?.first)
        assertEquals(40, parseStatusNumeric("40（有点累）")?.first)
        // 文字值不成条；超范围纯数字不成条
        assertEquals(null, parseStatusNumeric("暂无"))
        assertEquals(null, parseStatusNumeric("2026"))
        assertEquals(null, parseStatusNumeric("周期第20天"))
        // 0.1.1：6/10 也成条（60%），显示保留原分数
        assertEquals(60, parseStatusNumeric("6/10")?.first)
        assertEquals("6/10", parseStatusNumeric("6/10")?.second)
        assertEquals("6/10 （有点热）", parseStatusNumeric("6/10（有点热）")?.second)
    }

    @Test
    fun importPreviewParsesWarningsAndCounts() {
        val preview = parseImportPreview(
            org.json.JSONObject(
                """{"name":"沈清岚","summary":"调香师","description_len":1200,
                "has_opening":true,"opening_preview":"你来了","alternate_greetings":2,
                "world_entries":5,"world_entry_levels":{"L0":3,"L1":1,"L2":1},
                "regex_rules":4,"status_fields":["心情","调教"],
                "system_prompt":"指令","system_prompt_warnings":["有风险"],
                "post_history_instructions":"","post_history_warnings":[]}"""
            )
        )
        assertEquals("沈清岚", preview.name)
        assertEquals(3, preview.worldDaily)
        assertEquals(2, preview.worldTheater)
        assertEquals(listOf("心情", "调教"), preview.statusFields)
        assertEquals(listOf("有风险"), preview.systemPromptWarnings)
        assertEquals("", preview.postHistory)
    }

    @Test
    fun importPreviewStatusSourceAndWeatherStatusParse() {
        val preview = parseImportPreview(
            org.json.JSONObject(
                """{"name":"张奇奇","world_entries":0,"status_fields":["服从","亲密"],
                "status_source":"card","status_note":"识别到卡自带状态栏"}"""
            )
        )
        assertEquals(0, preview.worldEntries)
        assertEquals("card", preview.statusSource)
        assertEquals("识别到卡自带状态栏", preview.statusNote)
        val settings = com.tazai.app.data.parseSettings(
            org.json.JSONObject(
                """{"user_city":"泉州","weather_status":[
                {"city":"泉州","ok":true,"text":"多云，约 14°C","error":"","at":"2026-12-29T02:45:00Z"},
                {"city":"惠安县","ok":false,"text":"","error":"没找到这个城市","at":"2026-12-29T02:45:00Z"}]}"""
            )
        )
        assertEquals(2, settings.weatherStatus.size)
        assertEquals(true, settings.weatherStatus[0].ok)
        assertEquals("没找到这个城市", settings.weatherStatus[1].error)
    }

    @Test
    fun asteriskMarkersStrippedWithoutHurtingNormalText() {
        // B批兜底：成对星号去标记留文字
        assertEquals("她笑了", stripAsteriskMarkers("*她笑了*"))
        assertEquals("她笑了", stripAsteriskMarkers("**她笑了**"))
        assertEquals("（她笑了）「嗯」", stripAsteriskMarkers("（*她笑了*）「嗯」"))
        assertEquals("现场：玄关", stripAsteriskMarkers("*现场：玄关*"))
        // 不误伤：乘法、落单、带空格的星号原样保留
        assertEquals("3*4=12", stripAsteriskMarkers("3*4=12"))
        assertEquals("3 * 5", stripAsteriskMarkers("3 * 5"))
        assertEquals("* 还没写完", stripAsteriskMarkers("* 还没写完"))
        assertEquals("没有星号", stripAsteriskMarkers("没有星号"))
        // 段内切分：星号旁白不带标记显示，** 也不错配
        val seg = splitTheaterParagraph("*她低头笑了*「嗯。」")
        assertEquals(TheaterSegmentKind.NARRATION, seg[0].kind)
        assertEquals("她低头笑了", seg[0].text)
        val seg2 = splitTheaterParagraph("**她低头笑了**")
        assertEquals(1, seg2.size)
        assertEquals("她低头笑了", seg2[0].text)
    }

    @Test
    fun greetingLockedParsesAndPreviewFollowsSelection() {
        val locked = parseTheaterGreeting(
            JSONObject("""{"index":14,"preview":"原文不该露","locked":true}"""), 0,
        )
        assertEquals(14, locked.index)
        assertTrue(locked.locked)
        val open = parseTheaterGreeting(
            JSONObject("""{"index":0,"preview":"玄关的灯坏了"}"""), 9,
        )
        assertEquals(0, open.index)
        assertFalse(open.locked)
        val greetings = listOf(open, locked, TheaterGreeting(2, "厨房里飘着粥香"))
        // 预览跟随所选；锁定只显示遮蔽文案；选不到用 fallback
        assertEquals("厨房里飘着粥香", greetingPreviewText(greetings, 2, "默认"))
        assertEquals(
            "含剧场级内容",
            greetingPreviewText(greetings, 14, "默认"),
        )
        assertEquals("默认", greetingPreviewText(greetings, 99, "默认"))
        assertEquals("默认", greetingPreviewText(emptyList(), 0, "默认"))
    }

    @Test
    fun regexImportMessageCountsUnsupported() {
        assertEquals("导入了 3 条规则。", regexImportMessage(3, 0, 0))
        assertEquals(
            "导入了 3 条规则，跳过 1 条（重复或读不懂的）。",
            regexImportMessage(3, 1, 0),
        )
        assertEquals(
            "导入了 3 条规则，其中 2 条语法不支持（如环视），已保存但不会生效。",
            regexImportMessage(3, 0, 2),
        )
        assertEquals(
            "导入了 3 条规则，跳过 1 条（重复或读不懂的），" +
                "其中 2 条语法不支持（如环视），已保存但不会生效。",
            regexImportMessage(3, 1, 2),
        )
    }

    @Test
    fun characterDetailAddressTermAndOpeningsParse() {
        // 0.1.4 新字段正常解析：手动称呼标记、主开场、备选全文数组。
        val manual = parseCharacterDetail(JSONObject(
            """{"id":1,"name":"小满","address_term":"阿 Shawn","address_term_manual":true,
            "theater_opening":"雨夜，她推开门。","alternate_greetings":["清晨的厨房。","车站重逢。"]}"""
        ))
        assertTrue(manual.addressTermManual)
        assertEquals("阿 Shawn", manual.addressTerm)
        assertEquals("雨夜，她推开门。", manual.theaterOpening)
        assertEquals(listOf("清晨的厨房。", "车站重逢。"), manual.alternateGreetings)
        // 手动称呼才回填输入框。
        assertEquals("阿 Shawn", addressTermInputValue(manual))

        // 自动称呼：输入框留空，绝不把自动值回填提交误置手动标记。
        val auto = parseCharacterDetail(JSONObject(
            """{"id":2,"name":"小满","address_term":"Shawn","address_term_manual":false}"""
        ))
        assertFalse(auto.addressTermManual)
        assertEquals("", addressTermInputValue(auto))

        // 旧后端缺字段：默认自动称呼、无开场，不抛错。
        val legacy = parseCharacterDetail(JSONObject("""{"id":3,"name":"小满"}"""))
        assertFalse(legacy.addressTermManual)
        assertEquals("", legacy.theaterOpening)
        assertEquals(emptyList<String>(), legacy.alternateGreetings)
        assertEquals("", addressTermInputValue(legacy))

        // 怪形状容错：manual 数字/字符串、备选非数组/混怪元素只降级不抛错。
        val weird = parseCharacterDetail(JSONObject(
            """{"id":4,"name":"小满","address_term_manual":1,"theater_opening":123,
            "alternate_greetings":["好。",null,{"a":1},"","  ",42]}"""
        ))
        assertTrue(weird.addressTermManual)
        assertEquals("123", weird.theaterOpening)
        assertEquals(listOf("好。", "42"), weird.alternateGreetings)
        val notArray = parseCharacterDetail(JSONObject(
            """{"id":5,"name":"小满","address_term_manual":"yes","alternate_greetings":"x"}"""
        ))
        assertTrue(notArray.addressTermManual)
        assertEquals(emptyList<String>(), notArray.alternateGreetings)
        assertEquals(emptyList<String>(), parseAlternateGreetings(null))
        assertEquals(listOf("甲"), parseAlternateGreetings(JSONArray("""["甲",null]""")))
    }

    @Test
    fun openingsMergeSplitEditDelete() {
        // 合并：主开场在前、备选依次在后，空白条目不进列表。
        assertEquals(
            listOf("主", "备一", "备二"),
            mergeOpenings("主", listOf("备一", "", "备二")),
        )
        assertEquals(listOf("备一"), mergeOpenings("", listOf("备一")))
        assertEquals(emptyList<String>(), mergeOpenings("", emptyList()))

        // 拆分回全量写字段；空列表两边都空。
        val split = splitOpenings(listOf("主", "备一", "备二"))
        assertEquals("主", split.theaterOpening)
        assertEquals(listOf("备一", "备二"), split.alternateGreetings)
        val emptySplit = splitOpenings(emptyList())
        assertEquals("", emptySplit.theaterOpening)
        assertEquals(emptyList<String>(), emptySplit.alternateGreetings)

        // 删主开场：下一条顶到第一位，拆分后成为新主开场。
        val afterDeleteMain = removeOpening(listOf("主", "备一", "备二"), 0)
        assertEquals(listOf("备一", "备二"), afterDeleteMain)
        assertEquals("备一", splitOpenings(afterDeleteMain).theaterOpening)
        assertEquals(listOf("备二"), splitOpenings(afterDeleteMain).alternateGreetings)
        // 删备选/删光/越界。
        assertEquals(listOf("主", "备二"), removeOpening(listOf("主", "备一", "备二"), 1))
        assertEquals(emptyList<String>(), removeOpening(listOf("主"), 0))
        assertEquals(listOf("主"), removeOpening(listOf("主"), 5))
        assertEquals(listOf("主"), removeOpening(listOf("主"), -1))

        // 编辑替换与越界保护。
        assertEquals(
            listOf("主", "改过的备一"),
            replaceOpening(listOf("主", "备一"), 1, "改过的备一"),
        )
        assertEquals(listOf("主"), replaceOpening(listOf("主"), 3, "x"))

        // 请求组装：theater_opening + alternate_greetings 数组全量透传。
        val fields = openingUpdateFields(listOf("主", "备一", "备二"))
        assertEquals("主", fields.getString("theater_opening"))
        val arr = fields.getJSONArray("alternate_greetings")
        assertEquals(2, arr.length())
        assertEquals("备一", arr.getString(0))
        assertEquals("备二", arr.getString(1))
        val cleared = openingUpdateFields(emptyList())
        assertEquals("", cleared.getString("theater_opening"))
        assertEquals(0, cleared.getJSONArray("alternate_greetings").length())

        // 预览：空白折叠 + 截断省略号。
        assertEquals("雨夜 她推开门", openingPreview("雨夜\n  她推开门"))
        assertEquals("短", openingPreview("短"))
        val long = openingPreview("字".repeat(100))
        assertEquals(81, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test
    fun streamingSettingsAndTruncatedParsing() {
        // 0.1.12 流式：默认开，关掉透传；断流标记透传（构建重试）。
        assertEquals(true, parseSettings(JSONObject("{}")).streamingEnabled)
        assertEquals(false, parseSettings(
            JSONObject("{\"streaming_enabled\":false}")).streamingEnabled)
        val reply = parseTheaterReply(JSONObject(
            "{\"reply\":\"半句\",\"choices\":[],\"stream_truncated\":true}"))
        assertEquals(true, reply.streamTruncated)
        assertEquals(false, parseTheaterReply(
            JSONObject("{\"reply\":\"整句\",\"choices\":[]}")).streamTruncated)
    }

    @Test
    fun problemBatch0114Parsing() {
        // 温度：null=服务商默认，有值透传并钳位。
        assertEquals(null, parseModelProfile(
            JSONObject("{\"id\":1,\"temperature\":null}")).temperature)
        assertEquals(0.8, parseModelProfile(
            JSONObject("{\"id\":1,\"temperature\":0.8}")).temperature!!, 0.001)
        assertEquals(2.0, parseModelProfile(
            JSONObject("{\"id\":1,\"temperature\":9}")).temperature!!, 0.001)
        // 安静时段/天气开关：默认关/开，值透传。
        val d = parseSettings(JSONObject("{}"))
        assertEquals(false, d.quietHoursEnabled)
        assertEquals(23, d.quietHoursStart)
        assertEquals(true, d.weatherEnabled)
        val q = parseSettings(JSONObject(
            "{\"quiet_hours_enabled\":true,\"quiet_hours_start\":22," +
                "\"quiet_hours_end\":7,\"weather_enabled\":false}"))
        assertEquals(true, q.quietHoursEnabled)
        assertEquals(22, q.quietHoursStart)
        assertEquals(7, q.quietHoursEnd)
        assertEquals(false, q.weatherEnabled)
    }

    @Test
    fun theaterLevelParsing() {
        // 没装：设置/偏好剧场级状态为假，入口据此隐藏。
        val settings = parseSettings(JSONObject(
            """{"base_url":"https://api.deepseek.com","api_key":"","api_key_set":false,
                "model":"deepseek-flash","theater_level_global":false,"prompt_pack":"",
                "theater_level_installed":false,"custom_prompt_pack":"自写样本"}"""
        ))
        assertEquals(false, settings.theaterLevelInstalled)
        assertEquals("自写样本", settings.customPromptPack)
        assertEquals("", settings.promptPack)
        val prefs = parsePrefs(JSONObject(
            """{"character_id":1,"theater_level_enabled":false,"proactive_freq":"normal",
                "theater_level_available":false}"""
        ))
        assertEquals(false, prefs.theaterLevelAvailable)
        // 旧后端缺字段容错为没装。
        assertEquals(false, parseSettings(JSONObject("{}")).theaterLevelInstalled)
        assertEquals(false, parsePrefs(JSONObject("{}")).theaterLevelAvailable)
        // 导入确认：剧场级内容遮蔽标记透传。
        val preview = parseImportPreview(JSONObject(
            """{"name":"卡","opening_preview":"含剧场级内容",
                "system_prompt":"含剧场级内容","theater_level_installed":false,
                "has_theater_level_content":true,"theater_level_evidence":3}"""
        ))
        assertEquals(false, preview.theaterLevelInstalled)
        // 每角色剧场提示词解析；旧后端缺字段容错为空。
        val detail = parseCharacterDetail(JSONObject(
            """{"id":1,"name":"甲","theater_prompt":"短句样本"}"""
        ))
        assertEquals("短句样本", detail.theaterPrompt)
        assertEquals("", parseCharacterDetail(JSONObject("{}")).theaterPrompt)
        // 来源标注：与卡内 PHI 原版一致标 PHI，改过标自写，空不标。
        assertEquals("来自卡内 PHI · 可编辑", theaterPromptSourceLabel("短句", "短句"))
        assertEquals("自写", theaterPromptSourceLabel("短句改", "短句"))
        assertEquals("", theaterPromptSourceLabel("", "短句"))
        assertEquals(true, preview.hasTheaterLevelContent)
        assertEquals(3, preview.theaterLevelEvidence)
        assertEquals("含剧场级内容", preview.openingPreview)
        // 锁定开场预览用后端遮蔽文案。
        assertEquals(
            "含剧场级内容",
            greetingPreviewText(
                listOf(TheaterGreeting(0, "含剧场级内容", locked = true)), 0, "兜底",
            ),
        )
    }
}
