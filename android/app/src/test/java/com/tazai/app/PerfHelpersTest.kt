package com.tazai.app

import com.tazai.app.ui.backgroundImageCandidatePaths
import com.tazai.app.ui.imageSampleSize
import com.tazai.app.ui.isChatNearBottom
import com.tazai.app.ui.meRefreshNeeded
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.1.17 流畅度：降采样倍数、「我」页刷新门、聊天贴底判定、背景图候选路径。 */
class PerfHelpersTest {

    @Test
    fun imageSampleSizeByLongestEdge() {
        // 本就不大：不采样。
        assertEquals(1, imageSampleSize(800, 600, 1080))
        // 4000x3000 长边 4000：采样 2 后 2000，再 halving 就低于 1080。
        assertEquals(2, imageSampleSize(4000, 3000, 1080))
        // 竖屏大图 4320x7680、目标 1440：采样 4 后 1080x1920。
        assertEquals(4, imageSampleSize(4320, 7680, 1440))
        // 宽幅图短边小也不全尺寸解码：按长边采样。
        assertEquals(2, imageSampleSize(4000, 500, 1080))
        // 尺寸认不出：不采样，交给解码器失败返回 null。
        assertEquals(1, imageSampleSize(0, 0, 1080))
        assertEquals(1, imageSampleSize(-1, 100, 1080))
        assertEquals(1, imageSampleSize(4000, 3000, 0))
    }

    @Test
    fun meRefreshFreshnessGate() {
        val now = 100_000L
        // 刚拉过、没进二级页、有缓存：短时间重进不重复拉。
        assertFalse(meRefreshNeeded(now, now - 5_000, dirty = false, hasCache = true))
        // 过了新鲜度窗：拉。
        assertTrue(meRefreshNeeded(now, now - 15_000, dirty = false, hasCache = true))
        // 进过二级页（数据可能被改）：绕过新鲜度门立刻拉。
        assertTrue(meRefreshNeeded(now, now - 1_000, dirty = true, hasCache = true))
        // 没缓存 / 从没拉过：拉。
        assertTrue(meRefreshNeeded(now, now - 1_000, dirty = false, hasCache = false))
        assertTrue(meRefreshNeeded(now, 0L, dirty = false, hasCache = true))
    }

    @Test
    fun chatNearBottomOnlyWhenPinned() {
        // 倒序布局 index 0 是最底：贴底跟随。
        assertTrue(isChatNearBottom(0, 0))
        assertTrue(isChatNearBottom(1, 20))
        // 上滑了一点（偏移大）或滑到更旧消息：不跟随、不拽回。
        assertFalse(isChatNearBottom(0, 200))
        assertFalse(isChatNearBottom(3, 0))
    }

    @Test
    fun backgroundImageCandidatesResolveUnderPluginAttachments() {
        val paths = backgroundImageCandidatePaths(
            filesDirPath = "/data/files",
            pluginId = "com.example.theme",
            relativePath = "assets/bg.png",
        )
        assertTrue(paths.contains("/data/files/tazai-data/plugins/com.example.theme/attachments/assets/bg.png"))
        assertTrue(paths.contains("/data/files/tazai-data/plugin_attachments/com.example.theme/assets/bg.png"))
        // 前导 ./ 与 / 归一化，不拼出双斜杠怪路径。
        val normalized = backgroundImageCandidatePaths("/data/files/", "p1", "./bg.png")
        assertTrue(normalized.all { !it.contains("//") && !it.contains("/./") })
        // 路径穿越一律拒绝，不读附件目录外文件。
        assertTrue(backgroundImageCandidatePaths("/data/files", "p1", "../secret.png").isEmpty())
        assertTrue(backgroundImageCandidatePaths("/data/files", "../evil", "bg.png").isEmpty())
        assertTrue(backgroundImageCandidatePaths("/data/files", "p1", "  ").isEmpty())
        // 没插件 id 时只剩应用目录内候选，不崩。
        val noPlugin = backgroundImageCandidatePaths("/data/files", "", "bg.png")
        assertTrue(noPlugin.contains("/data/files/bg.png"))
    }
}
