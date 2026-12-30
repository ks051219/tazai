package com.tazai.app

import com.tazai.app.core.shouldLockOnReturn
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自动锁定宽限（0.1.17）：进程被杀冷启动也按真实后台时长判断。 */
class AppLockGraceTest {
    private val t0 = 1_700_000_000_000L

    @Test
    fun withinGraceDoesNotLockEvenAfterProcessKill() {
        // 切后台 2 分钟、宽限 5 分钟：不锁（冷启动同口径）。
        assertFalse(shouldLockOnReturn(true, true, t0, t0 + 2 * 60_000L, 5))
        assertFalse(shouldLockOnReturn(true, true, t0, t0 + 5 * 60_000L - 1, 5))
    }

    @Test
    fun atOrPastGraceLocks() {
        assertTrue(shouldLockOnReturn(true, true, t0, t0 + 5 * 60_000L, 5))
        assertTrue(shouldLockOnReturn(true, true, t0, t0 + 30 * 60_000L, 5))
    }

    @Test
    fun immediateGraceAlwaysLocks() {
        assertTrue(shouldLockOnReturn(true, true, t0, t0 + 1_000L, 0))
    }

    @Test
    fun neverUnlockedOrNoTimestampLocks() {
        // 冷启动首开、本轮没解锁过。
        assertTrue(shouldLockOnReturn(true, false, t0, t0 + 1_000L, 5))
        // 没记录切后台时刻（强行停止等）：安全优先。
        assertTrue(shouldLockOnReturn(true, true, 0L, t0, 5))
    }

    @Test
    fun noPinNeverLocksAndClockBackwardsLocks() {
        assertFalse(shouldLockOnReturn(false, false, 0L, t0, 0))
        assertTrue(shouldLockOnReturn(true, true, t0, t0 - 60_000L, 5))
    }
}
