package com.mkonline.player.playback

import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.mkonline.player.MkApp
import com.mkonline.player.data.PlayMode
import com.mkonline.player.widget.PlayerWidgetProvider
import java.io.IOException

/**
 * 后台播放服务：接管通知栏/锁屏媒体控制，并直接承担失效自动换源与自动跳下一首。
 *
 * 歌曲播放地址有时效性，在线 MediaItem 使用 `mk://source/id` 占位 scheme，
 * 播放时由 [ResolvingDataSource] 同步解析成真实地址；本地音频直传 content:// / file://。
 * 将自动跳过放在服务层 ExoPlayer 监听器中，确保息屏、后台、桌面小组件控制时遇到失效歌曲也能稳定自动切下一首。
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    companion object {
        private const val BUFFERING_STALL_TIMEOUT_MS = 25_000L
    }

    /** 标记解析阶段已穷尽主源与跨源兜底，避免 onPlayerError 重复再跑一次换源。 */
    private class StreamUnresolvableException(message: String) : IOException(message)

    private var mediaSession: MediaSession? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val skipPolicy = PlaybackSkipPolicy()
    private var pendingAutoSkipIndex: Int = C.INDEX_UNSET
    private var retriedFallbackMediaId: String? = null
    private var bufferingWatchdog: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        val container = (application as MkApp).container
        val api = container.api
        val prefs = container.prefs
        val toasts = container.playbackToasts

        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(com.mkonline.player.data.DirectMeting.DESKTOP_UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)

        // 外层包裹 DefaultDataSource.Factory，同时支持本地 content:// / file:// 与在线 HTTP(S) 流
        val upstream = DefaultDataSource.Factory(this, http)

        val resolving = ResolvingDataSource.Factory(upstream) { dataSpec: DataSpec ->
            val uri = dataSpec.uri
            if (uri.scheme != "mk") {
                dataSpec
            } else {
                val source = uri.host ?: "netease"
                val id = uri.pathSegments.firstOrNull() ?: uri.path.orEmpty().removePrefix("/")
                val name = uri.getQueryParameter("name").orEmpty()
                val artist = uri.getQueryParameter("artist").orEmpty()
                val stream = api.resolvePlayableStreamBlocking(source, id, name, artist)
                    ?: throw StreamUnresolvableException("无法获取播放地址: $source/$id")
                dataSpec.buildUpon()
                    .setUri(Uri.parse(stream.url))
                    .setHttpRequestHeaders(stream.headers)
                    .build()
            }
        }

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val player = ExoPlayer.Builder(
            this,
            DefaultMediaSourceFactory(this).setDataSourceFactory(resolving),
        ).build().apply {
            setAudioAttributes(audioAttributes, /* handleAudioFocus= */ true)
            setHandleAudioBecomingNoisy(true)
            setWakeMode(C.WAKE_MODE_LOCAL)
        }

        // 冷启动（如桌面部件直接点播放/切歌）时自动恢复上次保存的播放队列与播放模式
        val (savedQueue, savedIdx) = prefs.loadQueue()
        if (savedQueue.isNotEmpty() && player.mediaItemCount == 0) {
            player.setMediaItems(savedQueue.map(PlayerManager::buildMediaItem), savedIdx, 0L)
            when (prefs.settings.value.playMode) {
                PlayMode.ORDER -> {
                    player.shuffleModeEnabled = false
                    player.repeatMode = Player.REPEAT_MODE_ALL
                }
                PlayMode.RANDOM -> {
                    player.shuffleModeEnabled = true
                    player.repeatMode = Player.REPEAT_MODE_ALL
                }
                PlayMode.SINGLE -> {
                    player.shuffleModeEnabled = false
                    player.repeatMode = Player.REPEAT_MODE_ONE
                }
            }
        }

        fun cancelWatchdog() {
            bufferingWatchdog?.let(mainHandler::removeCallbacks)
            bufferingWatchdog = null
        }

        fun currentTrackTitle(): String =
            player.currentMediaItem?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() } ?: "当前歌曲"

        fun jumpToNext(toastMsg: String) {
            val count = player.mediaItemCount
            if (count <= 1) return
            val curIdx = player.currentMediaItemIndex
            val timeline = player.currentTimeline
            val timelineNext = if (player.shuffleModeEnabled && curIdx in 0 until timeline.windowCount) {
                timeline.getNextWindowIndex(curIdx, Player.REPEAT_MODE_ALL, true)
            } else {
                C.INDEX_UNSET
            }
            val nextIdx = skipPolicy.computeNextIndex(curIdx, count, timelineNext)
            if (nextIdx < 0) return
            toasts.tryEmit(toastMsg)
            pendingAutoSkipIndex = nextIdx
            retriedFallbackMediaId = null
            player.seekTo(nextIdx, 0L)
            player.prepare()
            player.play()
        }

        fun handleFailureSkip(reason: String) {
            cancelWatchdog()
            val title = currentTrackTitle()
            if (skipPolicy.shouldAutoSkipOnError(player.mediaItemCount)) {
                jumpToNext("《$title》无法播放，已自动切换下一首")
            } else {
                val triedCount = skipPolicy.totalSkips
                val msg = if (player.mediaItemCount <= 1) {
                    "播放失败：$reason"
                } else {
                    "连续 $triedCount 首无法播放，已暂停"
                }
                skipPolicy.resetAll()
                retriedFallbackMediaId = null
                toasts.tryEmit(msg)
                // 彻底 stop 释放可能卡死的加载器与 HTTP 连接
                player.playWhenReady = false
                player.stop()
            }
        }

        fun scheduleBufferingWatchdog() {
            cancelWatchdog()
            val watchMediaId = player.currentMediaItem?.mediaId ?: return
            val watchPos = player.currentPosition
            val task = Runnable {
                bufferingWatchdog = null
                if (player.playbackState == Player.STATE_BUFFERING &&
                    player.playWhenReady &&
                    player.currentMediaItem?.mediaId == watchMediaId &&
                    player.currentPosition == watchPos
                ) {
                    val uri = player.currentMediaItem?.localConfiguration?.uri
                    if (uri?.scheme == "mk") {
                        val source = uri.host ?: "netease"
                        val id = uri.pathSegments.firstOrNull() ?: uri.path.orEmpty().removePrefix("/")
                        api.invalidateResolvedStream(source, id)
                    }
                    handleFailureSkip("加载超时")
                }
            }
            bufferingWatchdog = task
            mainHandler.postDelayed(task, BUFFERING_STALL_TIMEOUT_MS)
        }

        // 服务层全生命周期监听：桌面小组件刷新 + 失效主源一次换源重试 + 后台/息屏自动跳下一首 + 试听短曲跳过 + 缓冲超时看门狗
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                cancelWatchdog()
                pushToWidget(player)
                if (pendingAutoSkipIndex != C.INDEX_UNSET && player.currentMediaItemIndex == pendingAutoSkipIndex) {
                    pendingAutoSkipIndex = C.INDEX_UNSET
                } else {
                    pendingAutoSkipIndex = C.INDEX_UNSET
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED ||
                        reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                    ) {
                        skipPolicy.resetAll()
                        retriedFallbackMediaId = null
                    }
                }
                // 连续切歌过程中若播放器持续保持 STATE_BUFFERING + playWhenReady，需为新曲目重新挂起看门狗
                if (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady) {
                    scheduleBufferingWatchdog()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady && player.playbackState == Player.STATE_BUFFERING) {
                    scheduleBufferingWatchdog()
                } else if (!playWhenReady) {
                    cancelWatchdog()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (player.playWhenReady) scheduleBufferingWatchdog() else cancelWatchdog()
                    }
                    Player.STATE_READY -> {
                        cancelWatchdog()
                        val uri = player.currentMediaItem?.localConfiguration?.uri
                        val isOnline = uri?.scheme == "mk"
                        val dur = player.duration
                        // 仅在用户期望播放（playWhenReady == true）时自动跳过短曲，避免暂停后幽灵续播
                        if (player.playWhenReady && skipPolicy.shouldAutoSkipShortTrial(
                                skipEnabled = prefs.settings.value.skipShortTrial,
                                isOnlineTrack = isOnline,
                                durationMs = dur,
                                queueSize = player.mediaItemCount,
                            )
                        ) {
                            val title = currentTrackTitle()
                            player.pause()
                            jumpToNext("《$title》为试听短曲，已自动跳过")
                            return
                        }
                        if (player.isPlaying) {
                            skipPolicy.resetAll()
                            retriedFallbackMediaId = null
                        }
                    }
                    Player.STATE_IDLE, Player.STATE_ENDED -> cancelWatchdog()
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                pushToWidget(player)
                if (isPlaying && player.isPlaying && player.playbackState == Player.STATE_READY) {
                    cancelWatchdog()
                    val uri = player.currentMediaItem?.localConfiguration?.uri
                    val isOnline = uri?.scheme == "mk"
                    val dur = player.duration
                    val isShortTrial = prefs.settings.value.skipShortTrial && isOnline &&
                        dur in 1L until PlaybackSkipPolicy.SHORT_TRIAL_THRESHOLD_MS
                    if (!isShortTrial) {
                        skipPolicy.resetAll()
                        retriedFallbackMediaId = null
                    }
                } else if (!isPlaying && !player.playWhenReady) {
                    cancelWatchdog()
                }
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = pushToWidget(player)

            override fun onPlayerError(error: PlaybackException) {
                cancelWatchdog()
                val curItem = player.currentMediaItem
                val uri = curItem?.localConfiguration?.uri
                val mediaId = curItem?.mediaId.orEmpty()

                if (uri?.scheme == "mk") {
                    val source = uri.host ?: "netease"
                    val id = uri.pathSegments.firstOrNull() ?: uri.path.orEmpty().removePrefix("/")
                    val name = uri.getQueryParameter("name").orEmpty()
                    val wasFallback = api.wasLastStreamFallback(source, id)
                    api.invalidateResolvedStream(source, id)

                    // 用户已主动暂停或失去音频焦点时不再自动换源或切歌，避免暂停后突然出声
                    if (!player.playWhenReady) {
                        retriedFallbackMediaId = null
                        return
                    }

                    // 检查是否解析阶段已穷尽换源（若是则直接跳下一首，不再重复跑换源）
                    var cause: Throwable? = error.cause
                    var alreadyUnresolvable = false
                    while (cause != null) {
                        if (cause is StreamUnresolvableException) {
                            alreadyUnresolvable = true
                            break
                        }
                        cause = cause.cause
                    }

                    // 主源返回了非空死链（403/404/HTML）导致 ExoPlayer 报错时，自动标记主源失效并立刻尝试一次跨源换源
                    if (!alreadyUnresolvable &&
                        prefs.settings.value.autoFallbackSource &&
                        name.isNotBlank() &&
                        !wasFallback &&
                        retriedFallbackMediaId != mediaId
                    ) {
                        retriedFallbackMediaId = mediaId
                        api.markPrimaryDead(source, id)
                        toasts.tryEmit("《$name》主源失效，正在自动换源…")
                        player.prepare()
                        player.play()
                        return
                    }
                } else if (!player.playWhenReady) {
                    retriedFallbackMediaId = null
                    return
                }

                retriedFallbackMediaId = null
                handleFailureSkip(error.errorCodeName)
            }
        })

        mediaSession = MediaSession.Builder(this, player).build()
    }

    private fun pushToWidget(player: Player) {
        val meta = player.mediaMetadata
        PlayerWidgetProvider.updateFromService(
            this,
            title = meta.title?.toString() ?: "",
            artist = meta.artist?.toString() ?: "",
            art = meta.artworkUri?.toString() ?: "",
            playing = player.isPlaying,
            posMs = player.currentPosition.coerceAtLeast(0L),
            durMs = player.duration.coerceAtLeast(0L),
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户从最近任务列表划掉 App 时，若未在播放则停止服务，避免后台空跑
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        bufferingWatchdog?.let(mainHandler::removeCallbacks)
        bufferingWatchdog = null
        // 服务结束时仅把播放态改为暂停，保留上次曲目标题与封面
        PlayerWidgetProvider.setPlayingStopped(this)
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }
}
