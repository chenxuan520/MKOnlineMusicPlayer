package com.mkonline.player.playback

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.mkonline.player.data.Api
import com.mkonline.player.data.CoverCache
import com.mkonline.player.data.LrcParser
import com.mkonline.player.data.LyricLine
import com.mkonline.player.data.PlayMode
import com.mkonline.player.data.Prefs
import com.mkonline.player.data.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed interface LyricState {
    data object Idle : LyricState
    data object Loading : LyricState
    data class Ready(val lines: List<LyricLine>, val isSynced: Boolean = true) : LyricState
    data object Empty : LyricState
}

/**
 * 播放控制中枢：持有 MediaController（连到 PlaybackService）、
 * 维护播放队列/历史/当前歌词/收藏状态，向 UI 暴露 StateFlow。
 */
class PlayerManager(
    private val context: Context,
    private val prefs: Prefs,
    private val api: Api,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var controller: MediaController? = null

    /** 与 player 内 mediaItems 严格同序。 */
    private val queue = ArrayList<Song>()

    // ---------- 暴露给 UI 的状态 ----------

    val ready = MutableStateFlow(false)
    val queueState = MutableStateFlow<List<Song>>(emptyList())
    val currentSong = MutableStateFlow<Song?>(null)
    val currentIndex = MutableStateFlow(-1)
    val isPlaying = MutableStateFlow(false)
    val playMode = MutableStateFlow(prefs.settings.value.playMode)
    val lyricState = MutableStateFlow<LyricState>(LyricState.Idle)
    val currentFavorite = MutableStateFlow(false)
    /** 当前封面（运行时补全，歌单/封面接口慢时先靠 Song.pic）。 */
    val currentPic = MutableStateFlow("")

    /** 一次性提示（错误、收藏结果等），由 UI 收集后 Toast。 */
    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toasts: SharedFlow<String> = _toasts

    /** 连续播放错误自动跳过计数，避免整个队列全是死链时无限连跳。 */
    private var failStreak = 0

    private var lyricJob: kotlinx.coroutines.Job = kotlinx.coroutines.Job()
    private var favoriteJob: kotlinx.coroutines.Job = kotlinx.coroutines.Job()

    init {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, token).buildAsync()
        future.addListener({
            runCatching {
                val c = future.get()
                controller = c
                c.addListener(playerListener)
                applyMode(playMode.value)
                restoreQueue(c)
                ready.value = true
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val c = controller ?: return
            val idx = c.currentMediaItemIndex
            currentIndex.value = idx
            val song = queue.getOrNull(idx)
            currentSong.value = song
            if (idx >= 0) persistQueue(idx)
            if (song != null && reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) {
                val recordHistory = c.playWhenReady || reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                    reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
                onSongStart(song, recordHistory = recordHistory)
            }
        }

        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying.value = playing
            if (playing) {
                failStreak = 0
                // 冷启动恢复队列后首次点击播放，补记一条播放历史
                currentSong.value?.let { s ->
                    if (lastHistoryKey != s.key) {
                        lastHistoryKey = s.key
                        prefs.addHistory(s)
                    }
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            failStreak++
            val c = controller ?: return
            if (failStreak <= 3 && c.mediaItemCount > 1 && c.hasNextMediaItem()) {
                _toasts.tryEmit("歌曲无法播放，自动跳过")
                c.seekToNextMediaItem()
                c.prepare()
                c.play()
            } else {
                _toasts.tryEmit("播放失败：${error.errorCodeName}")
            }
        }
    }

    private var lastHistoryKey: String = ""

    // ---------- 队列恢复 ----------

    private fun restoreQueue(c: MediaController) {
        val (saved, index) = prefs.loadQueue()
        if (saved.isEmpty()) return
        queue.clear()
        queue.addAll(saved)
        queueState.value = queue.toList()
        // 若 PlaybackService 冷启动已恢复同队列且正在播放，不覆盖当前播放进度
        val alreadyLoaded = c.mediaItemCount == saved.size &&
            saved.indices.all { c.getMediaItemAt(it).mediaId == saved[it].key }
        val activeIdx = if (alreadyLoaded) {
            c.currentMediaItemIndex.coerceIn(0, saved.lastIndex)
        } else {
            c.setMediaItems(saved.map(::toMediaItem), index, 0L)
            index
        }
        currentIndex.value = activeIdx
        val song = saved.getOrNull(activeIdx)
        currentSong.value = song
        currentPic.value = song?.pic.orEmpty()
        isPlaying.value = c.isPlaying
        if (song != null) {
            loadLyric(song)
            refreshFavorite(song)
        }
    }

    private fun persistQueue(index: Int = (controller?.currentMediaItemIndex ?: currentIndex.value)) {
        prefs.saveQueue(queue, index.coerceAtLeast(0))
    }

    // ---------- 播放操作 ----------

    private fun toMediaItem(song: Song): MediaItem = buildMediaItem(song)

    companion object {
        fun buildMediaItem(song: Song): MediaItem {
            val uri = if (song.isLocal && song.url.isNotEmpty()) {
                Uri.parse(song.url)
            } else {
                Uri.Builder()
                    .scheme("mk")
                    .authority(song.source)
                    .appendPath(song.urlId.ifEmpty { song.id })
                    .apply {
                        if (song.name.isNotEmpty()) appendQueryParameter("name", song.name)
                        if (song.artist.isNotEmpty()) appendQueryParameter("artist", song.artist)
                    }
                    .build()
            }
            return MediaItem.Builder()
                .setMediaId(song.key)
                .setUri(uri)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(song.name)
                        .setArtist(song.artist)
                        .setAlbumTitle(song.album)
                        .setArtworkUri(song.pic.takeIf { it.isNotEmpty() }?.let(Uri::parse))
                        .build()
                )
                .build()
        }
    }

    /** 用整份列表替换队列并从 startIndex 播放。 */
    fun playAll(songs: List<Song>, startIndex: Int = 0) {
        val c = controller ?: return
        if (songs.isEmpty()) return
        failStreak = 0
        val idx = startIndex.coerceIn(0, songs.size - 1)
        queue.clear()
        queue.addAll(songs)
        queueState.value = queue.toList()
        c.setMediaItems(songs.map(::toMediaItem), idx, 0L)
        c.prepare()
        c.play()
        persistQueue(idx)
    }

    /** 播放单首：若已在队列则直接切过去，否则插到当前之后立即播放。 */
    fun playSong(song: Song) {
        val idx = queue.indexOfFirst { it.key == song.key }
        if (idx >= 0) {
            playAt(idx)
        } else {
            val wasEmpty = queue.isEmpty()
            val pos = insertNext(song)
            // insertNext 在队列从空变非空时已自动 playAt(0)，避免重复调用
            if (!wasEmpty && pos >= 0) playAt(pos)
        }
    }

    fun insertNext(song: Song): Int {
        val c = controller ?: return -1
        val pos = if (queue.isEmpty()) 0 else (currentIndex.value + 1).coerceIn(0, queue.size)
        queue.add(pos, song)
        c.addMediaItem(pos, toMediaItem(song))
        queueState.value = queue.toList()
        persistQueue()
        if (queue.size == 1) playAt(0)
        return pos
    }

    fun removeAt(index: Int) {
        val c = controller ?: return
        if (index !in queue.indices) return
        queue.removeAt(index)
        c.removeMediaItem(index)
        queueState.value = queue.toList()
        if (queue.isEmpty()) {
            lyricJob.cancel()
            favoriteJob.cancel()
            currentSong.value = null
            currentIndex.value = -1
            currentPic.value = ""
            currentFavorite.value = false
            lyricState.value = LyricState.Idle
            prefs.saveQueue(emptyList(), 0)
        } else {
            val newIdx = c.currentMediaItemIndex.coerceIn(0, queue.lastIndex)
            currentIndex.value = newIdx
            currentSong.value = queue.getOrNull(newIdx)
            persistQueue(newIdx)
        }
    }

    fun clearQueue() {
        lyricJob.cancel()
        favoriteJob.cancel()
        controller?.clearMediaItems()
        queue.clear()
        queueState.value = emptyList()
        currentSong.value = null
        currentIndex.value = -1
        currentPic.value = ""
        currentFavorite.value = false
        lyricState.value = LyricState.Idle
        failStreak = 0
        lastHistoryKey = ""
        prefs.saveQueue(emptyList(), 0)
    }

    fun playAt(index: Int) {
        val c = controller ?: return
        if (index !in queue.indices) return
        failStreak = 0
        c.seekTo(index, 0L)
        c.prepare()
        c.play()
        persistQueue(index)
    }

    fun toggle() {
        val c = controller ?: return
        failStreak = 0
        if (c.isPlaying) c.pause() else {
            if (c.playbackState == Player.STATE_IDLE && c.mediaItemCount > 0) c.prepare()
            c.play()
        }
    }

    fun next() {
        val c = controller ?: return
        if (c.mediaItemCount == 0) return
        failStreak = 0
        c.seekToNextMediaItem()
        if (c.playbackState == Player.STATE_IDLE) {
            c.prepare()
            c.play()
        }
    }

    fun prev() {
        val c = controller ?: return
        if (c.mediaItemCount == 0) return
        failStreak = 0
        c.seekToPreviousMediaItem()
        if (c.playbackState == Player.STATE_IDLE) {
            c.prepare()
            c.play()
        }
    }
    fun seekTo(ms: Long) = controller?.seekTo(ms)

    fun positionMs(): Long = controller?.currentPosition ?: 0L
    fun durationMs(): Long = controller?.duration?.takeIf { it > 0 } ?: 0L

    fun cycleMode() {
        val m = playMode.value.next()
        playMode.value = m
        prefs.update { it.copy(playMode = m) }
        applyMode(m)
    }

    private fun applyMode(m: PlayMode) {
        val c = controller ?: return
        when (m) {
            PlayMode.ORDER -> {
                c.shuffleModeEnabled = false
                c.repeatMode = Player.REPEAT_MODE_ALL
            }
            PlayMode.RANDOM -> {
                c.shuffleModeEnabled = true
                c.repeatMode = Player.REPEAT_MODE_ALL
            }
            PlayMode.SINGLE -> {
                c.shuffleModeEnabled = false
                c.repeatMode = Player.REPEAT_MODE_ONE
            }
        }
    }

    // ---------- 切歌后的联动 ----------

    private fun onSongStart(song: Song, recordHistory: Boolean = true) {
        currentPic.value = song.pic
        if (recordHistory) {
            lastHistoryKey = song.key
            prefs.addHistory(song)
        }
        loadLyric(song)
        refreshFavorite(song)
        if (song.pic.isEmpty()) {
            scope.launch(Dispatchers.IO) {
                val pic = api.picUrl(song)
                if (pic.isNotEmpty() && currentSong.value?.key == song.key) {
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        currentPic.value = pic
                        // 写入进程级封面缓存，搜索/收藏/历史等列表渲染时复用
                        CoverCache.put(song.source, song.id, pic)
                        queue.indexOfFirst { it.key == song.key }.takeIf { it >= 0 }?.let { i ->
                            queue[i] = queue[i].copy(pic = pic)
                            queueState.value = queue.toList()
                            // 同步更新播放器内该 MediaItem 的封面（桌面部件/通知栏用）
                            val c = controller
                            if (c != null && i == c.currentMediaItemIndex) {
                                c.replaceMediaItem(i, toMediaItem(queue[i]))
                            }
                        }
                        // 持久化队列（含封面），下次启动恢复时直接可用
                        persistQueue()
                    }
                } else if (pic.isNotEmpty()) {
                    // 已切歌但封面仍有效，至少写入缓存供列表用
                    CoverCache.put(song.source, song.id, pic)
                }
            }
        }
    }

    private fun loadLyric(song: Song, forceRefresh: Boolean = false) {
        lyricJob.cancel()
        lyricState.value = LyricState.Loading
        lyricJob = scope.launch {
            val pair = api.lyric(song, forceRefresh = forceRefresh)
            if (currentSong.value?.key != song.key) return@launch
            val parsed = LrcParser.parseResult(pair?.first, pair?.second)
            lyricState.value = if (parsed.lines.isEmpty()) {
                LyricState.Empty
            } else {
                LyricState.Ready(parsed.lines, parsed.isSynced)
            }
        }
    }

    fun reloadLyric() = currentSong.value?.let { loadLyric(it, forceRefresh = true) }

    // ---------- 收藏 ----------

    fun refreshFavorite(song: Song? = null) {
        val s = song ?: currentSong.value ?: return
        val mode = prefs.settings.value.appMode
        favoriteJob.cancel()
        favoriteJob = scope.launch {
            val fav = api.collectionCheck(s)
            if (currentSong.value?.key == s.key && prefs.settings.value.appMode == mode) {
                currentFavorite.value = fav
            }
        }
    }

    fun toggleFavorite() {
        val song = currentSong.value ?: return
        scope.launch {
            try {
                val (ok, msg) = if (currentFavorite.value) api.collectionRemove(song) else api.collectionAdd(song)
                if (ok || msg.contains("已收藏")) {
                    currentFavorite.value = !currentFavorite.value
                }
                _toasts.tryEmit(msg.ifEmpty { if (ok) "操作成功" else "操作失败" })
            } catch (e: Exception) {
                _toasts.tryEmit(e.message ?: "操作失败")
            }
        }
    }

    fun toast(message: String) = _toasts.tryEmit(message)

    /** UI 轮的进度Ticker。 */
    suspend fun tickPosition(intervalMs: Long = 500, onTick: (posMs: Long, durationMs: Long) -> Unit) {
        while (true) {
            onTick(positionMs(), durationMs())
            delay(intervalMs)
        }
    }
}
