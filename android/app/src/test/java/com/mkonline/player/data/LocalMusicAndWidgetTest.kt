package com.mkonline.player.data

import android.content.Context
import android.net.Uri
import com.mkonline.player.playback.PlayerManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.nio.charset.Charset

@RunWith(RobolectricTestRunner::class)
class LocalMusicAndWidgetTest {

    private fun newContext(): Context = RuntimeEnvironment.getApplication()

    @Test
    fun parseDisplayNameAndDecodeLyricCharsets() {
        assertEquals("晴天" to "周杰伦", LocalMusicRepo.parseDisplayName("周杰伦 - 晴天.flac"))
        assertEquals("Night Changes" to "", LocalMusicRepo.parseDisplayName("Night Changes.mp3"))

        // UTF-8 BOM
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "[00:01.00]故事的小黄花".toByteArray(Charsets.UTF_8)
        assertEquals("[00:01.00]故事的小黄花", LocalMusicRepo.decodeLyricBytes(utf8Bom))

        // UTF-16LE BOM
        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "[00:02.00]从出生那年".toByteArray(Charsets.UTF_16LE)
        assertEquals("[00:02.00]从出生那年", LocalMusicRepo.decodeLyricBytes(utf16Le))

        // GBK / GB18030 中文歌词无乱码解码
        val gbkBytes = "[00:03.00]童年的荡秋千".toByteArray(Charset.forName("GB18030"))
        assertEquals("[00:03.00]童年的荡秋千", LocalMusicRepo.decodeLyricBytes(gbkBytes))
    }

    @Test
    fun localSongsPersistenceDedupSidecarLyricAndMediaItemUri() = runBlocking {
        val ctx = newContext()
        ctx.getSharedPreferences("mkplayer", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = Prefs(ctx)
        val repo = LocalMusicRepo(ctx, prefs)
        val api = Api(prefs, repo)

        // 构造临时本地音频 + 同名 .lrc sidecar
        val tmpDir = File(ctx.cacheDir, "test_local_music").apply { mkdirs() }
        val audioFile = File(tmpDir, "test_song.mp3").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
        val sidecarLrc = File(tmpDir, "test_song.lrc").apply {
            writeText("[00:01.00]同目录自动发现歌词", Charsets.UTF_8)
        }
        try {
            val uriStr = Uri.fromFile(audioFile).toString()
            val localSong = Song(
                id = LocalMusicRepo.stableId(uriStr),
                name = "测试本地歌",
                artist = "本地歌手",
                album = "本地专辑",
                source = "local",
                urlId = LocalMusicRepo.stableId(uriStr),
                picId = "",
                lyricId = LocalMusicRepo.stableId(uriStr),
                url = uriStr,
            )

            // 合并导入 & 去重 & StateFlow 响应
            assertEquals(1 to 0, prefs.mergeLocalSongs(listOf(localSong)))
            assertEquals(0 to 1, prefs.mergeLocalSongs(listOf(localSong)))
            assertEquals(1, prefs.localSongs.value.size)

            // MediaItem 直接保留 file:///content:// URI，不走 mk://
            val item = PlayerManager.buildMediaItem(localSong)
            assertEquals(uriStr, item.localConfiguration?.uri.toString())

            // Api.lyric 优先读取同目录 sidecar .lrc
            val sidecarResult = api.lyric(localSong)
            assertNotNull(sidecarResult)
            assertEquals("[00:01.00]同目录自动发现歌词", sidecarResult?.first)

            // 导入自定义本地歌词（GBK 编码）优先级高于 sidecar
            val customLrcFile = File(tmpDir, "custom.lrc").apply {
                writeBytes("[00:05.00]手动导入本地歌词".toByteArray(Charset.forName("GB18030")))
            }
            val (okImport, _) = repo.importLocalLyric(localSong, Uri.fromFile(customLrcFile))
            assertTrue(okImport)
            assertTrue(repo.hasLocalLyric(localSong))
            assertEquals("[00:05.00]手动导入本地歌词", api.lyric(localSong)?.first)

            // 误选含 NUL 字节的二进制文件（如图片/音频）作为歌词应被拒绝
            val binaryFakeLrc = File(tmpDir, "fake.bin").apply {
                writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x01, 0x02))
            }
            val (binOk, binMsg) = repo.importLocalLyric(localSong, Uri.fromFile(binaryFakeLrc))
            assertFalse(binOk)
            assertTrue(binMsg.contains("不是有效"))

            // 服务端模式下禁止将本地歌曲写入/替换远端收藏
            prefs.update { it.copy(appMode = AppMode.SERVER, serverUrl = "https://example.com", authenticated = true) }
            val (addOk, addMsg) = api.collectionAdd(localSong)
            assertFalse(addOk)
            assertTrue(addMsg.contains("不同步"))
            assertFalse(api.collectionCheck(localSong))
            val onlineSong = Song("1", "晴天", "周杰伦", "叶惠美", "netease", "1", "", "1")
            val (repOk, repMsg) = api.collectionReplace(onlineSong, localSong)
            assertFalse(repOk)
            assertTrue(repMsg.contains("不同步"))

            // 清理自定义歌词与列表记录（绝不删原音频文件）
            assertTrue(repo.deleteLocalLyric(localSong))
            assertFalse(repo.hasLocalLyric(localSong))
            assertTrue(repo.removeLocalSong(localSong))
            assertEquals(0, prefs.localSongs.value.size)
            assertTrue(audioFile.exists())
            assertNull(repo.loadLocalLyricBlocking(localSong.copy(url = "content://nonexistent/1")))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
