package com.mkonline.player.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

class ApiException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 解析出的可播放音频流（含 B 站等音源所需的自定义请求头，如 Referer，以及自动换源后的实际曲目）。 */
data class ResolvedStream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val resolvedSource: String = "",
    val fallbackSong: Song? = null,
)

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
class Api(
    private val prefs: Prefs,
    private val localMusic: LocalMusicRepo? = null,
) {

    companion object {
        /** 客户端内置默认音源（直连/离线模式固定使用，服务端模式拉取失败时作兜底）。 */
        val DEFAULT_SOURCES: List<SourceOption> = listOf(
            SourceOption("all", "聚合"),
            SourceOption("netease", "网易云"),
            SourceOption("tencent", "QQ音乐"),
            SourceOption("joox", "JOOX"),
            SourceOption("bilibili", "B站"),
            SourceOption("kugou", "酷狗"),
            SourceOption("kuwo", "酷我"),
            SourceOption("audius", "Audius"),
        )

        private val ASCII_ONLY_REGEX = Regex("""^[\u0020-\u007E]+$""")
    }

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

    private val direct = DirectMeting(
        client = client,
        neteaseCookie = { settings().neteaseCookie },
        gdApiUrl = { settings().gdApiUrl },
    )

    /** 自动换源兜底专用短超时直连实例，避免切歌加载在多源超时时长时间阻塞。 */
    private val fallbackDirect = DirectMeting(
        client = probeClient,
        neteaseCookie = { settings().neteaseCookie },
        gdApiUrl = { settings().gdApiUrl },
    )

    /** 串行化服务端 collections.json / removed.json 写操作，避免并发写覆盖。 */
    private val serverWriteMutex = Mutex()

    private data class CachedStream(
        val stream: ResolvedStream,
        val expiresAtMs: Long,
    )

    private val streamCacheLock = Any()
    private val resolvedStreamCache = object : LinkedHashMap<String, CachedStream>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedStream>?) =
            size > 64
    }
    /** 近期已确认播放失败的主源键（3 分钟内跳过主源，直走跨源兜底），避免死链反复重试。 */
    private val deadPrimaryUntilMs = object : LinkedHashMap<String, Long>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) =
            size > 128
    }

    private fun streamCacheKey(source: String, id: String): String {
        val s = settings()
        val modeTag = if (s.appMode == AppMode.DIRECT) "direct" else "server:${s.serverUrl.trim()}"
        return "$modeTag|${s.autoFallbackSource}|$source:$id"
    }

    fun getCachedResolvedStream(source: String, id: String): ResolvedStream? {
        val key = streamCacheKey(source, id)
        val now = System.currentTimeMillis()
        synchronized(streamCacheLock) {
            val hit = resolvedStreamCache[key] ?: return null
            if (hit.expiresAtMs > now) return hit.stream
            resolvedStreamCache.remove(key)
            return null
        }
    }

    private fun putCachedResolvedStream(source: String, id: String, stream: ResolvedStream) {
        val key = streamCacheKey(source, id)
        val ttlMs = 8L * 60L * 1000L
        synchronized(streamCacheLock) {
            resolvedStreamCache[key] = CachedStream(stream, System.currentTimeMillis() + ttlMs)
        }
    }

    fun invalidateResolvedStream(source: String, id: String) {
        val suffix = "|$source:$id"
        synchronized(streamCacheLock) {
            val it = resolvedStreamCache.keys.iterator()
            while (it.hasNext()) {
                if (it.next().endsWith(suffix)) it.remove()
            }
        }
    }

    /** 标记某首曲目的主源刚播放失败（3 分钟内解析时直接跳过主源，尝试跨源兜底）。 */
    fun markPrimaryDead(source: String, id: String) {
        val key = "$source:$id"
        synchronized(streamCacheLock) {
            deadPrimaryUntilMs[key] = System.currentTimeMillis() + 3L * 60L * 1000L
        }
        invalidateResolvedStream(source, id)
    }

    private fun isPrimaryMarkedDead(source: String, id: String): Boolean {
        val key = "$source:$id"
        val now = System.currentTimeMillis()
        synchronized(streamCacheLock) {
            val exp = deadPrimaryUntilMs[key] ?: return false
            if (exp > now) return true
            deadPrimaryUntilMs.remove(key)
            return false
        }
    }

    fun wasLastStreamFallback(source: String, id: String): Boolean =
        getCachedResolvedStream(source, id)?.fallbackSong != null

    fun clearResolvedStreamCache() {
        synchronized(streamCacheLock) {
            resolvedStreamCache.clear()
            deadPrimaryUntilMs.clear()
        }
    }

    // ---------- 地址规范化 ----------

    /** serverUrl 兼容填 "http://host"、“host”、“http://host/子目录” 或完整 api.php 地址。 */
    private fun endpoint(): String {
        var base = settings().serverUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw ApiException("请先在设置中填写服务器地址")
        if (!base.startsWith("http://", ignoreCase = true) && !base.startsWith("https://", ignoreCase = true)) {
            base = "http://$base"
        }
        return if (base.endsWith(".php", ignoreCase = true)) base else "$base/api.php"
    }

    /** 推荐服务域名：优先独立配置，否则在服务端模式下回落为 API 服务器 origin。 */
    private fun recommendOrigin(): String {
        val custom = settings().recommendDomain.trim().trimEnd('/')
        if (custom.isNotEmpty()) {
            return if (custom.startsWith("http://", ignoreCase = true) || custom.startsWith("https://", ignoreCase = true)) {
                custom
            } else {
                "https://$custom"
            }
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
    private fun postBlocking(params: Map<String, String>, httpClient: OkHttpClient = client): String {
        val b = FormBody.Builder()
        params.forEach { (k, v) -> b.add(k, v) }
        val req = Request.Builder().url(endpoint()).post(b.build()).build()
        httpClient.newCall(req).execute().use { resp ->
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

    // ---------- 搜索音源列表 ----------

    /**
     * 获取当前可用搜索音源：
     * - 直连模式：直接使用客户端内置默认列表
     * - 服务端模式：从 api.php?types=sources 拉取最新顺序与开关并缓存，网络异常时回退上次缓存或默认列表
     */
    suspend fun searchSources(): List<SourceOption> = withContext(Dispatchers.IO) {
        if (isDirect) return@withContext DEFAULT_SOURCES
        val remote = runCatching {
            val o = jsonObject(postBlocking(mapOf("types" to "sources"), httpClient = probeClient))
            if (!o.optBoolean("success")) return@runCatching emptyList<SourceOption>()
            val arr = o.optJSONArray("sources") ?: return@runCatching emptyList<SourceOption>()
            val out = ArrayList<SourceOption>(arr.length())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { SourceOption.fromJson(it)?.let(out::add) }
            }
            out
        }.getOrDefault(emptyList())
        if (remote.isNotEmpty()) {
            prefs.saveServerSources(remote)
            remote
        } else {
            prefs.loadServerSources().ifEmpty { DEFAULT_SOURCES }
        }
    }

    // ---------- 搜索 ----------

    suspend fun search(
        keyword: String, source: String, page: Int = 1,
        count: Int = 20, filterVip: Boolean = true, filterJunk: Boolean = true,
    ): List<Song> = withContext(Dispatchers.IO) {
        if (source == "all") {
            if (page > 1) return@withContext emptyList()
            return@withContext aggregateSearchInternal(
                keyword = keyword,
                perSource = 3,
                filterVip = filterVip,
                filterJunk = filterJunk,
                excludeSource = "",
            )
        }
        searchBlocking(keyword, source, page, count, filterVip)
    }

    /** 跨其他音源搜索同款替代（排除歌曲原失效源，可按设置过滤 DJ/Live/变速排序）。 */
    suspend fun searchAlternatives(
        song: Song,
        perSource: Int = 3,
        filterVip: Boolean = true,
        filterJunk: Boolean = true,
    ): List<Song> = withContext(Dispatchers.IO) {
        val query = "${song.name} ${song.artist}".trim()
        if (query.isEmpty()) return@withContext emptyList()
        aggregateSearchInternal(
            keyword = query,
            perSource = perSource,
            filterVip = filterVip,
            filterJunk = filterJunk,
            excludeSource = song.source,
            targetName = song.name,
            targetArtist = song.artist,
        )
    }

    private suspend fun aggregateSearchInternal(
        keyword: String,
        perSource: Int,
        filterVip: Boolean,
        filterJunk: Boolean,
        excludeSource: String,
        targetName: String = keyword,
        targetArtist: String = "",
    ): List<Song> {
        if (!isDirect) {
            val params = LinkedHashMap<String, String>().apply {
                put("types", "search")
                put("name", keyword)
                put("source", "all")
                put("pages", "1")
                put("per_source", perSource.toString())
                put("filter_vip", filterVip.toString())
                put("filter_junk", filterJunk.toString())
                if (excludeSource.isNotEmpty()) put("exclude_source", excludeSource)
                if (targetName.isNotBlank()) put("target_name", targetName)
                if (targetArtist.isNotBlank()) put("target_artist", targetArtist)
            }
            val body = postBlocking(params)
            val list = runCatching { org.json.JSONArray(body) }
                .getOrElse { throw ApiException("聚合搜索结果格式错误") }
                .songList(Song::fromSearchJson)
            return if (targetArtist.isNotEmpty()) SongMatcher.rankCandidates(list, targetName, targetArtist, filterJunk) else list
        }

        // 直连模式：协程并发搜多路音源，各源内部按设置打分后轮询交错合并
        val sources = buildList {
            add("joox")
            add("netease")
            add("bilibili")
            add("kugou")
            add("kuwo")
            if (ASCII_ONLY_REGEX.matches(keyword)) add("audius")
        }.filter { it != excludeSource }

        val buckets = coroutineScope {
            sources.map { src ->
                async(Dispatchers.IO) {
                    val raw = runCatching {
                        direct.search(keyword, src, page = 1, count = 8, filterVip = filterVip)
                    }.getOrDefault(emptyList())
                    SongMatcher.rankCandidates(raw, targetName, targetArtist, filterJunk).take(perSource)
                }
            }.awaitAll().filter { it.isNotEmpty() }
        }

        val merged = ArrayList<Song>()
        val seen = HashSet<String>()
        for (round in 0 until perSource) {
            for (bucket in buckets) {
                val s = bucket.getOrNull(round) ?: continue
                if (seen.add(s.key)) merged.add(s)
            }
        }
        return merged
    }

    /**
     * 智能推荐专用跨源择优匹配：
     * 按配置的首选源优先搜索，开启 [filterJunk] 时用 [SongMatcher] 过滤 DJ / Live / 变速 / 伴奏版本；
     * 若当前源无结果、429 限流或仅有低质变体，自动顺延下一个备选源。
     */
    suspend fun searchBestForRecommend(
        name: String,
        artist: String,
        preferredSource: String,
        filterVip: Boolean,
        rateLimited: MutableSet<String>,
        filterJunk: Boolean = true,
    ): Song? = withContext(Dispatchers.IO) {
        val query = "$name $artist".trim()
        if (query.isEmpty()) return@withContext null
        val defaultChain = listOf("joox", "netease", "bilibili", "kuwo")
        val chain = if (preferredSource.isBlank() || preferredSource == "auto" || preferredSource == "all") {
            defaultChain
        } else {
            buildList {
                add(preferredSource)
                defaultChain.forEach { if (it != preferredSource) add(it) }
            }
        }

        var backup: Pair<Song, Int>? = null
        for (src in chain) {
            if (src in rateLimited) continue
            val list = try {
                searchBlocking(query, src, page = 1, count = 15, filterVip = filterVip)
            } catch (e: ApiException) {
                if (e.message?.contains("429") == true) {
                    rateLimited.add(src)
                }
                emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            val picked = SongMatcher.pickBestCandidate(list, name, artist, filterJunk) ?: continue
            if (!filterJunk || !SongMatcher.isLowQualityVariant(picked.second)) {
                return@withContext picked.first
            }
            if (backup == null || picked.second > backup.second) {
                backup = picked
            }
        }
        backup?.first
    }

    // ---------- 播放地址 ----------

    /** 原始 url 结果；空串表示取不到。 */
    private fun rawUrlBlocking(source: String, id: String, fast: Boolean = false): String {
        if (isDirect) {
            return (if (fast) fallbackDirect else direct).url(source, id)
        }
        val o = jsonObject(
            postBlocking(
                mapOf("types" to "url", "id" to id, "source" to source),
                httpClient = if (fast) probeClient else client,
            )
        )
        return resolveRelativeServerUrl(o.jsonStr("url"))
    }

    /** 兼容服务端返回相对路径（如 api.php?types=bili_stream&id=...）。 */
    private fun resolveRelativeServerUrl(raw: String): String {
        val u = raw.trim()
        if (u.isEmpty()) return ""
        if (u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true)) {
            return u
        }
        val base = runCatching { endpoint().toHttpUrlOrNull() }.getOrNull() ?: return u
        return base.resolve(u)?.toString() ?: u
    }

    /** 按音源和目标 CDN 补齐播放/下载/探活所需的请求头（B 站 CDN 强校验 Referer + 桌面 UA）。 */
    fun streamHeadersFor(source: String, url: String): Map<String, String> {
        if (DirectMeting.isBilibiliCdnUrl(url) || (isDirect && source == "bilibili")) {
            return mapOf(
                "Referer" to "https://www.bilibili.com/",
                "User-Agent" to DirectMeting.DESKTOP_UA,
            )
        }
        return emptyMap()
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

    private fun probeUrlBlocking(url: String, headers: Map<String, String> = emptyMap()): Boolean {
        if (url.isEmpty()) return false
        return runCatching {
            val req = Request.Builder().url(url)
                .header("Range", "bytes=0-0")
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36")
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .build()
            probeClient.newCall(req).execute().use { resp ->
                if (resp.code !in 200..399) return@use false
                val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                // 排除重定向到网页错误页（如网易云 outer/url 下架跳转 404/text/html）
                !ct.startsWith("text/html")
            }
        }.getOrDefault(false)
    }

    /**
     * 解析实际播放流（供 ExoPlayer / 下载使用）：
     * 1. 先按歌曲自身 source 解析；
     * 2. 若开启「播放失败自动换源」且主源无可用直链（或网易云仅回落到 outer/url 且探活失败），
     *    按 joox → kuwo → bilibili 顺序跨源搜同名歌兜底。
     */
    fun resolvePlayableStreamBlocking(
        source: String,
        id: String,
        name: String = "",
        artist: String = "",
    ): ResolvedStream? {
        getCachedResolvedStream(source, id)?.let { return it }

        val skipPrimary = isPrimaryMarkedDead(source, id) && settings().autoFallbackSource && name.isNotBlank()
        var primary = ""
        var isNeteaseOuterFallback = false
        var outerProbeFailed = false

        if (!skipPrimary) {
            val rawPrimary = runCatching { rawUrlBlocking(source, id) }.getOrDefault("")
            primary = rawPrimary
            if (source == "netease") {
                if (primary.isEmpty()) {
                    primary = "https://music.163.com/song/media/outer/url?id=$id.mp3"
                    isNeteaseOuterFallback = true
                } else {
                    primary = primary.replace("m7c.music.", "m7.music.").replace("m8c.music.", "m8.music.")
                }
            }

            if (primary.isNotEmpty() && !isNeteaseOuterFallback) {
                return ResolvedStream(primary, streamHeadersFor(source, primary), source).also {
                    putCachedResolvedStream(source, id, it)
                }
            }
            if (isNeteaseOuterFallback) {
                val hdr = streamHeadersFor(source, primary)
                if (!settings().autoFallbackSource || name.isBlank()) {
                    return ResolvedStream(primary, hdr, source).also {
                        putCachedResolvedStream(source, id, it)
                    }
                }
                if (probeUrlBlocking(primary, hdr)) {
                    return ResolvedStream(primary, hdr, source).also {
                        putCachedResolvedStream(source, id, it)
                    }
                }
                outerProbeFailed = true
            }
        }

        if (settings().autoFallbackSource && name.isNotBlank()) {
            val fallback = tryFallbackStreamBlocking(source, name, artist)
            if (fallback != null) {
                putCachedResolvedStream(source, id, fallback)
                return fallback
            }
        }

        // 若主源已探活失败或已标记失效，直接返回 null 让播放器立刻触发自动切下一首，不再白白再请求死链
        return if (primary.isNotEmpty() && !outerProbeFailed && !skipPrimary) {
            ResolvedStream(primary, streamHeadersFor(source, primary), source).also {
                if (!isNeteaseOuterFallback) putCachedResolvedStream(source, id, it)
            }
        } else {
            null
        }
    }

    private fun tryFallbackStreamBlocking(
        failedSource: String,
        name: String,
        artist: String,
    ): ResolvedStream? {
        val cleanName = DirectMeting.cleanTitleForLyric(name).ifEmpty { name.trim() }
        if (cleanName.isEmpty()) return null
        val query = "$cleanName ${artist.trim()}".trim()
        val normTarget = normalizeMatchKey(cleanName)
        val fallbackSources = listOf("joox", "kuwo", "bilibili").filter { it != failedSource }
        // 使用单调时钟严格控制跨源兜底总耗时预算（10 秒），避免系统校时跳变或切歌卡住不跳下一首
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L)

        for (candSource in fallbackSources) {
            if (System.nanoTime() >= deadlineNs) break
            val candidates = runCatching {
                searchBlocking(query, candSource, page = 1, count = 5, filterVip = false, fast = true)
            }.getOrDefault(emptyList())
            if (candidates.isEmpty()) continue

            val ordered = candidates.sortedByDescending { cand ->
                val n = normalizeMatchKey(cand.name)
                when {
                    n == normTarget -> 3
                    n.contains(normTarget) || normTarget.contains(n) -> 2
                    else -> 1
                }
            }
            for (cand in ordered.take(2)) {
                if (System.nanoTime() >= deadlineNs) break
                val candUrl = runCatching {
                    rawUrlBlocking(candSource, cand.urlId.ifEmpty { cand.id }, fast = true)
                }.getOrDefault("")
                if (candUrl.isEmpty() || System.nanoTime() >= deadlineNs) continue
                val headers = streamHeadersFor(candSource, candUrl)
                if (probeUrlBlocking(candUrl, headers)) {
                    return ResolvedStream(candUrl, headers, candSource, fallbackSong = cand)
                }
            }
        }
        return null
    }

    private fun searchBlocking(
        keyword: String,
        source: String,
        page: Int,
        count: Int,
        filterVip: Boolean,
        fast: Boolean = false,
    ): List<Song> {
        if (isDirect) {
            return (if (fast) fallbackDirect else direct).search(keyword, source, page, count, filterVip)
        }
        val body = postBlocking(
            mapOf(
                "types" to "search", "name" to keyword, "source" to source,
                "pages" to page.toString(), "count" to count.toString(),
                "filter_vip" to filterVip.toString(),
            ),
            httpClient = if (fast) probeClient else client,
        )
        return runCatching { org.json.JSONArray(body) }
            .getOrElse { throw ApiException("搜索结果格式错误") }
            .songList(Song::fromSearchJson)
    }

    private fun normalizeMatchKey(text: String): String =
        text.lowercase(Locale.US).replace(Regex("""[\s\-_()（）【】\[\]《》'"]+"""), "")

    suspend fun songUrl(song: Song): String {
        if (song.url.isNotEmpty()) return song.url
        return withContext(Dispatchers.IO) { songUrlBlocking(song.source, song.urlId.ifEmpty { song.id }) }
    }

    suspend fun resolvePlayableStream(song: Song): ResolvedStream? {
        if (song.url.isNotEmpty()) {
            return ResolvedStream(song.url, streamHeadersFor(song.source, song.url), song.source)
        }
        return withContext(Dispatchers.IO) {
            resolvePlayableStreamBlocking(song.source, song.urlId.ifEmpty { song.id }, song.name, song.artist)
        }
    }

    /**
     * 收藏有效性探测：新鲜解析播放地址（不走 song.url 短路、不走自动换源）后，对 CDN 真实发
     * Range GET 验证可达（跟随重定向），避免“API 返回了链接但实际 403/404”的误报。
     */
    suspend fun probePlayable(song: Song): Boolean = withContext(Dispatchers.IO) {
        if (song.isLocal) {
            return@withContext localMusic?.isUriAccessible(song.url) ?: song.url.isNotEmpty()
        }
        val url = songUrlBlocking(song.source, song.urlId.ifEmpty { song.id })
        if (url.isEmpty()) return@withContext false
        probeUrlBlocking(url, streamHeadersFor(song.source, url))
    }

    // ---------- 封面 ----------

    suspend fun picUrl(song: Song): String {
        if (song.pic.isNotEmpty()) return song.pic
        if (song.isLocal) {
            return withContext(Dispatchers.IO) {
                localMusic?.extractAndCacheCoverBlocking(song).orEmpty()
            }
        }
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
    suspend fun lyric(song: Song, forceRefresh: Boolean = false): Pair<String, String>? {
        val id = song.lyricId.ifEmpty { song.id }
        if (id.isEmpty() && song.name.isBlank() && !song.isLocal) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                // 优先读取用户为该歌曲导入（或同目录同名）的本地 .lrc 歌词
                val localLrc = localMusic?.loadLocalLyricBlocking(song)
                if (!localLrc.isNullOrBlank()) {
                    return@runCatching DirectMeting.cleanLyricText(localLrc) to ""
                }

                // 本地歌曲不依赖远端自建服，直接走客户端三级歌词兜底链（网易云免费歌词 → LRCLIB）
                if (song.isLocal) {
                    val cleanArtist = if (song.artist == "本地音乐") "" else song.artist
                    return@runCatching direct.lyricFallbackChain("local", song.name, cleanArtist)
                }

                if (isDirect) {
                    var plainCandidate: Pair<String, String>? = null
                    val primary = if (id.isNotEmpty()) {
                        runCatching { direct.lyric(song.source, id) }.getOrNull()
                    } else null
                    if (primary != null) {
                        if (DirectMeting.hasLrcTimestamps(primary.first) || DirectMeting.hasLrcTimestamps(primary.second)) {
                            return@runCatching primary
                        }
                        plainCandidate = primary
                    }

                    // 若播放时走过自动换源，尝试从换源后的实际曲目取歌词
                    val fallbackSong = getCachedResolvedStream(song.source, song.urlId.ifEmpty { song.id })?.fallbackSong
                    if (fallbackSong != null) {
                        val fbId = fallbackSong.lyricId.ifEmpty { fallbackSong.id }
                        val fbPair = if (fbId.isNotEmpty()) {
                            runCatching { direct.lyric(fallbackSong.source, fbId) }.getOrNull()
                        } else null
                        if (fbPair != null) {
                            if (DirectMeting.hasLrcTimestamps(fbPair.first) || DirectMeting.hasLrcTimestamps(fbPair.second)) {
                                return@runCatching fbPair
                            }
                            if (plainCandidate == null) plainCandidate = fbPair
                        }
                    }

                    // 三级兜底链：网易云免费歌词 → LRCLIB
                    val chainPair = runCatching {
                        direct.lyricFallbackChain(
                            source = song.source,
                            name = song.name,
                            artist = song.artist,
                            excludeId = if (song.source == "netease") id else "",
                        )
                    }.getOrNull()
                    if (chainPair != null) {
                        if (DirectMeting.hasLrcTimestamps(chainPair.first) || DirectMeting.hasLrcTimestamps(chainPair.second)) {
                            return@runCatching chainPair
                        }
                        if (plainCandidate == null) plainCandidate = chainPair
                    }
                    plainCandidate
                } else {
                    val params = LinkedHashMap<String, String>().apply {
                        put("types", "lyric")
                        put("id", id)
                        put("source", song.source)
                        put("name", song.name)
                        put("artist", song.artist)
                        if (forceRefresh) put("nocache", "1")
                    }
                    val o = jsonObject(postBlocking(params))
                    val lrc = DirectMeting.cleanLyricText(o.jsonStr("lyric"))
                    val tlyric = DirectMeting.cleanLyricText(o.jsonStr("tlyric"))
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
                        pic = appendPicParam(picUrl, "param=300y300"),
                    )
                )
            }
        }
        val coverUrl = upgradeHttps(p.jsonStr("coverImgUrl"))
        Sheet(
            id = id,
            name = p.jsonStr("name"),
            cover = appendPicParam(coverUrl, "param=200y200"),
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
        if (isDirect) {
            prefs.addLocalCollection(song)
        } else if (song.isLocal) {
            false to "本地歌曲仅保存在本机「本地音乐」中，不同步到服务端"
        } else {
            serverWriteMutex.withLock { serverCollectionActionBlocking("add", song) }
        }
    }

    suspend fun collectionRemove(song: Song, reason: String = ""): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            if (isDirect) {
                prefs.removeLocalCollection(song, recordFailed = (reason == "failed"))
            } else if (song.isLocal) {
                false to "本地歌曲未同步到服务端"
            } else {
                serverWriteMutex.withLock { serverCollectionActionBlocking("remove", song, reason) }
            }
        }

    suspend fun collectionCheck(song: Song): Boolean = withContext(Dispatchers.IO) {
        if (isDirect) return@withContext prefs.checkLocalCollection(song)
        if (song.isLocal) return@withContext false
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
        if (song.isLocal) return@withContext false to "本地歌曲不同步到服务端"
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
        if (song.isLocal) return@withContext false to "本地歌曲不同步到服务端"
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

    /** 原位替换失效歌曲（或从失效清除记录替换为新音源并重新收藏）。 */
    suspend fun collectionReplace(
        oldSong: Song,
        newSong: Song,
        fromRemoved: Boolean = false,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        if (isDirect) {
            return@withContext prefs.replaceLocalCollection(oldSong, newSong, fromRemoved)
        }
        if (oldSong.isLocal || newSong.isLocal) {
            return@withContext false to "本地歌曲不同步到服务端"
        }
        serverWriteMutex.withLock {
            val o = jsonObject(
                postBlocking(
                    mapOf(
                        "types" to "collections",
                        "action" to "replace",
                        "old_id" to oldSong.id,
                        "old_source" to oldSong.source,
                        "from_removed" to if (fromRemoved) "1" else "0",
                        "id" to newSong.id,
                        "source" to newSong.source,
                        "name" to newSong.name,
                        "artist" to newSong.artist,
                        "album" to newSong.album,
                        "pic" to newSong.pic,
                        "url_id" to newSong.urlId.ifEmpty { newSong.id },
                        "pic_id" to newSong.picId,
                        "lyric_id" to newSong.lyricId.ifEmpty { newSong.id },
                    )
                )
            )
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
            // 本地歌曲（content:// / file://）仅保留在本机，绝不导出到远端服务端
            val localSongs = prefs.loadLocalCollections().filterNot { it.isLocal }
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
    suspend fun download(song: Song, playUrl: String, sourceOverride: String = ""): String =
        withContext(Dispatchers.IO) {
            if (isDirect) return@withContext playUrl
            val effectiveSource = sourceOverride.ifEmpty { song.source }
            val o = jsonObject(
                postBlocking(
                    mapOf(
                        "types" to "download", "url" to playUrl, "name" to song.name,
                        "artist" to song.artist, "source" to effectiveSource,
                    )
                )
            )
            if (o.optInt("code") == 1 && o.jsonStr("url").isNotEmpty()) {
                resolveRelativeServerUrl(o.jsonStr("url"))
            } else {
                throw ApiException(o.jsonStr("msg").ifEmpty { "下载失败" })
            }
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

    /** @return Triple(status, 推荐项列表(歌名 to 歌手), 错误信息) */
    suspend fun recommendPoll(taskId: String): Triple<String, List<Pair<String, String>>, String> =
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
                val items = ArrayList<Pair<String, String>>()
                o.optJSONObject("data")?.optJSONArray("items")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val it = arr.optJSONObject(i) ?: continue
                        val name = it.jsonStr("name").trim()
                        if (name.isNotEmpty()) {
                            val artist = it.jsonStr("artist").ifBlank { it.jsonStr("singer") }.trim()
                            items.add(name to artist)
                        }
                    }
                }
                Triple(status, items, o.jsonStr("error"))
            }
        }

    private fun upgradeHttps(url: String): String =
        if (url.startsWith("http://", ignoreCase = true)) "https://" + url.substring(7) else url

    private fun appendPicParam(url: String, param: String): String {
        if (url.isEmpty()) return ""
        return if (url.contains('?')) "$url&$param" else "$url?$param"
    }
}
