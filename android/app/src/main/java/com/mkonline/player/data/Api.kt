package com.mkonline.player.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class ApiException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 统一数据访问层：支持双运行模式无缝切换：
 *  - [AppMode.SERVER]：通过自建 api.php 代理音源并读写服务端收藏/失效清除记录
 *  - [AppMode.DIRECT]：客户端通过 [DirectMeting] 直连上游音源，收藏与失效清除记录读写本机 [Prefs]
 *
 * 返回结构与 Web 端保持一致：
 *  - search     -> [{id,name,artist:[],album,source,url_id,pic_id,lyric_id,...}]
 *  - url        -> {url, br?, size?}
 *  - pic        -> {url}
 *  - lyric      -> {lyric, tlyric}
 *  - playlist   -> {playlist:{name,coverImgUrl,creator:{...},tracks:[...]}}（网易云原生格式）
 *  - comments   -> {hot_comment:[{user:{name,avatar},time,content}], comment:[...]}
 *  - collections-> {success,message?,collections?,collected?,removed?}
 *  - download   -> {code:1|0,url,msg}
 */
class Api(private val prefs: Prefs) {

    private fun settings(): Settings = prefs.settings.value
    private val isDirect: Boolean get() = settings().appMode == AppMode.DIRECT

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** 探测 CDN 可达性用：短超时，避免检测流程被单首慢响应拖住。 */
    private val probeClient = client.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val direct = DirectMeting(client) { settings().neteaseCookie }

    /** 串行化服务端 collections.json / removed.json 写操作，避免 api.php 无文件锁时并发写覆盖。 */
    private val serverWriteMutex = Mutex()

    // ---------- 地址规范化 ----------

    /** serverUrl 兼容填 "http://host"、“host”、“http://host/子目录” 或完整 api.php 地址。 */
    private fun endpoint(): String {
        var base = settings().serverUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw ApiException("请先在设置中填写服务器地址")
        if (!base.startsWith("http://") && !base.startsWith("https://")) base = "http://$base"
        return if (base.endsWith(".php")) base else "$base/api.php"
    }

    /** 推荐服务域名：优先独立配置，否则在服务端模式下回落为 API 服务器 origin。 */
    private fun recommendOrigin(): String {
        val custom = settings().recommendDomain.trim().trimEnd('/')
        if (custom.isNotEmpty()) {
            return if (custom.startsWith("http://") || custom.startsWith("https://")) custom else "https://$custom"
        }
        if (isDirect) throw ApiException("直连模式下请先在设置中填写推荐服务域名")
        val ep = endpoint()
        val idx = ep.indexOf("/", ep.indexOf("://") + 3)
        return if (idx > 0) ep.substring(0, idx) else ep
    }

    private fun ensureServerAuthed() {
        val s = settings()
        if (s.serverUrl.isBlank() || !s.authenticated) {
            throw ApiException("请先登录一次服务器后再执行收藏互导")
        }
    }

    // ---------- 基础请求 ----------

