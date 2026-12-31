package com.tazai.app

import com.tazai.app.core.AppUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 更新弹窗只显示人话更新内容：Release 正文剥离分支/提交/构建号/
 * 签名指纹/校验等技术行，只留 CHANGELOG 段条目。
 */
class AppUpdateNotesTest {

    @Test
    fun rawReleaseTemplateKeepsOnlyChangelog() {
        // 构建工作流拼的 Release 正文原样（Markdown，带列表横杠）。
        val notes = """
            《朝守暮候》0.2.0（versionCode 56）

            - 新增：扩展包适用范围，导入时明示「给谁用」。
            - 修复：选项不变。

            - 分支：main
            - 提交：0123456789abcdef0123456789abcdef01234567
            - 构建号：61
            - 签名指纹 SHA-256：01:02:03:04:05:06:07:08:09:0A:0B:0C:0D:0E:0F:10:11
            - 校验：Rust 测试、Android 测试、原生库、包名/版本、签名指纹全部通过

            下载 APK 后覆盖安装即可，数据不丢。若提示签名不一致，说明手机里装的是早期随机签名版本，需卸载后重装一次。
        """.trimIndent()
        assertEquals(
            "- 新增：扩展包适用范围，导入时明示「给谁用」。\n- 修复：选项不变。",
            AppUpdate.cleanReleaseNotes(notes),
        )
    }

    @Test
    fun atomStrippedBulletsStillFilterTechLines() {
        // 经 releases.atom 的 HTML 转纯文本后列表横杠消失，
        // 技术行变成「分支：main」这样没有横杠的形态，也必须剥掉。
        val notes = """
            《TA在》0.1.18（versionCode 55）
            新增：后台守护，TA 主动联系更可靠。
            修复：字号「大」档可达。
            分支：main
            提交：0123456789abcdef0123456789abcdef01234567
            构建号：60
            签名指纹 SHA-256：01:02:03:04:05:06:07:08:09:0A:0B:0C:0D:0E:0F:10:11
            校验：Rust 测试、Android 测试全部通过
            下载 APK 后覆盖安装即可，数据不丢。
        """.trimIndent()
        val cleaned = AppUpdate.cleanReleaseNotes(notes)
        assertEquals(
            "新增：后台守护，TA 主动联系更可靠。\n修复：字号「大」档可达。",
            cleaned,
        )
        assertFalse(cleaned.contains("分支"))
        assertFalse(cleaned.contains("SHA-256"))
    }

    @Test
    fun humanLinesMentioningSignatureOrInstallAreKept() {
        // 人话条目里提到签名/覆盖安装不能误杀，只认行首技术标签。
        val notes = """
            - 新增：作者签名。扩展包可带作者签名，导入显示验章状态。
            - 改动：数据库只加法升级，覆盖安装不丢角色与聊天。
            - 修复：签名不一致时给出人话提示，不再直接失败。
        """.trimIndent()
        assertEquals(notes, AppUpdate.cleanReleaseNotes(notes))
    }

    @Test
    fun explicitSectionsAndOlderChangelogAreCut() {
        // 有显式段标题时技术段整段跳过；整份 CHANGELOG 只取第一版。
        val sectioned = """
            ## 更新内容
            - 新增：一周生活线。
            ## 构建信息
            分支 main
            随便一行技术备注
            ## 下载
            下载 APK 后覆盖安装即可
        """.trimIndent()
        assertEquals("- 新增：一周生活线。", AppUpdate.cleanReleaseNotes(sectioned))

        val wholeChangelog = """
            ## 0.2.0
            - 新增：规则包。
            ## 0.1.18
            - 新增：后台守护。
        """.trimIndent()
        assertEquals("- 新增：规则包。", AppUpdate.cleanReleaseNotes(wholeChangelog))
    }

    @Test
    fun techBeforeChangelogDoesNotEatChangelog() {
        val notes = """
            分支：main
            构建号：61
            - 修复：emoji 面板不再和键盘同时挤在输入框上下。
        """.trimIndent()
        assertEquals(
            "- 修复：emoji 面板不再和键盘同时挤在输入框上下。",
            AppUpdate.cleanReleaseNotes(notes),
        )
    }

    @Test
    fun hashesFingerprintsAndVersionCodeVariantsAreStripped() {
        val notes = """
            《她在》0.0.7（versionCode 7）
            0.0.7 · 构建 13
            versionCode 7
            提交 0123456789abcdef0123456789abcdef01234567
            0123456789abcdef0123456789abcdef01234567
            01:02:03:04:05:06:07:08:09:0A:0B:0C:0D:0E:0F:10:11
            **Full Changelog**: https://github.com/ks051219/tazai/compare/build-12...build-13
            - 改动：内部版本号（versionCode 7）不再写进弹窗。
        """.trimIndent()
        val cleaned = AppUpdate.cleanReleaseNotes(notes)
        assertEquals("- 改动：内部版本号不再写进弹窗。", cleaned)
        assertFalse(cleaned.contains("versionCode"))
        assertFalse(cleaned.contains("github.com"))
    }

    @Test
    fun markdownAndBareLinksAreHumanized() {
        val notes = "- **新增**：[扩展包手册](https://example.com/docs) 已更新，见 https://example.com/help"
        val cleaned = AppUpdate.cleanReleaseNotes(notes)
        assertEquals("- 新增：扩展包手册 已更新，见", cleaned)
        assertTrue(cleaned.none { it == '*' || it == '`' })
    }

    @Test
    fun shaAndPackageLinesWithFullWidthColonAreStripped() {
        // 0.2.3/0.2.6 检查更新闪退回归：安卓 ICU 正则把 [:：] 当 POSIX
        // 字符类抛 PatternSyntaxException，JVM 单测不复现；此处锁行为，
        // 写法约束见 AppUpdate.cleanReleaseNotes 内注释。
        val notes = """
            - 修复：检查更新不再闪退。
            SHA-256：01:02:03:04:05:06:07:08:09:0A:0B:0C:0D:0E:0F:10:11
            安装包：tazai-0.2.9.apk
        """.trimIndent()
        assertEquals("- 修复：检查更新不再闪退。", AppUpdate.cleanReleaseNotes(notes))
    }

    @Test
    fun onlyTechOrEmptyNotesYieldEmpty() {
        assertEquals("", AppUpdate.cleanReleaseNotes(""))
        assertEquals(
            "",
            AppUpdate.cleanReleaseNotes(
                "- 分支：main\n- 提交：abc\n- 构建号：61\n- 签名指纹 SHA-256：01:02:03:04:05:06:07:08:09:0A:0B:0C:0D:0E:0F:10:11",
            ),
        )
    }
}
