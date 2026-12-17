package com.mkonline.player.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 真实上游音源联调测试（仅在显式传入 -DrunLiveTests=true 时执行，避免 CI 因外网波动失败）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DirectMetingLiveTest {

    private lateinit var api: Api

    @Before
    fun setUp() {
        assumeTrue(System.getProperty("runLiveTests") == "true")
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("mkplayer", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = Prefs(ctx)
        prefs.update { it.copy(appMode = AppMode.DIRECT, serverUrl = "", authenticated = false) }
        api = Api(prefs)
    }

    @Test
    fun neteaseLiveSearchPlaylistLyricCommentsAndUrl() = runBlocking {
        // 1) 搜索（含 VIP 过滤）
        val songs = api.search("海阔天空", source = "netease", page = 1, count = 10, filterVip = true)
        println("Netease search count=${songs.size}, first=${songs.firstOrNull()}")
        assertTrue("Netease search should return songs", songs.isNotEmpty())
        val first = songs.first()
        assertTrue(first.name.isNotBlank())
        assertTrue(first.artist.isNotBlank())

        // 2) 播放地址 + 真实 CDN 探活
        val playUrl = api.songUrl(first)
        println("Netease playUrl=$playUrl")
        assertTrue("Netease playUrl should not be empty", playUrl.startsWith("http"))
        assertTrue("Netease song should be CDN playable", api.probePlayable(first))

        // 3) 歌词
        val lrc = api.lyric(first)
        println("Netease lyric len=${lrc?.first?.length ?: 0}")
        assertTrue("Netease lyric should not be null", lrc != null && lrc.first.isNotBlank())

        // 4) 评论
        val (hot, normal) = api.comments(first.id, "netease", page = 1, count = 10)
        println("Netease comments hot=${hot.size}, normal=${normal.size}, sample=${hot.firstOrNull()?.content?.take(30)}")
        assertTrue("Netease comments should return items", hot.isNotEmpty() || normal.isNotEmpty())

        // 5) 内置榜单歌单（热歌榜 3778678）
        val sheet = api.playlist("3778678")
        println("Netease playlist name=${sheet.name}, songs=${sheet.songs.size}, cover=${sheet.cover.take(50)}")
        assertTrue("Playlist name should not be blank", sheet.name.isNotBlank())
        assertTrue("Playlist should contain songs", sheet.songs.isNotEmpty())
        assertTrue("Playlist cover should be https", sheet.cover.startsWith("https://"))
    }

    @Test
    fun kugouLiveSearchPicLyricAndUrl() = runBlocking {
        val songs = api.search("海阔天空", source = "kugou", page = 1, count = 10, filterVip = true)
        println("Kugou search count=${songs.size}, first=${songs.firstOrNull()}")
        assertTrue("Kugou search should return songs", songs.isNotEmpty())
        val first = songs.first()

        val pic = api.picUrl(first)
        println("Kugou pic=$pic")
        assertTrue("Kugou pic should be valid url or empty", pic.isEmpty() || pic.startsWith("http"))

        val lrc = api.lyric(first)
        println("Kugou lyric len=${lrc?.first?.length ?: 0}")

        val playUrl = api.songUrl(first)
        println("Kugou playUrl=$playUrl")
        assertTrue("Kugou playUrl should not be empty", playUrl.startsWith("http"))
        assertTrue("Kugou song should be CDN playable", api.probePlayable(first))
    }
}
