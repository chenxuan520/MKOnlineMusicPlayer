package com.mkonline.player.playback

/**
 * 播放失效 / 试听短曲自动跳过决策器（纯逻辑，便于单元测试）：
 * - 统一管理连续失败跳过次数与试听短曲跳过次数，共享总连跳上限 min(queueSize - 1, MAX_AUTO_SKIPS)，
 *   确保即使死链与短曲交替出现也绝不绕回起点死循环
 * - 支持所有播放模式（顺序 / 随机 / 单曲循环），确保单曲循环遇到死链也能顺利切出
 */
internal class PlaybackSkipPolicy(
    private val maxAutoSkips: Int = DEFAULT_MAX_AUTO_SKIPS,
) {
    companion object {
        const val DEFAULT_MAX_AUTO_SKIPS = 15
        const val SHORT_TRIAL_THRESHOLD_MS = 90_000L
    }

    var failStreak: Int = 0
        private set
    var shortSkipStreak: Int = 0
        private set
    val totalSkips: Int
        get() = failStreak + shortSkipStreak

    fun resetAll() {
        failStreak = 0
        shortSkipStreak = 0
    }

    fun resetFailStreak() {
        failStreak = 0
    }

    fun resetShortSkipStreak() {
        shortSkipStreak = 0
    }

    /**
     * 当某首歌曲播放出错或加载超时时调用，决定是否继续自动跳过。
     * @return true 表示可以跳到下一首；false 表示已达总连跳上限或队列不足 2 首，应停止播放。
     */
    fun shouldAutoSkipOnError(queueSize: Int): Boolean {
        if (queueSize <= 1) return false
        failStreak++
        val limit = minOf(queueSize - 1, maxAutoSkips)
        return totalSkips <= limit
    }

    /**
     * 当在线歌曲加载就绪后检测是否为 VIP 试听短曲（0 < duration < 90s）。
     * @return true 表示应自动跳到下一首；false 表示不再跳过（已达总连跳上限或非短曲）。
     */
    fun shouldAutoSkipShortTrial(
        skipEnabled: Boolean,
        isOnlineTrack: Boolean,
        durationMs: Long,
        queueSize: Int,
    ): Boolean {
        if (!skipEnabled || !isOnlineTrack) return false
        if (durationMs <= 0L || durationMs >= SHORT_TRIAL_THRESHOLD_MS) {
            shortSkipStreak = 0
            return false
        }
        if (queueSize <= 1) return false
        shortSkipStreak++
        val limit = minOf(queueSize - 1, maxAutoSkips)
        return totalSkips <= limit
    }

    /**
     * 计算自动跳过时的目标下标：
     * - 优先采用随机/时间线给出的有效下一曲（且不等于当前曲）
     * - 兜底按 (currentIndex + 1) % queueSize 顺序前进（单曲循环遇到失效歌也能跳出）
     */
    fun computeNextIndex(
        currentIndex: Int,
        queueSize: Int,
        timelineNextIndex: Int = -1,
    ): Int {
        if (queueSize <= 1) return -1
        if (timelineNextIndex in 0 until queueSize && timelineNextIndex != currentIndex) {
            return timelineNextIndex
        }
        val safeCur = if (currentIndex in 0 until queueSize) currentIndex else 0
        return (safeCur + 1) % queueSize
    }
}
