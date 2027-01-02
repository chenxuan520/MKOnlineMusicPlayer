package com.mkonline.player.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSkipPolicyTest {

    @Test
    fun errorAutoSkip_skipsUpToQueueMinusOneOrMaxAndNeverLoopsForever() {
        val policy = PlaybackSkipPolicy(maxAutoSkips = 15)

        // 单曲队列不跳过
        assertFalse(policy.shouldAutoSkipOnError(queueSize = 1))
        assertEquals(0, policy.failStreak)

        // 4 首歌队列最多连续跳过 3 次（绝不绕回起点）
        assertTrue(policy.shouldAutoSkipOnError(queueSize = 4))
        assertTrue(policy.shouldAutoSkipOnError(queueSize = 4))
        assertTrue(policy.shouldAutoSkipOnError(queueSize = 4))
        assertFalse(policy.shouldAutoSkipOnError(queueSize = 4))

        // 正常播通一首后归零
        policy.resetFailStreak()
        assertEquals(0, policy.failStreak)

        // 大队列最多连续跳过 15 次
        for (i in 1..15) {
            assertTrue("expected skip #$i", policy.shouldAutoSkipOnError(queueSize = 100))
        }
        assertFalse(policy.shouldAutoSkipOnError(queueSize = 100))
    }

    @Test
    fun shortTrialSkip_skipsOnlineUnder90sOnlyWhenEnabledAndNeverSkipsLocal() {
        val policy = PlaybackSkipPolicy(maxAutoSkips = 5)

        // 30 秒网易云/QQ 试听短曲自动跳过
        assertTrue(policy.shouldAutoSkipShortTrial(skipEnabled = true, isOnlineTrack = true, durationMs = 30_000L, queueSize = 10))
        // 60 秒试听短曲自动跳过
        assertTrue(policy.shouldAutoSkipShortTrial(skipEnabled = true, isOnlineTrack = true, durationMs = 60_000L, queueSize = 10))
        // 完整曲目（>=90s）不跳过且归零计数
        assertFalse(policy.shouldAutoSkipShortTrial(skipEnabled = true, isOnlineTrack = true, durationMs = 210_000L, queueSize = 10))
        assertEquals(0, policy.shortSkipStreak)

        // 本地音频绝不跳过
        assertFalse(policy.shouldAutoSkipShortTrial(skipEnabled = true, isOnlineTrack = false, durationMs = 20_000L, queueSize = 10))
        // 开关关闭不跳过
        assertFalse(policy.shouldAutoSkipShortTrial(skipEnabled = false, isOnlineTrack = true, durationMs = 30_000L, queueSize = 10))
        // 单曲列表不跳过
        assertFalse(policy.shouldAutoSkipShortTrial(skipEnabled = true, isOnlineTrack = true, durationMs = 30_000L, queueSize = 1))
    }

    @Test
    fun computeNextIndex_escapesSingleModeAndWrapsCleanly() {
        val policy = PlaybackSkipPolicy()
        // 顺序/单曲循环下，末尾歌曲也能回绕到 0，不会因 hasNextMediaItem==false 卡死
        assertEquals(1, policy.computeNextIndex(currentIndex = 0, queueSize = 5))
        assertEquals(0, policy.computeNextIndex(currentIndex = 4, queueSize = 5))
        // 随机模式下优先尊重 timelineNextIndex
        assertEquals(3, policy.computeNextIndex(currentIndex = 1, queueSize = 5, timelineNextIndex = 3))
        // 若 timelineNextIndex 指向自己（如单曲循环），强制前进到下一首
        assertEquals(2, policy.computeNextIndex(currentIndex = 1, queueSize = 5, timelineNextIndex = 1))
        assertEquals(-1, policy.computeNextIndex(currentIndex = 0, queueSize = 1))
    }

    @Test
    fun mixedDeadAndShortTrialQueue_neverExceedsQueueMinusOne() {
        val policy = PlaybackSkipPolicy(maxAutoSkips = 15)
        // 4 首混合队列（死链 + 30s 短曲交替），总跳过次数严格 <= 3，绝不绕回起点
        assertTrue(policy.shouldAutoSkipOnError(queueSize = 4))
        assertTrue(policy.shouldAutoSkipShortTrial(skipEnabled = true, isOnlineTrack = true, durationMs = 30_000L, queueSize = 4))
        assertTrue(policy.shouldAutoSkipOnError(queueSize = 4))
        assertEquals(3, policy.totalSkips)
        assertFalse(policy.shouldAutoSkipShortTrial(skipEnabled = true, isOnlineTrack = true, durationMs = 45_000L, queueSize = 4))
    }
}
