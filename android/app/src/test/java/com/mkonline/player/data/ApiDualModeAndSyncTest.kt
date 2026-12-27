package com.mkonline.player.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * 端到端测试双模式（服务端模式 / 直连模式）、收藏独立隔离、双向互导与失效清除记录：
 * 内置一个精确对齐 api.php 契约的本地 HTTP 服务，零外部网络依赖、CI 100% 稳定。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApiDualModeAndSyncTest {

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String
    private lateinit var prefs: Prefs
    private lateinit var api: Api

    // 模拟 api.php 磁盘文件：collections.json / removed.json（文件序 = 最早在前，list 返回 reversed）
    private val serverCollections = mutableListOf<JSONObject>()
    private val serverRemoved = mutableListOf<JSONObject>()
    private val serverHitCount = AtomicInteger(0)

    private fun song(id: String, source: String = "netease", name: String = "Song $id") = Song(
        id = id,
        name = name,
        artist = "Artist $id",
        album = "Album $id",
        source = source,
        urlId = id,
        picId = id,
        lyricId = id,
        pic = "https://example.com/$id.jpg",
    )

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("mkplayer", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(ctx)
        api = Api(prefs)

        serverCollections.clear()
        serverRemoved.clear()
        serverHitCount.set(0)

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                serverHitCount.incrementAndGet()
                val params = parseForm(request.body.readUtf8())
                val resp = handleApiPhp(params).toString()
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody(resp)
            }
        }
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun parseForm(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split("&").mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx < 0) null
            else URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    @Synchronized
    private fun handleApiPhp(p: Map<String, String>): JSONObject {
        return when (p["types"]) {
            "auth" -> {
                val ok = p["password"] == "123456"
                JSONObject().put("success", ok).apply { if (!ok) put("message", "密码错误") }
            }
            "download" -> JSONObject()
                .put("code", 1)
                .put("url", "$baseUrl/temp/${p["source"]}/${p["name"]}.mp3")
                .put("msg", "歌曲url获取成功")
            "collections" -> handleCollections(p)
            else -> JSONObject().put("error", "unsupported")
        }
    }

    private fun handleCollections(p: Map<String, String>): JSONObject {
        val action = p["action"].orEmpty()
        val id = p["id"].orEmpty()
        val source = p["source"].orEmpty()
        return when (action) {
            "list" -> JSONObject()
                .put("success", true)
                .put("collections", JSONArray(serverCollections.asReversed()))
            "add" -> {
                val exists = serverCollections.any { it.optString("id") == id && it.optString("source") == source }
                if (exists) {
                    JSONObject().put("success", false).put("message", "歌曲已收藏")
                } else {
                    serverCollections.add(
                        JSONObject()
                            .put("id", id).put("name", p["name"].orEmpty())
                            .put("artist", p["artist"].orEmpty()).put("album", p["album"].orEmpty())
                            .put("source", source).put("url_id", p["url_id"].orEmpty())
                            .put("pic_id", p["pic_id"].orEmpty()).put("lyric_id", p["lyric_id"].orEmpty())
                            .put("pic", p["pic"].orEmpty())
                    )
                    JSONObject().put("success", true).put("message", "歌曲已收藏")
                }
            }
            "remove" -> {
                val idx = serverCollections.indexOfFirst { it.optString("id") == id && it.optString("source") == source }
                if (idx < 0) {
                    JSONObject().put("success", false).put("message", "歌曲不在收藏列表中")
                } else {
                    val removed = serverCollections.removeAt(idx)
                    if (p["reason"] == "failed") {
                        serverRemoved.removeAll { it.optString("id") == id && it.optString("source") == source }
                        removed.put("removed_at", System.currentTimeMillis() / 1000L)
                        serverRemoved.add(removed)
                    }
                    JSONObject().put("success", true).put("message", "歌曲已取消收藏")
                }
            }
            "check" -> {
                val found = serverCollections.any { it.optString("id") == id && it.optString("source") == source }
                JSONObject().put("success", true).put("collected", found)
            }
            "removed_list" -> JSONObject()
                .put("success", true)
                .put("removed", JSONArray(serverRemoved.asReversed()))
            "removed_restore" -> {
                val idx = serverRemoved.indexOfFirst { it.optString("id") == id && it.optString("source") == source }
                if (idx < 0) {
                    JSONObject().put("success", false).put("message", "记录中不存在该歌曲")
                } else {
                    val item = JSONObject(serverRemoved.removeAt(idx).toString())
                    item.remove("removed_at")
                    val exists = serverCollections.any { it.optString("id") == id && it.optString("source") == source }
                    if (!exists) serverCollections.add(item)
                    JSONObject().put("success", true).put("message", if (exists) "歌曲已在收藏中，已删除该记录" else "已恢复到收藏")
                }
            }
            "removed_remove" -> {
                val ok = serverRemoved.removeAll { it.optString("id") == id && it.optString("source") == source }
                JSONObject().put("success", ok).put("message", if (ok) "记录已删除" else "记录中不存在该歌曲")
            }
            "removed_clear" -> {
                serverRemoved.clear()
                JSONObject().put("success", true).put("message", "清除记录已清空")
            }
            else -> JSONObject().put("success", false).put("message", "Invalid action")
        }
    }

    @Test
    fun serverModeCollectionsAndRemovedRecordsEndToEnd() = runBlocking {
        prefs.update { it.copy(appMode = AppMode.SERVER, serverUrl = baseUrl, authenticated = true) }

        val (authOk, _) = api.auth("123456")
        assertTrue(authOk)
        assertFalse(api.auth("wrong").first)

        val s1 = song("101")
        val s2 = song("102")
        assertTrue(api.collectionAdd(s1).first)
        assertTrue(api.collectionAdd(s2).first)
        assertEquals(listOf(s2.key, s1.key), api.collectionsList().map { it.key })
        assertTrue(api.collectionCheck(s1))

        // 失效删除 -> 写入 removed.json
        assertTrue(api.collectionRemove(s1, reason = "failed").first)
        assertFalse(api.collectionCheck(s1))
        val removed = api.removedList()
        assertEquals(1, removed.size)
        assertEquals(s1.key, removed[0].song.key)

        // 恢复 -> 回到 collections，且 removed 清空
        assertTrue(api.removedRestore(s1).first)
        assertTrue(api.collectionCheck(s1))
        assertTrue(api.removedList().isEmpty())

        // 再次失效删除后单条删除 & 清空
        api.collectionRemove(s1, reason = "failed")
        api.collectionRemove(s2, reason = "failed")
        assertEquals(2, api.removedList().size)
        assertTrue(api.removedRemove(s2).first)
        assertEquals(1, api.removedList().size)
        assertTrue(api.removedClear().first)
        assertTrue(api.removedList().isEmpty())
    }

    @Test
    fun directModeIsCompletelyIsolatedFromServer() = runBlocking {
        // 先在服务端加一首歌
        prefs.update { it.copy(appMode = AppMode.SERVER, serverUrl = baseUrl, authenticated = true) }
        api.collectionAdd(song("srv1"))

        // 切到直连模式，清零请求计数
        prefs.update { it.copy(appMode = AppMode.DIRECT) }
        serverHitCount.set(0)

        assertTrue(api.collectionsList().isEmpty())
        val loc1 = song("loc1")
        assertTrue(api.collectionAdd(loc1).first)
        assertTrue(api.collectionCheck(loc1))
        assertEquals(listOf(loc1.key), api.collectionsList().map { it.key })

        // 直连模式失效删除 + 恢复
        assertTrue(api.collectionRemove(loc1, reason = "failed").first)
        assertEquals(1, api.removedList().size)
        assertTrue(api.removedRestore(loc1).first)
        assertTrue(api.collectionCheck(loc1))
        assertTrue(api.removedList().isEmpty())

        // 直连模式下载直接返回 playUrl
        val directUrl = api.download(loc1, "https://cdn.example.com/audio.mp3")
        assertEquals("https://cdn.example.com/audio.mp3", directUrl)

        // 全程零请求发往服务端
        assertEquals(0, serverHitCount.get())

        // 切回服务端模式，确认服务端收藏未受影响
        prefs.update { it.copy(appMode = AppMode.SERVER) }
        assertEquals(listOf("netease:srv1"), api.collectionsList().map { it.key })
    }

    @Test
    fun bidirectionalImportAndExportPreserveOrderAndDedup() = runBlocking {
        prefs.update { it.copy(appMode = AppMode.SERVER, serverUrl = baseUrl, authenticated = true) }
        val s1 = song("S1")
        val s2 = song("S2")
        val shared = song("SHARED")
        api.collectionAdd(s1)
        api.collectionAdd(shared)
        api.collectionAdd(s2)
        // 服务端 list 序：[S2, SHARED, S1]

        // 切到直连模式，本地已有 [L2, SHARED, L1]
        prefs.update { it.copy(appMode = AppMode.DIRECT) }
        val l1 = song("L1")
        val l2 = song("L2")
        api.collectionAdd(l1)
        api.collectionAdd(shared)
        api.collectionAdd(l2)

        // 1) 从服务端导入到本机
        val (imported, impSkipped) = api.importCollectionsFromServer()
        assertEquals(2, imported)
        assertEquals(1, impSkipped)
        assertEquals(
            listOf(l2.key, shared.key, l1.key, s2.key, s1.key),
            api.collectionsList().map { it.key },
        )

        // 2) 从本机导出到服务端（只导 L2, L1，且保持 L2 在 L1 之前）
        val (exported, expSkipped, expFailed) = api.exportCollectionsToServer()
        assertEquals(2, exported)
        assertEquals(3, expSkipped)
        assertEquals(0, expFailed)

        prefs.update { it.copy(appMode = AppMode.SERVER) }
        assertEquals(
            listOf(l2.key, l1.key, s2.key, shared.key, s1.key),
            api.collectionsList().map { it.key },
        )
    }

    @Test
    fun syncRequiresAuthenticatedServer() = runBlocking {
        prefs.update { it.copy(appMode = AppMode.DIRECT, serverUrl = "", authenticated = false) }
        try {
            api.importCollectionsFromServer()
            fail("Expected ApiException when server is not authenticated")
        } catch (e: ApiException) {
            assertTrue(e.message!!.contains("登录"))
        }
    }

    @Test
    fun directModeRecommendRequiresDomainAndPicMathMatchesMeting() = runBlocking {
        prefs.update { it.copy(appMode = AppMode.DIRECT, recommendToken = "tok", recommendDomain = "") }
        try {
            api.recommendStart(listOf("晴天"))
            fail("Expected ApiException when recommendDomain is empty in DIRECT mode")
        } catch (e: ApiException) {
            assertTrue(e.message!!.contains("推荐服务域名"))
        }

        // 网易云封面 encryptId 算法验证（对齐 Meting.php）
        val neteasePic = api.picUrl(
            Song(
                id = "1", name = "n", artist = "a", album = "al",
                source = "netease", urlId = "1", picId = "109951163072579964", lyricId = "1",
            )
        )
        assertEquals(
            "https://p3.music.126.net/EX_RzFYkC1xlE2VoV9dD3Q==/109951163072579964.jpg?param=300y300",
            neteasePic,
        )

        // QQ 封面直拼验证
        val tencentPic = api.picUrl(
            Song(
                id = "1", name = "n", artist = "a", album = "al",
                source = "tencent", urlId = "1", picId = "003RMaRI1iFoYd", lyricId = "1",
            )
        )
        assertEquals(
            "https://y.gtimg.cn/music/photo_new/T002R300x300M000003RMaRI1iFoYd.jpg?max_age=2592000",
            tencentPic,
        )

        // Cookie 换行与非 ASCII 字符清理验证
        assertEquals(
            "MUSIC_U=abc; __csrf=123",
            DirectMeting.sanitizeHeaderValue("MUSIC_U=abc\r\n__csrf=123中文\u0000"),
        )
    }

    @Test
    fun serverSuccessFalseThrowsApiExceptionInsteadOfEmptyList() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json; charset=utf-8")
                    .setBody("""{"success":false,"message":"收藏目录不可写"}""")
        }
        prefs.update { it.copy(appMode = AppMode.SERVER, serverUrl = baseUrl, authenticated = true) }

        try {
            api.collectionsList()
            fail("Expected ApiException when collections list returns success=false")
        } catch (e: ApiException) {
            assertEquals("收藏目录不可写", e.message)
        }

        try {
            api.removedList()
            fail("Expected ApiException when removed_list returns success=false")
        } catch (e: ApiException) {
            assertEquals("收藏目录不可写", e.message)
        }
    }

    @Test
    fun extraSourcesHelpersParsingAndUriRoundTrip() {
        // 酷我单引号伪 JSON（含英文撇号和双引号）
        val kuwoRaw = "{'abslist':[{'MUSICRID':'MUSIC_12345','SONGNAME':'Don't Stop \"Now\"&nbsp;Live','ARTIST':'A\\u0026B','ALBUM':'Test'}]}"
        val parsed = JSONObject(DirectMeting.kuwoSingleQuotedToJson(kuwoRaw))
        val first = parsed.getJSONArray("abslist").getJSONObject(0)
        assertEquals("MUSIC_12345", first.getString("MUSICRID"))
        assertEquals("Don't Stop \"Now\" Live", DirectMeting.decodeHtmlEntities(first.getString("SONGNAME")))
        assertEquals("A&B", DirectMeting.decodeHtmlEntities(first.getString("ARTIST")))

        // B 站标题清洗（提取书名号 / 去除方括号噪音）
        assertEquals("晴天", DirectMeting.cleanTitleForLyric("【Hi-Res无损音质】《晴天》- 周杰伦"))
        assertEquals("海阔天空", DirectMeting.cleanTitleForLyric("[4K修复] 海阔天空 (Live)"))

        // B 站 CDN 判定与 GD API 地址规范化
        assertTrue(DirectMeting.isBilibiliCdnUrl("https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/abc.m4s"))
        assertFalse(DirectMeting.isBilibiliCdnUrl("https://evil.example.com/bilivideo.com/a.mp3"))
        assertEquals("https://music-api.gdstudio.xyz/api.php", DirectMeting.sanitizeGdApiUrl("music-api.gdstudio.xyz/api.php/"))
        assertEquals("", DirectMeting.sanitizeGdApiUrl(""))

        // 含 + / = 的 JOOX Base64 ID 在 mk:// URI 中无损往返
        val jooxId = "bLnv0PqDX/qAl+Iqapc=="
        val built = android.net.Uri.Builder()
            .scheme("mk")
            .authority("joox")
            .appendPath(jooxId)
            .appendQueryParameter("name", "晴天")
            .appendQueryParameter("artist", "周杰伦")
            .build()
        assertEquals("joox", built.host)
        assertEquals(jooxId, built.pathSegments.firstOrNull())
        assertEquals("晴天", built.getQueryParameter("name"))
    }

    @Test
    fun directModeGdSourcesAndServerAutoFallbackWork() = runBlocking {
        // 用本地 MockWebServer 同时模拟 GD 音乐台接口、音频 CDN 与 api.php
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when {
                    path == "/audio.mp3" -> MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Type", "audio/mpeg")
                        .setBody("FAKE_MP3_BYTES")
                    path == "/gd.php" -> {
                        val types = request.requestUrl?.queryParameter("types")
                        val src = request.requestUrl?.queryParameter("source")
                        when (types) {
                            "search" -> MockResponse().setResponseCode(200).setBody(
                                """[{"id":"bLnv0PqDX+Okw==","name":"晴天","artist":["周杰伦"],"album":"叶惠美","pic_id":"aaf707b7fa2e2c8c","url_id":"bLnv0PqDX+Okw==","lyric_id":"bLnv0PqDX+Okw==","source":"$src"}]"""
                            )
                            "url" -> MockResponse().setResponseCode(200).setBody(
                                """{"url":"$baseUrl/audio.mp3","br":320,"size":1024}"""
                            )
                            "lyric" -> MockResponse().setResponseCode(200).setBody(
                                """{"lyric":"[00:01.00]故事的小黄花","tlyric":""}"""
                            )
                            else -> MockResponse().setResponseCode(400)
                        }
                    }
                    else -> {
                        val p = parseForm(request.body.readUtf8())
                        when (p["types"]) {
                            "url" -> when (p["source"]) {
                                "tencent" -> MockResponse().setResponseCode(200).setBody("""{"url":""}""")
                                "bilibili" -> MockResponse().setResponseCode(200).setBody("""{"url":"api.php?types=bili_stream&id=BV1BZbSzZEGT"}""")
                                "joox" -> MockResponse().setResponseCode(200).setBody("""{"url":"$baseUrl/audio.mp3"}""")
                                else -> MockResponse().setResponseCode(200).setBody("""{"url":""}""")
                            }
                            "search" -> MockResponse().setResponseCode(200).setBody(
                                """[{"id":"j1","name":"晴天","artist":["周杰伦"],"album":"叶惠美","source":"${p["source"]}","url_id":"j1","pic_id":"p1","lyric_id":"j1"}]"""
                            )
                            else -> MockResponse().setResponseCode(200).setBody("{}")
                        }
                    }
                }
            }
        }

        // 1) 直连模式测试 JOOX 搜索/封面/直链/歌词
        prefs.update {
            it.copy(
                appMode = AppMode.DIRECT,
                gdApiUrl = "$baseUrl/gd.php",
                autoFallbackSource = true,
            )
        }
        val jooxSongs = api.search("晴天", source = "joox")
        assertEquals(1, jooxSongs.size)
        assertEquals("joox", jooxSongs[0].source)
        assertEquals("https://image.joox.com/JOOXcover/0/aaf707b7fa2e2c8c/300", jooxSongs[0].pic)
        assertEquals("$baseUrl/audio.mp3", api.songUrl(jooxSongs[0]))
        val lrc = api.lyric(jooxSongs[0])
        assertTrue(lrc != null && lrc.first.contains("故事的小黄花"))

        // 2) 服务端模式：相对路径 bili_stream 解析为绝对地址 + tencent 空链自动换源到 joox
        prefs.update {
            it.copy(
                appMode = AppMode.SERVER,
                serverUrl = baseUrl,
                authenticated = true,
                autoFallbackSource = true,
            )
        }
        assertEquals("$baseUrl/api.php?types=bili_stream&id=BV1BZbSzZEGT", api.songUrlBlocking("bilibili", "BV1BZbSzZEGT"))

        val fallback = api.resolvePlayableStreamBlocking("tencent", "missingMid", "晴天", "周杰伦")
        assertTrue(fallback != null)
        assertEquals("joox", fallback!!.resolvedSource)
        assertEquals("$baseUrl/audio.mp3", fallback.url)

        // 关闭自动换源时，tencent 空链应直接返回 null
        prefs.update { it.copy(autoFallbackSource = false) }
        assertEquals(null, api.resolvePlayableStreamBlocking("tencent", "missingMid", "晴天", "周杰伦"))
    }

    @Test
    fun searchSourcesUsesServerConfigInServerModeAndBuiltInInDirectMode() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                serverHitCount.incrementAndGet()
                return MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"success":true,"sources":[{"id":"joox","name":"JOOX"},{"id":"bilibili","name":"B站"}]}""")
            }
        }

        // 1) 服务端模式：按服务端下发顺序展示并落本地缓存
        prefs.update { it.copy(appMode = AppMode.SERVER, serverUrl = baseUrl, authenticated = true) }
        val remote = api.searchSources()
        assertEquals(listOf("joox", "bilibili"), remote.map { it.id })
        assertEquals(listOf("JOOX", "B站"), prefs.loadServerSources().map { it.name })

        // 2) 直连模式：不请求服务端，直接返回内置列表
        serverHitCount.set(0)
        prefs.update { it.copy(appMode = AppMode.DIRECT) }
        val direct = api.searchSources()
        assertEquals(Api.DEFAULT_SOURCES, direct)
        assertEquals(0, serverHitCount.get())
    }

    @Test
    fun songMatcherFiltersDjLiveSpeedupWhileAllowingCovers() {
        val studio = song("1", "joox", "晴天").copy(artist = "周杰伦", album = "叶惠美")
        val cover = song("2", "netease", "晴天 (翻唱)").copy(artist = "某歌手", album = "翻唱集")
        val dj = song("3", "kuwo", "晴天 (DJ慢摇版)").copy(artist = "DJ阿明", album = "抖音热歌")
        val live = song("4", "netease", "晴天 (Live)").copy(artist = "周杰伦", album = "演唱会现场")
        val speedup = song("5", "kugou", "晴天 (0.8x变速降调)").copy(artist = "周杰伦", album = "")

        val ranked = SongMatcher.rankCandidates(listOf(dj, speedup, live, cover, studio), "晴天", "周杰伦")
        assertEquals(listOf("1", "2"), ranked.take(2).map { it.id })
        assertFalse(SongMatcher.isLowQualityVariant(SongMatcher.scoreCandidate(studio, "晴天", "周杰伦")))
        assertFalse(SongMatcher.isLowQualityVariant(SongMatcher.scoreCandidate(cover, "晴天", "周杰伦")))
        assertTrue(SongMatcher.isLowQualityVariant(SongMatcher.scoreCandidate(dj, "晴天", "周杰伦")))
        assertTrue(SongMatcher.isLowQualityVariant(SongMatcher.scoreCandidate(live, "晴天", "周杰伦")))
        assertTrue(SongMatcher.isLowQualityVariant(SongMatcher.scoreCandidate(speedup, "晴天", "周杰伦")))

        // 用户主动搜 DJ 时不应被误判为低质
        assertFalse(SongMatcher.isLowQualityVariant(SongMatcher.scoreCandidate(dj, "晴天 DJ", "")))
    }

    @Test
    fun collectionReplaceInPlaceAndSmartRecommendCrossSourceFallback() = runBlocking {
        // 1) 直连模式：本地原位替换保持顺序 + 旧歌归档到 removed + 从 removed 替换并加入收藏
        prefs.update { it.copy(appMode = AppMode.DIRECT) }
        val s1 = song("1", "netease", "歌A")
        val s2 = song("2", "netease", "失效歌B")
        val s3 = song("3", "netease", "歌C")
        api.collectionAdd(s1)
        api.collectionAdd(s2)
        api.collectionAdd(s3)
        // 当前顺序：[s3, s2, s1]
        val replacement = song("j2", "joox", "失效歌B")
        val (ok, _) = api.collectionReplace(s2, replacement, fromRemoved = false)
        assertTrue(ok)
        assertEquals(listOf(s3.key, replacement.key, s1.key), api.collectionsList().map { it.key })
        assertEquals(listOf(s2.key), api.removedList().map { it.song.key })

        // 从失效清除记录替换：加入新歌并删除 s2 的清除记录
        val replacement2 = song("b2", "bilibili", "失效歌B")
        assertTrue(api.collectionReplace(s2, replacement2, fromRemoved = true).first)
        assertTrue(api.removedList().isEmpty())
        assertTrue(api.collectionsList().any { it.key == replacement2.key })

        // 2) 服务端模式：推荐跨源择优 — 首选源只有 DJ 版且 joox 返回 429 时，自动切到 bilibili 拿干净原版
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = parseForm(request.body.readUtf8())
                return when (p["source"]) {
                    "joox" -> MockResponse().setResponseCode(429).setBody("Too Many Requests")
                    "netease" -> MockResponse().setResponseCode(200).setBody(
                        """[{"id":"n1","name":"晴天 (DJ变速版)","artist":["DJ"],"album":"DJ","source":"netease","url_id":"n1","pic_id":"n1","lyric_id":"n1"}]"""
                    )
                    "bilibili" -> MockResponse().setResponseCode(200).setBody(
                        """[{"id":"BV1BZbSzZEGT","name":"晴天","artist":["周杰伦"],"album":"叶惠美","source":"bilibili","url_id":"BV1BZbSzZEGT","pic_id":"BV1BZbSzZEGT","lyric_id":"BV1BZbSzZEGT"}]"""
                    )
                    else -> MockResponse().setResponseCode(200).setBody("[]")
                }
            }
        }
        prefs.update { it.copy(appMode = AppMode.SERVER, serverUrl = baseUrl, authenticated = true) }
        val rateLimited = HashSet<String>()
        val best = api.searchBestForRecommend("晴天", "周杰伦", preferredSource = "auto", filterVip = true, rateLimited = rateLimited)
        assertTrue(best != null)
        assertEquals("bilibili", best!!.source)
        assertEquals("BV1BZbSzZEGT", best.id)
        assertTrue("joox" in rateLimited)
    }
}
