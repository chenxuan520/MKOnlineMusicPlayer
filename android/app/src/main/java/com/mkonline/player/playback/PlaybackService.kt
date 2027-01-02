package com.mkonline.player.playback

import android.content.Intent
import android.net.Uri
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
 * 后台播放服务：接管通知栏/锁屏媒体控制。
 *
 * 歌曲播放地址有时效性，MediaItem 使用 `mk://source/id` 占位 scheme，
 * 播放时由 [ResolvingDataSource] 同步调用 api.php（types=url）解析成真实地址，
 * 对齐 Web 端 ajaxUrl 的“播放时再临时抓取”策略。
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val container = (application as MkApp).container
        val api = container.api
        val prefs = container.prefs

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
                    ?: throw IOException("无法获取播放地址: $source/$id")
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

        // 切歌/播放态/元数据变化时推送状态到桌面部件；播放报错时清理该曲目过期流缓存
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = pushToWidget(player)
            override fun onIsPlayingChanged(isPlaying: Boolean) = pushToWidget(player)
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = pushToWidget(player)
            override fun onPlayerError(error: PlaybackException) {
                val uri = player.currentMediaItem?.localConfiguration?.uri
                if (uri?.scheme == "mk") {
                    val source = uri.host ?: "netease"
                    val id = uri.pathSegments.firstOrNull() ?: uri.path.orEmpty().removePrefix("/")
                    api.invalidateResolvedStream(source, id)
                }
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
