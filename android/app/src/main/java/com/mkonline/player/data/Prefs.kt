package com.mkonline.player.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray

/** 播放模式，顺序与 Web 端的 rem.playmode 语义保持一致。 */
enum class PlayMode(val next: () -> PlayMode) {
    ORDER({ RANDOM }), RANDOM({ SINGLE }), SINGLE({ ORDER });

    companion object {
        fun fromInt(v: Int): PlayMode = entries.getOrElse(v) { ORDER }
    }
}

/** 主题模式：跟随系统 / 浅色 / 深色 */
enum class ThemeMode { SYSTEM, LIGHT, DARK;
    companion object {
        fun fromInt(v: Int): ThemeMode = entries.getOrElse(v) { SYSTEM }
    }
}

/** 运行模式：服务端模式（走 api.php）/ 直连模式（免服务端，客户端直连音源） */
enum class AppMode { SERVER, DIRECT;
    companion object {
        fun fromInt(v: Int): AppMode = entries.getOrElse(v) { SERVER }
    }
}

data class Settings(
    val appMode: AppMode = AppMode.SERVER,
    val serverUrl: String = "",
    val authenticated: Boolean = false,
    val neteaseCookie: String = "",
    val gdApiUrl: String = "",
    val autoFallbackSource: Boolean = true,
    val skipShortTrial: Boolean = true,
    val filterVip: Boolean = true,
    val filterJunk: Boolean = true,
    val hotCommentsOnly: Boolean = false,
    val recommendDomain: String = "",
    val recommendToken: String = "",
    val recommendSource: String = "auto",
    val recommendFavCount: Int = 20,
    val playMode: PlayMode = PlayMode.ORDER,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
)

/**
 * 本地持久化，对齐 Web 端 playerSavedata/playerReaddata，
 * 运行模式/后台地址/认证状态/设置/队列/历史/直连模式本地收藏都放这里。
 */
