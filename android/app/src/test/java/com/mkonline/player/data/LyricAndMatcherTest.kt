package com.mkonline.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricAndMatcherTest {

    @Test
    fun lrcParser_handlesBomCrlfDuplicateTimestampsAndTranslationTolerance() {
        val rawLrc = "\uFEFF[ti:晴天]\r\n[00:01.00]第一行\r\n[00:01.00]和声行\r\n[01:05.500]第二行\r\n[100:02.5]长音频行"
        val rawTrans = "[00:01.03]Line 1\r\n[01:05.50]Line 2"
        val res = LrcParser.parseResult(rawLrc, rawTrans)
        assertTrue(res.isSynced)
        assertEquals(3, res.lines.size)
        assertEquals(1000L, res.lines[0].timeMs)
        assertTrue(res.lines[0].text.contains("第一行"))
        assertTrue(res.lines[0].text.contains("和声行"))
        assertTrue(res.lines[0].text.contains("Line 1"))
        assertEquals(65500L, res.lines[1].timeMs)
        assertEquals("第二行\nLine 2", res.lines[1].text)
        assertEquals((100 * 60 + 2) * 1000L + 500L, res.lines[2].timeMs)
    }

    @Test
    fun lrcParser_fallsBackToPlainTextAndTlyricOnly() {
        val plain = LrcParser.parseResult("\uFEFF[ar:周杰伦]\n故事的小黄花\r\n从出生那年就飘着", "")
        assertFalse(plain.isSynced)
        assertEquals(2, plain.lines.size)
        assertEquals(-1L, plain.lines[0].timeMs)
        assertEquals("故事的小黄花", plain.lines[0].text)
        assertEquals("从出生那年就飘着", plain.lines[1].text)

        val tlyricOnly = LrcParser.parseResult("", "[00:10.00]译文兜底行")
        assertTrue(tlyricOnly.isSynced)
        assertEquals(1, tlyricOnly.lines.size)
        assertEquals("译文兜底行", tlyricOnly.lines[0].text)
    }

    @Test
    fun songMatcher_doesNotPenalizeYuanChangAndRespectsWordBoundaries() {
        val studioYuanChang = Song(
            id = "1", name = "晴天 (原唱版)", artist = "周杰伦", album = "叶惠美",
            source = "netease", urlId = "1", picId = "", lyricId = "1",
        )
        val plainStudio = Song(
            id = "2", name = "晴天", artist = "周杰伦", album = "叶惠美",
            source = "netease", urlId = "2", picId = "", lyricId = "2",
        )
        val scoreYuan = SongMatcher.scoreCandidate(studioYuanChang, "晴天", "周杰伦", filterJunk = true)
        assertFalse(SongMatcher.isLowQualityVariant(scoreYuan))
        assertTrue(scoreYuan > 0)

        // "8d" 不应误伤包含数字8d的普通ID或单词，例如 "18days"
        val normal18Days = Song(
            id = "3", name = "18days", artist = "Band", album = "Album",
            source = "netease", urlId = "3", picId = "", lyricId = "3",
        )
        assertTrue(SongMatcher.scoreCandidate(normal18Days, "18days", "Band", filterJunk = true) > 0)

        // 真正 8D 环绕仍强降权
        val real8d = Song(
            id = "4", name = "晴天 (8D 环绕)", artist = "周杰伦", album = "叶惠美",
            source = "netease", urlId = "4", picId = "", lyricId = "4",
        )
        assertTrue(SongMatcher.isLowQualityVariant(SongMatcher.scoreCandidate(real8d, "晴天", "周杰伦", filterJunk = true)))
        assertFalse(SongMatcher.isLowQualityVariant(SongMatcher.scoreCandidate(real8d, "晴天", "周杰伦", filterJunk = false)))
        assertTrue(SongMatcher.scoreCandidate(plainStudio, "晴天", "周杰伦") > 0)
    }

    @Test
    fun directMeting_cleansBilibiliTitleUpAuthorAndKuwoJsonEscapes() {
        val (name1, artist1) = DirectMeting.parseTitleAndArtistForLyric(
            source = "bilibili",
            title = "【4K无损】周杰伦《晴天》官方MV 完整版",
            artist = "某音乐搬运UP主",
        )
        assertEquals("晴天", name1)
        assertEquals("周杰伦", artist1)

        val (name2, artist2) = DirectMeting.parseTitleAndArtistForLyric(
            source = "bilibili",
            title = "林俊杰 - 江南 (Hi-Res 无损音质)",
            artist = "音乐分享君",
        )
        assertEquals("江南", name2)
        assertEquals("林俊杰", artist2)

        // 酷我单引号 JSON 含非法反斜杠转义（如 \&）
        val kwJson = DirectMeting.kuwoSingleQuotedToJson("{'SONGNAME':'Rock \\& Roll','ARTIST':'Don't Stop'}")
        assertTrue(kwJson.contains("\"SONGNAME\":\"Rock \\\\& Roll\""))
        assertTrue(kwJson.contains("\"ARTIST\":\"Don't Stop\""))

        // 歌词 HTML 实体解码保留换行
        val cleaned = DirectMeting.cleanLyricText("\uFEFF[00:01.00]Rock &amp; Roll&#39;s\r\n[00:02.00]Line &lt;2&gt;")
        assertEquals("[00:01.00]Rock & Roll's\n[00:02.00]Line <2>", cleaned)

        // 单侧纯噪声标题（右侧全为噪声词）应保留左侧真实歌名
        val (name3, _) = DirectMeting.parseTitleAndArtistForLyric(
            source = "bilibili",
            title = "晴天 - 官方MV高清完整版",
            artist = "搬运号",
        )
        assertEquals("晴天", name3)

        // 书名号内包含连字符的歌名提取后保持完整
        val (name4, _) = DirectMeting.parseTitleAndArtistForLyric(
            source = "bilibili",
            title = "《A - B》",
            artist = "搬运号",
        )
        assertEquals("A - B", name4)
    }

    @Test
    fun lrcParser_metaOnlyLrcFallsBackToPlainTlyric() {
        val res = LrcParser.parseResult("[ti:Song]\n[ar:Artist]", "纯文本译文第一行\n纯文本译文第二行")
        assertFalse(res.isSynced)
        assertEquals(2, res.lines.size)
        assertEquals("纯文本译文第一行", res.lines[0].text)
    }
}