    /** 同步 POST 表单，返回 body 字符串，供协程与 ExoPlayer 加载线程（ResolvingDataSource）共用。 */
    private fun postBlocking(params: Map<String, String>): String {
        val b = FormBody.Builder()
        params.forEach { (k, v) -> b.add(k, v) }
        val req = Request.Builder().url(endpoint()).post(b.build()).build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw ApiException("HTTP ${resp.code}")
            return body
        }
    }

    private fun jsonObject(body: String): JSONObject =
        runCatching { JSONObject(body) }.getOrElse { throw ApiException("服务器返回格式错误") }

    // ---------- 认证 ----------

    suspend fun auth(password: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val o = jsonObject(
            postBlocking(mapOf("types" to "auth", "password" to password))
        )
        o.optBoolean("success") to o.jsonStr("message")
    }

    // ---------- 搜索 ----------

    suspend fun search(
        keyword: String, source: String, page: Int = 1,
        count: Int = 20, filterVip: Boolean = true,
    ): List<Song> = withContext(Dispatchers.IO) {
        if (isDirect) {
            return@withContext direct.search(keyword, source, page, count, filterVip)
        }
        val body = postBlocking(
            mapOf(
                "types" to "search", "name" to keyword, "source" to source,
                "pages" to page.toString(), "count" to count.toString(),
                "filter_vip" to filterVip.toString(),
            )
        )
        runCatching { org.json.JSONArray(body) }
            .getOrElse { throw ApiException("搜索结果格式错误") }
            .songList(Song::fromSearchJson)
    }

    // ---------- 播放地址 ----------

    /** 原始 url 结果；空串表示取不到。 */
    private fun rawUrlBlocking(source: String, id: String): String {
        if (isDirect) {
            return direct.url(source, id)
        }
        val o = jsonObject(postBlocking(mapOf("types" to "url", "id" to id, "source" to source)))
        return o.jsonStr("url")
    }

    /**
     * 对齐 Web 端 ajaxUrl 的处理：
     * 网易云空链接回退 outer url；m7c/m8c 域名替换为 m7/m8。
     * 返回 "" 表示该歌曲当前无可用链接。
     */
    fun songUrlBlocking(source: String, id: String): String {
        if (id.isEmpty()) return ""
        var url = runCatching { rawUrlBlocking(source, id) }.getOrDefault("")
        if (source == "netease") {
            if (url.isEmpty()) {
                url = "https://music.163.com/song/media/outer/url?id=$id.mp3"
            } else {
                url = url.replace("m7c.music.", "m7.music.").replace("m8c.music.", "m8.music.")
            }
        }
        return url
    }

    suspend fun songUrl(song: Song): String {
        if (song.url.isNotEmpty()) return song.url
        return withContext(Dispatchers.IO) { songUrlBlocking(song.source, song.id.ifEmpty { song.urlId }) }
    }

    /**
     * 收藏有效性探测：新鲜解析播放地址（不走 song.url 短路）后，对 CDN 真实发
     * Range GET 验证可达（跟随重定向），避免“API 返回了链接但实际 403/404”的误报。
     */
    suspend fun probePlayable(song: Song): Boolean = withContext(Dispatchers.IO) {
        val url = songUrlBlocking(song.source, song.id.ifEmpty { song.urlId })
        if (url.isEmpty()) return@withContext false
        runCatching {
            probeClient.newCall(
                Request.Builder().url(url)
                    .header("Range", "bytes=0-0")
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
                    .build()
            ).execute().use { it.code in 200..399 }
        }.getOrDefault(false)
    }

    // ---------- 封面 ----------

    suspend fun picUrl(song: Song): String {
        if (song.pic.isNotEmpty()) return song.pic
        val picId = song.picId
        if (picId.isEmpty()) return ""
        return withContext(Dispatchers.IO) {
            runCatching {
                if (isDirect) {
                    direct.pic(song.source, picId)
                } else {
                    jsonObject(
                        postBlocking(mapOf("types" to "pic", "id" to picId, "source" to song.source))
                    ).jsonStr("url")
                }
            }.getOrDefault("")
        }
    }

    // ---------- 歌词 ----------

    /** @return lyric 原文与翻译；两者皆空返回 null。 */
    suspend fun lyric(song: Song): Pair<String, String>? {
        val id = song.lyricId.ifEmpty { song.id }
        if (id.isEmpty()) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                if (isDirect) {
                    direct.lyric(song.source, id)
                } else {
                    val o = jsonObject(
                        postBlocking(mapOf("types" to "lyric", "id" to id, "source" to song.source))
                    )
                    val lrc = o.jsonStr("lyric")
                    val tlyric = o.jsonStr("tlyric")
                    if (lrc.isBlank() && tlyric.isBlank()) null else lrc to tlyric
                }
            }.getOrNull()
        }
    }

    // ---------- 歌单 ----------

    /** types=playlist 返回网易云原生结构（服务端与直连模式共用同一解析逻辑）。 */
    suspend fun playlist(id: String): Sheet = withContext(Dispatchers.IO) {
        val root = if (isDirect) {
            direct.playlist(id)
        } else {
            jsonObject(postBlocking(mapOf("types" to "playlist", "id" to id)))
        }
        val p = root.optJSONObject("playlist") ?: throw ApiException("无法获取歌单信息")
        val creator = p.optJSONObject("creator")
        val tracks = p.optJSONArray("tracks")
        val songs = ArrayList<Song>(tracks?.length() ?: 0)
        if (tracks != null) {
            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                val sid = t.jsonStr("id")
                val al = t.optJSONObject("al")
                val artist = buildString {
                    val ar = t.optJSONArray("ar")
                    if (ar != null) for (j in 0 until ar.length()) {
                        if (j > 0) append("/")
                        append(ar.optJSONObject(j)?.jsonStr("name").orEmpty())
                    }
                }
                val picUrl = upgradeHttps(al?.jsonStr("picUrl").orEmpty())
                songs.add(
                    Song(
                        id = sid,
                        name = t.jsonStr("name"),
                        artist = artist,
                        album = al?.jsonStr("name").orEmpty(),
                        source = "netease",
                        urlId = sid,
                        picId = "",
                        lyricId = sid,
                        pic = if (picUrl.isEmpty()) "" else "$picUrl?param=300y300",
                    )
                )
            }
        }
        val coverUrl = upgradeHttps(p.jsonStr("coverImgUrl"))
        Sheet(
            id = id,
            name = p.jsonStr("name"),
            cover = if (coverUrl.isEmpty()) "" else "$coverUrl?param=200y200",
            creatorName = creator?.jsonStr("nickname").orEmpty(),
            creatorAvatar = upgradeHttps(creator?.jsonStr("avatarUrl").orEmpty()),
            songs = songs,
        )
    }

    // ---------- 评论 ----------

    /** @return hot to normal，对齐 Web 端 hot_comment / comment 两段。 */
    suspend fun comments(
        id: String, source: String, page: Int = 1, count: Int = 50,
    ): Pair<List<CommentItem>, List<CommentItem>> = withContext(Dispatchers.IO) {
        if (isDirect) {
            return@withContext direct.comments(id, source, page, count)
        }
        val root = jsonObject(
            postBlocking(
                mapOf(
                    "types" to "comments", "id" to id, "source" to source,
                    "pages" to page.toString(), "count" to count.toString(),
                )
            )
        )
        fun parse(key: String): List<CommentItem> {
            val arr = root.optJSONArray(key) ?: return emptyList()
            val out = ArrayList<CommentItem>(arr.length())
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val u = c.optJSONObject("user")
                out.add(
                    CommentItem(
                        id = c.jsonStr("id"),
                        userName = u?.jsonStr("name").orEmpty(),
                        avatar = u?.jsonStr("avatar").orEmpty(),
                        time = c.jsonStr("time"),
                        content = c.jsonStr("content"),
                    )
                )
            }
            return out
        }
        parse("hot_comment") to parse("comment")
    }

    // ---------- 收藏（按模式分流：服务端 api.php / 直连本机 Prefs） ----------

    private fun serverCollectionsListBlocking(): List<Song> {
        val o = jsonObject(postBlocking(mapOf("types" to "collections", "action" to "list")))
        if (!o.optBoolean("success")) {
            throw ApiException(o.jsonStr("message").ifEmpty { "获取服务端收藏失败" })
        }
        val arr = o.optJSONArray("collections")
        return arr?.songList(Song::fromJson) ?: emptyList()
    }

    private fun serverCollectionActionBlocking(
        action: String,
        song: Song,
        reason: String = "",
    ): Pair<Boolean, String> {
        val params = LinkedHashMap<String, String>().apply {
            put("types", "collections")
            put("action", action)
            put("id", song.id)
            put("source", song.source)
            put("name", song.name)
            put("artist", song.artist)
            put("album", song.album)
            put("pic", song.pic)
            put("url_id", song.urlId)
            put("pic_id", song.picId)
            put("lyric_id", song.lyricId)
            if (reason.isNotEmpty()) put("reason", reason)
        }
        val o = jsonObject(postBlocking(params))
        return o.optBoolean("success") to o.jsonStr("message")
    }

    suspend fun collectionsList(): List<Song> = withContext(Dispatchers.IO) {
        if (isDirect) prefs.loadLocalCollections() else serverCollectionsListBlocking()
    }

    suspend fun collectionAdd(song: Song): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (isDirect) prefs.addLocalCollection(song)
        else serverWriteMutex.withLock { serverCollectionActionBlocking("add", song) }
    }

    suspend fun collectionRemove(song: Song, reason: String = ""): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (isDirect) {
                prefs.removeLocalCollection(song, recordFailed = (reason == "failed"))
            } else {
                serverWriteMutex.withLock { serverCollectionActionBlocking("remove", song, reason) }
            }
        }

    suspend fun collectionCheck(song: Song): Boolean = withContext(Dispatchers.IO) {
        if (isDirect) return@withContext prefs.checkLocalCollection(song)
        runCatching {
            jsonObject(
                postBlocking(
                    mapOf(
                        "types" to "collections", "action" to "check",
                        "id" to song.id, "source" to song.source,
                    )
                )
            ).optBoolean("collected")
        }.getOrDefault(false)
    }

    // ---------- 失效清除记录（对齐 Web 端 collections/removed.json） ----------

    suspend fun removedList(): List<RemovedSong> = withContext(Dispatchers.IO) {
        if (isDirect) return@withContext prefs.loadLocalRemoved()
        val o = jsonObject(postBlocking(mapOf("types" to "collections", "action" to "removed_list")))
        if (!o.optBoolean("success")) {
            throw ApiException(o.jsonStr("message").ifEmpty { "获取失效清除记录失败" })
        }
        val arr = o.optJSONArray("removed") ?: return@withContext emptyList()
        val out = ArrayList<RemovedSong>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(RemovedSong.fromJson(it)) }
        }
        out
    }

    suspend fun removedRestore(song: Song): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (isDirect) return@withContext prefs.restoreLocalRemoved(song)
        serverWriteMutex.withLock {
            val o = jsonObject(
                postBlocking(
                    mapOf(
                        "types" to "collections",
                        "action" to "removed_restore",
                        "id" to song.id,
                        "source" to song.source,
                    )
                )
            )
            o.optBoolean("success") to o.jsonStr("message")
        }
    }

    suspend fun removedRemove(song: Song): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (isDirect) return@withContext prefs.removeLocalRemoved(song)
        serverWriteMutex.withLock {
            val o = jsonObject(
                postBlocking(
                    mapOf(
                        "types" to "collections",
                        "action" to "removed_remove",
                        "id" to song.id,
                        "source" to song.source,
                    )
                )
            )
            o.optBoolean("success") to o.jsonStr("message")
        }
    }

    suspend fun removedClear(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (isDirect) {
            prefs.clearLocalRemoved()
            return@withContext true to "清除记录已清空"
        }
        serverWriteMutex.withLock {
            val o = jsonObject(postBlocking(mapOf("types" to "collections", "action" to "removed_clear")))
            o.optBoolean("success") to o.jsonStr("message")
        }
    }

    // ---------- 收藏互导（服务端 ↔ 本机） ----------

    /**
     * 从服务端拉取收藏并合并导入到本机直连收藏（按 key 去重，保留本机原有顺序）。
     * @return Pair(新增数, 跳过重复数)
     */
    suspend fun importCollectionsFromServer(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        ensureServerAuthed()
        val serverSongs = serverCollectionsListBlocking()
        prefs.mergeIntoLocalCollections(serverSongs)
    }

    /**
     * 将本机直连收藏去重导出到服务端（串行写入，避免 PHP 写文件并发竞态；
     * 按倒序追加以保持“最新在前”的展示顺序）。
     * @return Triple(成功导出数, 跳过重复数, 失败数)
     */
    suspend fun exportCollectionsToServer(): Triple<Int, Int, Int> = withContext(Dispatchers.IO) {
        ensureServerAuthed()
        serverWriteMutex.withLock {
            val localSongs = prefs.loadLocalCollections()
            if (localSongs.isEmpty()) return@withLock Triple(0, 0, 0)
            val existingKeys = serverCollectionsListBlocking().mapTo(HashSet()) { it.key }
            val toExport = localSongs.filter { it.key !in existingKeys }
            val skipped = localSongs.size - toExport.size
            var added = 0
            var failed = 0
            for (song in toExport.asReversed()) {
                coroutineContext.ensureActive()
                val ok = runCatching { serverCollectionActionBlocking("add", song).first }.getOrDefault(false)
                if (ok) added++ else failed++
            }
            Triple(added, skipped, failed)
        }
    }

    // ---------- 下载 ----------

    /**
     * 获取可下载 URL：
     * - 服务端模式：经 api.php(types=download) 由服务端中转缓存
     * - 直连模式：直接返回解析出的 CDN 播放地址
     */
    suspend fun download(song: Song, playUrl: String): String = withContext(Dispatchers.IO) {
        if (isDirect) return@withContext playUrl
        val o = jsonObject(
            postBlocking(
                mapOf(
                    "types" to "download", "url" to playUrl, "name" to song.name,
                    "artist" to song.artist, "source" to song.source,
                )
            )
        )
        if (o.optInt("code") == 1 && o.jsonStr("url").isNotEmpty()) o.jsonStr("url")
        else throw ApiException(o.jsonStr("msg").ifEmpty { "下载失败" })
    }

    // ---------- 智能推荐 ----------

    private fun authedJson(): Pair<String, String> {
        val token = settings().recommendToken.trim()
        if (token.isEmpty()) throw ApiException("请先在设置中配置推荐服务 Token")
        return recommendOrigin() to token
    }

    /** 提交推荐任务，返回 task_id。 */
    suspend fun recommendStart(favorites: List<String>): String = withContext(Dispatchers.IO) {
        val (origin, token) = authedJson()
        val body = JSONObject().put("favorites", org.json.JSONArray(favorites)).toString()
        val req = Request.Builder()
            .url("$origin/api/v1/recommend/music?async=true")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code == 401) throw ApiException("鉴权失败(401)：请检查 Token")
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw ApiException("推荐请求失败: HTTP ${resp.code}")
            val o = runCatching { JSONObject(text) }.getOrElse { throw ApiException("推荐返回格式错误") }
            o.jsonStr("task_id").ifEmpty { throw ApiException("推荐服务未返回任务ID") }
        }
    }

    /** @return Triple(status, 推荐歌名列表, 错误信息) */
    suspend fun recommendPoll(taskId: String): Triple<String, List<String>, String> =
        withContext(Dispatchers.IO) {
            val (origin, token) = authedJson()
            val req = Request.Builder()
                .url("$origin/api/v1/recommend/result/$taskId")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw ApiException("查询任务状态失败: HTTP ${resp.code}")
                val o = runCatching { JSONObject(text) }.getOrElse { throw ApiException("轮询返回格式错误") }
                val status = o.jsonStr("status")
                val names = ArrayList<String>()
                o.optJSONObject("data")?.optJSONArray("items")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.jsonStr("name")
                            ?.takeIf { it.isNotBlank() }?.let(names::add)
                    }
                }
                Triple(status, names, o.jsonStr("error"))
            }
        }

    private fun upgradeHttps(url: String): String =
        if (url.startsWith("http://", ignoreCase = true)) "https://" + url.substring(7) else url
}