class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.getSharedPreferences("mkplayer", Context.MODE_PRIVATE)
    private val localLock = Any()

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<Settings> = _settings

    private val _history = MutableStateFlow<List<Song>>(loadHistory())
    val history: StateFlow<List<Song>> = _history

    private val _localSongs = MutableStateFlow<List<Song>>(loadLocalSongs())
    val localSongs: StateFlow<List<Song>> = _localSongs

    private fun load(): Settings = Settings(
        appMode = AppMode.fromInt(sp.getInt("appMode", 0)),
        serverUrl = sp.getString("serverUrl", "") ?: "",
        authenticated = sp.getBoolean("authenticated", false),
        neteaseCookie = sp.getString("neteaseCookie", "") ?: "",
        gdApiUrl = sp.getString("gdApiUrl", "") ?: "",
        autoFallbackSource = sp.getBoolean("autoFallbackSource", true),
        skipShortTrial = sp.getBoolean("skipShortTrial", true),
        filterVip = sp.getBoolean("filterVip", true),
        filterJunk = sp.getBoolean("filterJunk", true),
        hotCommentsOnly = sp.getBoolean("hotCommentsOnly", false),
        recommendDomain = sp.getString("recommendDomain", "") ?: "",
        recommendToken = sp.getString("recommendToken", "") ?: "",
        recommendSource = (sp.getString("recommendSource", "auto") ?: "auto").ifBlank { "auto" },
        recommendFavCount = sp.getInt("recommendFavCount", 20).coerceAtLeast(1),
        playMode = PlayMode.fromInt(sp.getInt("playMode", 0)),
        themeMode = ThemeMode.fromInt(sp.getInt("themeMode", 0)),
    )

    fun update(transform: (Settings) -> Settings) = synchronized(localLock) {
        val s = transform(_settings.value)
        sp.edit()
            .putInt("appMode", s.appMode.ordinal)
            .putString("serverUrl", s.serverUrl)
            .putBoolean("authenticated", s.authenticated)
            .putString("neteaseCookie", s.neteaseCookie)
            .putString("gdApiUrl", s.gdApiUrl)
            .putBoolean("autoFallbackSource", s.autoFallbackSource)
            .putBoolean("skipShortTrial", s.skipShortTrial)
            .putBoolean("filterVip", s.filterVip)
            .putBoolean("filterJunk", s.filterJunk)
            .putBoolean("hotCommentsOnly", s.hotCommentsOnly)
            .putString("recommendDomain", s.recommendDomain)
            .putString("recommendToken", s.recommendToken)
            .putString("recommendSource", s.recommendSource)
            .putInt("recommendFavCount", s.recommendFavCount)
            .putInt("playMode", s.playMode.ordinal)
            .putInt("themeMode", s.themeMode.ordinal)
            .apply()
        _settings.value = s
    }

    // ---------- 播放队列持久化 ----------

    fun saveQueue(queue: List<Song>, index: Int) = synchronized(localLock) {
        val arr = JSONArray()
        queue.forEach { arr.put(it.toJson()) }
        sp.edit()
            .putString("queue", arr.toString())
            .putInt("queueIndex", index)
            .apply()
    }

    fun loadQueue(): Pair<List<Song>, Int> = synchronized(localLock) {
        val raw = sp.getString("queue", null) ?: return@synchronized emptyList<Song>() to 0
        runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<Song>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { list.add(Song.fromJson(it)) }
            }
            val idx = sp.getInt("queueIndex", 0).coerceIn(0, (list.size - 1).coerceAtLeast(0))
            list to idx
        }.getOrElse { emptyList<Song>() to 0 }
    }

    // ---------- 播放历史（去重、最新在前、上限 100） ----------

    private fun readHistoryUnlocked(): MutableList<Song> {
        val raw = sp.getString("history", null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<Song>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { list.add(Song.fromJson(it)) }
            }
            list
        }.getOrElse { mutableListOf() }
    }

    fun loadHistory(): MutableList<Song> = synchronized(localLock) {
        readHistoryUnlocked()
    }

    fun saveHistory(list: List<Song>) = synchronized(localLock) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("history", arr.toString()).apply()
        _history.value = list.toList()
    }

    fun addHistory(song: Song) = synchronized(localLock) {
        val list = readHistoryUnlocked()
        list.removeAll { it.key == song.key }
        list.add(0, song)
        while (list.size > 100) list.removeAt(list.size - 1)
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("history", arr.toString()).apply()
        _history.value = list.toList()
    }

    fun clearHistory() = synchronized(localLock) {
        sp.edit().remove("history").apply()
        _history.value = emptyList()
    }

    // ---------- 服务端下发的搜索音源缓存（冷启动立即可用，联网后自动刷新） ----------

    fun saveServerSources(list: List<SourceOption>) = synchronized(localLock) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("serverSources", arr.toString()).apply()
    }

    fun loadServerSources(): List<SourceOption> = synchronized(localLock) {
        val raw = sp.getString("serverSources", null) ?: return@synchronized emptyList()
        runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<SourceOption>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { SourceOption.fromJson(it)?.let(out::add) }
            }
            out
        }.getOrElse { emptyList() }
    }

    // ---------- 直连模式本地收藏（最新在前，独立于服务端收藏） ----------

    private fun readLocalCollectionsUnlocked(): MutableList<Song> {
        val raw = sp.getString("localCollections", null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<Song>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { list.add(Song.fromJson(it)) }
            }
            list
        }.getOrElse { mutableListOf() }
    }

    private fun writeLocalCollectionsUnlocked(list: List<Song>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("localCollections", arr.toString()).apply()
    }

    fun loadLocalCollections(): List<Song> = synchronized(localLock) {
        readLocalCollectionsUnlocked()
    }

    fun addLocalCollection(song: Song): Pair<Boolean, String> = synchronized(localLock) {
        val list = readLocalCollectionsUnlocked()
        if (list.any { it.key == song.key }) return@synchronized false to "歌曲已收藏"
        list.add(0, song)
        writeLocalCollectionsUnlocked(list)
        true to "歌曲已收藏"
    }

    fun removeLocalCollection(song: Song, recordFailed: Boolean = false): Pair<Boolean, String> =
        synchronized(localLock) {
            val list = readLocalCollectionsUnlocked()
            val idx = list.indexOfFirst { it.key == song.key }
            if (idx < 0) return@synchronized false to "歌曲不在收藏列表中"
            val removed = list.removeAt(idx)
            writeLocalCollectionsUnlocked(list)
            if (recordFailed) {
                addLocalRemovedUnlocked(removed)
            }
            true to "歌曲已取消收藏"
        }

    fun checkLocalCollection(song: Song): Boolean = synchronized(localLock) {
        readLocalCollectionsUnlocked().any { it.key == song.key }
    }

    /**
     * 合并导入到本地收藏（按 key 去重，保留现有顺序并按导入源原有顺序追加）。
     * @return Pair(新增数, 跳过重复数)
     */
    fun mergeIntoLocalCollections(songs: List<Song>): Pair<Int, Int> = synchronized(localLock) {
        val list = readLocalCollectionsUnlocked()
        val existing = list.mapTo(HashSet()) { it.key }
        var added = 0
        var skipped = 0
        for (song in songs) {
            if (existing.add(song.key)) {
                list.add(song)
                added++
            } else {
                skipped++
            }
        }
        if (added > 0) writeLocalCollectionsUnlocked(list)
        added to skipped
    }

    // ---------- 直连模式本地失效清除记录（最新在前） ----------

    private fun readLocalRemovedUnlocked(): MutableList<RemovedSong> {
        val raw = sp.getString("localRemoved", null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<RemovedSong>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { list.add(RemovedSong.fromJson(it)) }
            }
            list
        }.getOrElse { mutableListOf() }
    }

    private fun writeLocalRemovedUnlocked(list: List<RemovedSong>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("localRemoved", arr.toString()).apply()
    }

    private fun addLocalRemovedUnlocked(song: Song) {
        val list = readLocalRemovedUnlocked()
        list.removeAll { it.song.key == song.key }
        list.add(0, RemovedSong(song = song, removedAt = System.currentTimeMillis() / 1000L))
        writeLocalRemovedUnlocked(list)
    }

    fun loadLocalRemoved(): List<RemovedSong> = synchronized(localLock) {
        readLocalRemovedUnlocked()
    }

    fun removeLocalRemoved(song: Song): Pair<Boolean, String> = synchronized(localLock) {
        val list = readLocalRemovedUnlocked()
        val removed = list.removeAll { it.song.key == song.key }
        if (!removed) return@synchronized false to "记录中不存在该歌曲"
        writeLocalRemovedUnlocked(list)
        true to "记录已删除"
    }

    fun clearLocalRemoved() = synchronized(localLock) {
        sp.edit().putString("localRemoved", "[]").apply()
    }

    fun restoreLocalRemoved(song: Song): Pair<Boolean, String> = synchronized(localLock) {
        val removedList = readLocalRemovedUnlocked()
        val idx = removedList.indexOfFirst { it.song.key == song.key }
        if (idx < 0) return@synchronized false to "记录中不存在该歌曲"
        val item = removedList.removeAt(idx)
        val collections = readLocalCollectionsUnlocked()
        val exists = collections.any { it.key == item.song.key }
        if (!exists) {
            collections.add(0, item.song)
            writeLocalCollectionsUnlocked(collections)
        }
        writeLocalRemovedUnlocked(removedList)
        true to (if (exists) "歌曲已在收藏中，已删除该记录" else "已恢复到收藏")
    }

    /**
     * 原位替换本地收藏（对齐 api.php collections&action=replace）：
     * - fromRemoved=false：在收藏列表中原位替换并保留原顺序，旧失效歌曲归档到 localRemoved
     * - fromRemoved=true：将新歌曲加入收藏（去重）并删除 localRemoved 中的旧失效记录
     */
    fun replaceLocalCollection(
        oldSong: Song,
        newSong: Song,
        fromRemoved: Boolean = false,
    ): Pair<Boolean, String> = synchronized(localLock) {
        val collections = readLocalCollectionsUnlocked()
        val removedList = readLocalRemovedUnlocked()
        val newExistsIdx = collections.indexOfFirst { it.key == newSong.key }

        if (fromRemoved) {
            if (newExistsIdx < 0) {
                collections.add(0, newSong)
                writeLocalCollectionsUnlocked(collections)
            }
            removedList.removeAll { it.song.key == oldSong.key }
            writeLocalRemovedUnlocked(removedList)
            return@synchronized true to (
                if (newExistsIdx >= 0) "新音源已在收藏中，已清理原失效记录"
                else "已替换为新音源并加入收藏"
            )
        }

        val oldIdx = collections.indexOfFirst { it.key == oldSong.key }
        if (oldIdx < 0) {
            if (newExistsIdx < 0) {
                collections.add(0, newSong)
                writeLocalCollectionsUnlocked(collections)
            }
            return@synchronized true to "已将新音源加入收藏"
        }

        val archived = collections[oldIdx]
        if (newExistsIdx >= 0 && newExistsIdx != oldIdx) {
            collections.removeAt(oldIdx)
        } else {
            collections[oldIdx] = newSong
        }
        writeLocalCollectionsUnlocked(collections)

        if (oldSong.key != newSong.key) {
            addLocalRemovedUnlocked(archived)
        }
        true to "已原位替换为新音源"
    }

    // ---------- 本地音乐库（纯本机存储，不与远端服务端同步） ----------

    private fun readLocalSongsUnlocked(): MutableList<Song> {
        val raw = sp.getString("localSongs", null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<Song>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { list.add(Song.fromJson(it)) }
            }
            list
        }.getOrElse { mutableListOf() }
    }

    private fun writeLocalSongsUnlocked(list: List<Song>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString("localSongs", arr.toString()).apply()
        _localSongs.value = list.toList()
    }

    fun loadLocalSongs(): List<Song> = synchronized(localLock) {
        readLocalSongsUnlocked()
    }

    /** 合并导入本地歌曲（按 url 或 key 去重，新导入的置顶），返回 Pair(新增数, 跳过重复数)。 */
    fun mergeLocalSongs(songs: List<Song>): Pair<Int, Int> = synchronized(localLock) {
        if (songs.isEmpty()) return@synchronized 0 to 0
        val current = readLocalSongsUnlocked()
        val existingKeys = current.mapTo(HashSet()) { it.key }
        val existingUrls = current.mapNotNullTo(HashSet()) { it.url.takeIf { u -> u.isNotEmpty() } }
        val toPrepend = ArrayList<Song>()
        var skipped = 0
        for (s in songs) {
            val dupByKey = s.key in existingKeys
            val dupByUrl = s.url.isNotEmpty() && s.url in existingUrls
            if (dupByKey || dupByUrl) {
                skipped++
            } else {
                existingKeys.add(s.key)
                if (s.url.isNotEmpty()) existingUrls.add(s.url)
                toPrepend.add(s)
            }
        }
        if (toPrepend.isNotEmpty()) {
            current.addAll(0, toPrepend)
            writeLocalSongsUnlocked(current)
        }
        toPrepend.size to skipped
    }

    fun updateLocalSongPic(songId: String, picUri: String) = synchronized(localLock) {
        if (picUri.isEmpty()) return@synchronized
        val current = readLocalSongsUnlocked()
        val idx = current.indexOfFirst { it.source == "local" && it.id == songId }
        if (idx >= 0 && current[idx].pic != picUri) {
            current[idx] = current[idx].copy(pic = picUri)
            writeLocalSongsUnlocked(current)
        }
    }

    fun removeLocalSong(song: Song): Boolean = synchronized(localLock) {
        val current = readLocalSongsUnlocked()
        val removed = current.removeAll { it.key == song.key }
        if (removed) writeLocalSongsUnlocked(current)
        removed
    }

    fun clearLocalSongs() = synchronized(localLock) {
        writeLocalSongsUnlocked(emptyList())
    }
}
