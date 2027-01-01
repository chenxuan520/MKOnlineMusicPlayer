package com.mkonline.player.data

import android.util.Base64
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * 客户端直连音源实现（免服务端模式）：
 * 支持网易云、JOOX（GD 音乐台）、网易云·GD 镜像、酷我、B 站音频、酷狗、QQ 音乐、Audius 多音源直连，
 * 以及 LRCLIB 开源同步歌词兜底，无需自建 api.php 后端即可使用。
 */
internal class DirectMeting(
    private val client: OkHttpClient,
    private val neteaseCookie: () -> String,
    private val gdApiUrl: () -> String = { "" },
) {
    private val secureRandom = SecureRandom()

    companion object {
        private val RSA_MODULUS = BigInteger(
            "157794750267131502212476817800345498121872783333389747424011531025366277535262539913701806290766479189477533597854989606803194253978660329941980786072432806427833685472618792592200595694346872951301770580765135349259590167490536138082469680638514416594216629258349130257685001248172188325316586707301643237607"
        )
        private val RSA_PUBKEY = BigInteger("65537")
        private const val NETEASE_NONCE = "0CoJUm6Qyw8W8jud"
        private const val NETEASE_IV = "0102030405060708"
        private const val DEFAULT_NETEASE_COOKIE =
            "appver=8.2.30; os=iPhone OS; osver=15.0; EVNSM=1.0.0; buildver=2206; channel=distribution; machineid=iPhone13.3"
        private const val DEFAULT_TENCENT_COOKIE =
            "pgv_pvi=22038528; pgv_si=s3156287488; pgv_pvid=5535248600; yplayer_open=1; ts_last=y.qq.com/portal/player.html; ts_uid=4847550686; yq_index=0; qqmusic_fromtag=66; player_exist=1"

        const val DEFAULT_GD_API_URL = "https://music-api.gdstudio.xyz/api.php"
        const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        private val PIC_ID_REGEX = Regex("""/(\d+)\.""")
        private val QQ_COVER_MID_REGEX = Regex("""T002R\d+x\d+M000([A-Za-z0-9]+)\.""")
        private val NEWLINE_REGEX = Regex("""[\r\n]+""")
        private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
        private val NUMERIC_ENTITY_REGEX = Regex("""&#(\d+);""")
        private val HEX_ENTITY_REGEX = Regex("""&#x([0-9a-fA-F]+);""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val BVID_REGEX = Regex("""^BV[0-9A-Za-z]{10}$""")
        private val DIGITS_REGEX = Regex("""^\d+$""")
        private val AUDIUS_ID_REGEX = Regex("""^[0-9A-Za-z_-]+$""")
        private val BOOK_TITLE_REGEX = Regex("""《([^》]+)》""")
        private val BRACKET_NOISE_REGEX = Regex("""【[^】]*】|\[[^\]]*]|\([^)]*\)|（[^）]*）""")
        private val LYRIC_TIMESTAMP_REGEX = Regex("""\[\d{1,3}:\d{1,2}(?:[.:]\d+)?]""")
        private val BILI_NOISE_REGEX = Regex(
            """(?i)(?<![a-z0-9])(mv|official|video|audio|hd|4k|8k|hdr|hi-?res|flac|mp3|lyrics?|lyric|ver\.?|version|live|cover|1080p|60fps)(?![a-z0-9])|官方|高清|完整版|无损|音质|歌词版?|纯享版?|现场版?|翻唱|试听|音乐|单曲|主题曲|片尾曲|片头曲|插曲|动态歌词|高音质""",
        )
        private val TITLE_SEP_REGEX = Regex("""\s+[-–—|｜/]\s+|\s*[-–—]\s+""")
        private val HEX4_REGEX = Regex("""^[0-9a-fA-F]{4}$""")

        private val BILI_CDN_SUFFIXES = listOf(
            ".bilivideo.com",
            ".bilivideo.cn",
            ".bilivideo.net",
            ".hdslb.com",
        )

        /** 清理 Cookie 等 HTTP Header 中的换行与非可见 ASCII 字符，避免 OkHttp 抛 IllegalArgumentException。 */
        fun sanitizeHeaderValue(raw: String): String =
            NEWLINE_REGEX.replace(raw.trim(), "; ")
                .filter { it == '\t' || it in '\u0020'..'\u007E' }
                .trim()

        /** 规范化自定义 GD 音乐台兼容 API 地址，空值回落默认公益地址。 */
        fun sanitizeGdApiUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                trimmed
            } else {
                "https://$trimmed"
            }
            return withScheme.toHttpUrlOrNull()?.toString() ?: ""
        }

        fun isBilibiliCdnUrl(url: String): Boolean {
            val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.US) ?: return false
            return BILI_CDN_SUFFIXES.any { host.endsWith(it) }
        }

        /** 将酷我单引号伪 JSON 安全转为标准 JSON，避免英文撇号（如 Don't）解析失败。 */
        internal fun kuwoSingleQuotedToJson(raw: String): String {
            val out = StringBuilder(raw.length + 32)
            var inStr = false
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (inStr) {
                    if (ch == '\\' && i + 1 < raw.length) {
                        val next = raw[i + 1]
                        when {
                            next == '\'' -> out.append('\'')
                            next == '"' || next == '\\' || next == '/' || next == 'b' ||
                                next == 'f' || next == 'n' || next == 'r' || next == 't' -> {
                                out.append('\\')
                                out.append(next)
                            }
                            next == 'u' && i + 5 < raw.length && HEX4_REGEX.matches(raw.substring(i + 2, i + 6)) -> {
                                out.append('\\')
                                out.append(next)
                            }
                            else -> {
                                out.append("\\\\")
                                out.append(if (next < '\u0020') ' ' else next)
                            }
                        }
                        i += 2
                        continue
                    }
                    when (ch) {
                        '\'' -> {
                            var j = i + 1
                            while (j < raw.length && raw[j].isWhitespace()) j++
                            val nextCh = if (j < raw.length) raw[j] else '\u0000'
                            if (nextCh == '\u0000' || nextCh == ',' || nextCh == ':' || nextCh == '}' || nextCh == ']') {
                                inStr = false
                                out.append('"')
                            } else {
                                out.append('\'')
                            }
                        }
                        '"' -> out.append("\\\"")
                        else -> if (ch < '\u0020') out.append(' ') else out.append(ch)
                    }
                } else {
                    if (ch == '\'') {
                        inStr = true
                        out.append('"')
                    } else {
                        out.append(ch)
                    }
                }
                i++
            }
            return out.toString()
        }

        internal fun decodeHtmlEntities(raw: String): String {
            var s = HTML_TAG_REGEX.replace(raw, "")
                .replace("\\\\u0026", "&")
                .replace("\\u0026", "&")
                .replace("\\/", "/")
                .replace("&nbsp;", " ", ignoreCase = true)
                .replace("&amp;", "&", ignoreCase = true)
                .replace("&lt;", "<", ignoreCase = true)
                .replace("&gt;", ">", ignoreCase = true)
                .replace("&quot;", "\"", ignoreCase = true)
                .replace("&apos;", "'", ignoreCase = true)
                .replace("&#39;", "'")
                .replace("&#x27;", "'", ignoreCase = true)
                .replace("\u00A0", " ")
            s = NUMERIC_ENTITY_REGEX.replace(s) { m ->
                val cp = m.groupValues[1].toIntOrNull()
                if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else ""
            }
            s = HEX_ENTITY_REGEX.replace(s) { m ->
                val cp = m.groupValues[1].toIntOrNull(16)
                if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else ""
            }
            return WHITESPACE_REGEX.replace(s, " ").trim()
        }

        /** 解码歌词 HTML 实体并剔除 UTF-8 BOM，同时保留换行结构。 */
        internal fun cleanLyricText(raw: String): String {
            var s = raw.removePrefix("\uFEFF")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("&nbsp;", " ", ignoreCase = true)
                .replace("&amp;", "&", ignoreCase = true)
                .replace("&lt;", "<", ignoreCase = true)
                .replace("&gt;", ">", ignoreCase = true)
                .replace("&quot;", "\"", ignoreCase = true)
                .replace("&apos;", "'", ignoreCase = true)
                .replace("&#39;", "'")
                .replace("&#x27;", "'", ignoreCase = true)
                .replace("\u00A0", " ")
            s = NUMERIC_ENTITY_REGEX.replace(s) { m ->
                val cp = m.groupValues[1].toIntOrNull()
                if (cp != null && cp in 10..0x10FFFF) String(Character.toChars(cp)) else ""
            }
            s = HEX_ENTITY_REGEX.replace(s) { m ->
                val cp = m.groupValues[1].toIntOrNull(16)
                if (cp != null && cp in 10..0x10FFFF) String(Character.toChars(cp)) else ""
            }
            return s.trim()
        }

        internal fun hasLrcTimestamps(lrc: String): Boolean =
            LYRIC_TIMESTAMP_REGEX.containsMatchIn(lrc)

        internal fun cleanTitleForLyric(title: String): String {
            val trimmed = title.trim()
            BOOK_TITLE_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
                return it
            }
            return WHITESPACE_REGEX.replace(BRACKET_NOISE_REGEX.replace(trimmed, " "), " ").trim()
        }

        /**
         * 从标题与歌手提取用于跨源搜歌词的干净 (歌名, 歌手)：
         * - B 站视频的 artist 是 UP 主而非原唱，直接忽略，避免污染歌词检索；
         * - 自动识别《歌名》与 “歌手 - 歌名” 结构并剔除【无损/MV/高清】等噪声词。
         */
        internal fun parseTitleAndArtistForLyric(
            source: String,
            title: String,
            artist: String = "",
        ): Pair<String, String> {
            val rawTitle = decodeHtmlEntities(title)
            var cleanArtist = if (source == "bilibili") "" else decodeHtmlEntities(artist).split('/', ',', '、').firstOrNull().orEmpty().trim()
            val bookMatch = BOOK_TITLE_REGEX.find(rawTitle)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (bookMatch.isNotEmpty()) {
                if (cleanArtist.isEmpty()) {
                    val beforeBook = rawTitle.substringBefore("《").let { BRACKET_NOISE_REGEX.replace(it, " ") }
                        .let { BILI_NOISE_REGEX.replace(it, " ") }
                        .trim(' ', '-', '–', '—', '|', '｜', '/', ':', '：')
                    if (beforeBook.length in 1..24) cleanArtist = beforeBook
                }
                return bookMatch to cleanArtist
            }

            val stripped = WHITESPACE_REGEX.replace(BRACKET_NOISE_REGEX.replace(rawTitle, " "), " ").trim()
            val sepParts = TITLE_SEP_REGEX.split(stripped, limit = 2).map { it.trim() }.filter { it.isNotEmpty() }
            var cleanName = stripped
            if (sepParts.size == 2) {
                val left = WHITESPACE_REGEX.replace(BILI_NOISE_REGEX.replace(sepParts[0], " "), " ").trim()
                val right = WHITESPACE_REGEX.replace(BILI_NOISE_REGEX.replace(sepParts[1], " "), " ").trim()
                if (left.isNotEmpty() && right.isNotEmpty()) {
                    if (cleanArtist.isEmpty() && left.length <= 24) {
                        cleanArtist = left
                        cleanName = right
                    } else if (cleanArtist.isNotEmpty() &&
                        SongMatcher.normalize(left) == SongMatcher.normalize(cleanArtist)
                    ) {
                        cleanName = right
                    } else {
                        cleanName = left
                    }
                } else if (left.isNotEmpty()) {
                    cleanName = left
                } else if (right.isNotEmpty()) {
                    cleanName = right
                } else {
                    cleanName = ""
                }
            } else {
                cleanName = WHITESPACE_REGEX.replace(BILI_NOISE_REGEX.replace(stripped, " "), " ").trim()
            }
            return cleanName.ifEmpty { cleanTitleForLyric(rawTitle) } to cleanArtist
        }

        internal fun isLyricTitleMatch(expectedTitle: String, candidateTitle: String): Boolean {
            val a = SongMatcher.normalize(expectedTitle)
            val b = SongMatcher.normalize(candidateTitle)
            if (a.isEmpty() || b.isEmpty()) return false
            if (a == b) return true
            if (a.length >= 2 && b.contains(a)) return true
            if (b.length >= 2 && a.contains(b)) return true
            return false
        }

        private fun appendPicParam(url: String, param: String): String {
            if (url.isEmpty()) return ""
            return if (url.contains('?')) "$url&$param" else "$url?$param"
        }
    }

    private data class TencentQuality(
        val sizeKey: String,
        val br: Int,
        val prefix: String,
        val ext: String,
    )

    // ---------- 公共入口 ----------

    fun search(
        keyword: String,
        source: String,
        page: Int,
        count: Int,
        filterVip: Boolean,
    ): List<Song> = when (source) {
        "joox" -> searchGd("joox", "joox", keyword, page, count)
        "gd_netease" -> searchGd("netease", "gd_netease", keyword, page, count)
        "kuwo" -> searchKuwo(keyword, page, count)
        "bilibili" -> searchBilibili(keyword, page, count)
        "audius" -> searchAudius(keyword, page, count)
        "tencent" -> searchTencent(keyword, page, count, filterVip)
        "kugou" -> searchKugou(keyword, page, count, filterVip)
        else -> searchNetease(keyword, page, count, filterVip)
    }

    fun url(source: String, id: String, br: Int = 320): String = when (source) {
        "joox" -> urlGd("joox", id, br)
        "gd_netease" -> urlGd("netease", id, br)
        "kuwo" -> urlKuwo(id)
        "bilibili" -> urlBilibili(id)
        "audius" -> urlAudius(id)
        "tencent" -> urlTencent(id, br)
        "kugou" -> urlKugou(id, br)
        else -> urlNetease(id, br)
    }

    fun pic(source: String, picId: String, size: Int = 300): String {
        if (picId.isEmpty()) return ""
        return when (source) {
            "joox" -> if (picId.startsWith("http", ignoreCase = true)) {
                upgradeHttps(picId)
            } else {
                "https://image.joox.com/JOOXcover/0/$picId/$size"
            }
            "gd_netease" -> if (DIGITS_REGEX.matches(picId)) {
                "https://p3.music.126.net/${neteaseEncryptId(picId)}/$picId.jpg?param=${size}y$size"
            } else {
                picGd("netease", picId, size)
            }
            "kuwo" -> picKuwo(picId)
            "bilibili" -> picBilibili(picId)
            "audius" -> picAudius(picId)
            "netease" -> "https://p3.music.126.net/${neteaseEncryptId(picId)}/$picId.jpg?param=${size}y$size"
            "tencent" -> "https://y.gtimg.cn/music/photo_new/T002R${size}x${size}M000$picId.jpg?max_age=2592000"
            "kugou" -> picKugou(picId)
            else -> ""
        }
    }

    fun lyric(source: String, id: String): Pair<String, String>? = when (source) {
        "joox" -> lyricGd("joox", id)
        "gd_netease" -> lyricGd("netease", id)
        "kuwo" -> lyricKuwo(id)
        "bilibili", "audius" -> null
        "tencent" -> lyricTencent(id)
        "kugou" -> lyricKugou(id)
        else -> lyricNetease(id)
    }

    /** 网易云免费歌词兜底（无需 VIP，中文曲库最全），按歌名/歌手搜索最佳匹配并拉取同步歌词。 */
    fun lyricNeteaseFallback(
        cleanName: String,
        cleanArtist: String = "",
        excludeId: String = "",
    ): Pair<String, String>? {
        if (cleanName.isBlank()) return null
        val query = "$cleanName $cleanArtist".trim()
        val songs = runCatching {
            searchNetease(query, page = 1, count = 6, filterVip = false)
        }.getOrDefault(emptyList())
        if (songs.isEmpty()) return null

        val normArtist = SongMatcher.normalize(cleanArtist)
        val ranked = songs.mapNotNull { s ->
            if (excludeId.isNotEmpty() && s.id == excludeId) return@mapNotNull null
            if (!isLyricTitleMatch(cleanName, s.name)) return@mapNotNull null
            var score = SongMatcher.scoreCandidate(s, cleanName, cleanArtist, filterJunk = true)
            if (normArtist.isNotEmpty()) {
                val candArtist = SongMatcher.normalize(s.artist)
                if (candArtist.contains(normArtist) || normArtist.contains(candArtist)) {
                    score += 40
                }
            }
            s to score
        }.sortedByDescending { it.second }

        var plainCandidate: Pair<String, String>? = null
        for ((cand, _) in ranked.take(2)) {
            val pair = runCatching { lyricNetease(cand.id) }.getOrNull() ?: continue
            if (hasLrcTimestamps(pair.first) || hasLrcTimestamps(pair.second)) {
                return pair
            }
            if (plainCandidate == null && (pair.first.isNotBlank() || pair.second.isNotBlank())) {
                plainCandidate = pair
            }
        }
        return plainCandidate
    }

    /** LRCLIB 开源同步歌词兜底（免鉴权、无风控），校验歌名匹配且优先同步歌词。 */
    fun lyricLrclib(name: String, artist: String = "", source: String = ""): Pair<String, String>? {
        val (cleanName, cleanArtist) = parseTitleAndArtistForLyric(source, name, artist)
        return lyricLrclibClean(cleanName, cleanArtist)
    }

    private fun lyricLrclibClean(cleanName: String, cleanArtist: String): Pair<String, String>? {
        if (cleanName.isEmpty()) return null
        val queries = buildList {
            val withArtist = "$cleanName $cleanArtist".trim()
            if (withArtist.isNotEmpty()) add(withArtist)
            if (cleanArtist.isNotBlank() && cleanName != withArtist) add(cleanName)
        }
        var plainFallback = ""
        for (q in queries) {
            val raw = runCatching {
                get(
                    source = "lrclib",
                    url = "https://lrclib.net/api/search",
                    params = mapOf("q" to q),
                )
            }.getOrNull() ?: continue
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val trackName = item.jsonStr("trackName").ifEmpty { item.jsonStr("name") }
                if (trackName.isNotEmpty() && !isLyricTitleMatch(cleanName, trackName)) continue
                val synced = cleanLyricText(item.jsonStr("syncedLyrics"))
                if (synced.isNotEmpty()) return synced to ""
                if (plainFallback.isEmpty()) {
                    plainFallback = cleanLyricText(item.jsonStr("plainLyrics"))
                }
            }
        }
        return if (plainFallback.isNotEmpty()) plainFallback to "" else null
    }

    /**
     * 三级跨源歌词兜底链（网易云免费歌词 → LRCLIB）：
     * 优先返回带时间轴的同步歌词；均无同步歌词时回退纯文本歌词。
     */
    fun lyricFallbackChain(
        source: String,
        name: String,
        artist: String = "",
        excludeId: String = "",
    ): Pair<String, String>? {
        val (cleanName, cleanArtist) = parseTitleAndArtistForLyric(source, name, artist)
        if (cleanName.isEmpty()) return null

        var plainFallback: Pair<String, String>? = null
        val neteasePair = lyricNeteaseFallback(cleanName, cleanArtist, excludeId = excludeId)
        if (neteasePair != null) {
            if (hasLrcTimestamps(neteasePair.first) || hasLrcTimestamps(neteasePair.second)) {
                return neteasePair
            }
            plainFallback = neteasePair
        }

        val lrclibPair = lyricLrclibClean(cleanName, cleanArtist)
        if (lrclibPair != null) {
            if (hasLrcTimestamps(lrclibPair.first) || hasLrcTimestamps(lrclibPair.second)) {
                return lrclibPair
            }
            if (plainFallback == null) plainFallback = lrclibPair
        }
        return plainFallback
    }

    /** 网易云歌单原始结构，与 api.php?types=playlist 返回对齐。 */
    fun playlist(id: String): JSONObject {
        val raw = neteaseWeapi(
            "https://music.163.com/api/v6/playlist/detail",
            JSONObject().apply {
                put("s", "0")
                put("id", id)
                put("n", "1000")
                put("t", "0")
            },
        )
        return runCatching { JSONObject(raw) }
            .getOrElse { throw ApiException("歌单数据格式错误") }
    }

    fun comments(
        id: String,
        source: String,
        page: Int,
        count: Int,
    ): Pair<List<CommentItem>, List<CommentItem>> = when (source) {
        "gd_netease", "netease" -> commentsNetease(id, page, count)
        "tencent" -> commentsTencent(id, page, count)
        "kugou" -> commentsKugou(id, page, count)
        else -> emptyList<CommentItem>() to emptyList()
    }

    // ---------- 网易云 ----------

    private fun searchNetease(keyword: String, page: Int, count: Int, filterVip: Boolean): List<Song> {
        val raw = neteaseWeapi(
            "https://music.163.com/api/cloudsearch/pc",
            JSONObject().apply {
                put("s", keyword)
                put("type", 1)
                put("limit", count)
                put("total", "true")
                put("offset", (page - 1).coerceAtLeast(0) * count)
            },
        )
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val songs = root.optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        val out = ArrayList<Song>(songs.length())
        for (i in 0 until songs.length()) {
            val s = songs.optJSONObject(i) ?: continue
            val fee = s.optInt("fee", 0)
            // 对齐 api.php:207 — fee=1 为 VIP，fee=4 为付费专辑
            if (filterVip && (fee == 1 || fee == 4)) continue
            val sid = s.jsonStr("id")
            if (sid.isEmpty()) continue
            val al = s.optJSONObject("al")
            val picUrl = upgradeHttps(al?.jsonStr("picUrl").orEmpty())
            val picId = PIC_ID_REGEX.find(picUrl)?.groupValues?.getOrNull(1)
                ?: al?.jsonStr("pic_str")?.ifEmpty { al.jsonStr("pic") }.orEmpty()
            val artist = buildString {
                val ar = s.optJSONArray("ar")
                if (ar != null) {
                    for (j in 0 until ar.length()) {
                        val n = ar.optJSONObject(j)?.jsonStr("name").orEmpty()
                        if (n.isNotEmpty()) {
                            if (isNotEmpty()) append("/")
                            append(n)
                        }
                    }
                }
            }
            out.add(
                Song(
                    id = sid,
                    name = s.jsonStr("name"),
                    artist = artist,
                    album = al?.jsonStr("name").orEmpty(),
                    source = "netease",
                    urlId = sid,
                    picId = picId,
                    lyricId = sid,
                    pic = appendPicParam(picUrl, "param=300y300"),
                )
            )
        }
        return out
    }

    private fun urlNetease(id: String, br: Int): String {
        val raw = neteaseWeapi(
            "https://music.163.com/api/song/enhance/player/url",
            JSONObject().apply {
                put("ids", JSONArray().put(id))
                put("br", br * 1000)
            },
        )
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        val item = root.optJSONArray("data")?.optJSONObject(0) ?: return ""
        val ufUrl = item.optJSONObject("uf")?.jsonStr("url").orEmpty()
        val url = ufUrl.ifEmpty { item.jsonStr("url") }
        return upgradeHttps(url)
    }

    private fun lyricNetease(id: String): Pair<String, String>? {
        val raw = neteaseWeapi(
            "https://music.163.com/api/song/lyric",
            JSONObject().apply {
                put("id", id)
                put("os", "linux")
                put("lv", -1)
                put("kv", -1)
                put("tv", -1)
            },
        )
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val lrc = cleanLyricText(root.optJSONObject("lrc")?.jsonStr("lyric").orEmpty())
        val tlyric = cleanLyricText(root.optJSONObject("tlyric")?.jsonStr("lyric").orEmpty())
        return if (lrc.isBlank() && tlyric.isBlank()) null else lrc to tlyric
    }

    private fun commentsNetease(id: String, page: Int, count: Int): Pair<List<CommentItem>, List<CommentItem>> {
        if (!DIGITS_REGEX.matches(id.trim())) return emptyList<CommentItem>() to emptyList()
        val raw = neteaseWeapi(
            "https://music.163.com/weapi/v1/resource/comments/R_SO_4_$id",
            JSONObject().apply {
                put("rid", "R_SO_4_$id")
                put("offset", (page - 1).coerceAtLeast(0) * count)
                put("total", "true")
                put("limit", count)
            },
        )
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList<CommentItem>() to emptyList()
        fun parse(key: String): List<CommentItem> {
            val arr = root.optJSONArray(key) ?: return emptyList()
            val out = ArrayList<CommentItem>(arr.length())
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val u = c.optJSONObject("user")
                out.add(
                    CommentItem(
                        id = c.jsonStr("commentId"),
                        userName = u?.jsonStr("nickname").orEmpty(),
                        avatar = upgradeHttps(u?.jsonStr("avatarUrl").orEmpty()),
                        time = formatEpoch(c.optLong("time", 0L)),
                        content = c.jsonStr("content"),
                    )
                )
            }
            return out
        }
        return parse("hotComments") to parse("comments")
    }

    // ---------- QQ 音乐 (tencent) ----------

    private fun searchTencent(keyword: String, page: Int, count: Int, filterVip: Boolean): List<Song> {
        val payload = JSONObject().put(
            "req_1",
            JSONObject()
                .put("method", "DoSearchForQQMusicDesktop")
                .put("module", "music.search.SearchCgiService")
                .put(
                    "param",
                    JSONObject()
                        .put("num_per_page", count)
                        .put("page_num", page)
                        .put("query", keyword)
                        .put("search_type", 0),
                ),
        ).toString()
        val raw = runCatching {
            postRaw("tencent_musicu", "https://u.y.qq.com/cgi-bin/musicu.fcg", payload)
        }.getOrDefault("")
        val list = runCatching { JSONObject(raw) }.getOrNull()
            ?.optJSONObject("req_1")
            ?.optJSONObject("data")
            ?.optJSONObject("body")
            ?.optJSONObject("song")
            ?.optJSONArray("list")
        if (list == null || list.length() == 0) {
            return searchTencentVkeysFallback(keyword, page, count, filterVip)
        }
        val out = ArrayList<Song>(list.length())
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val pay = item.optJSONObject("pay")
            if (filterVip && pay != null) {
                if (pay.optInt("pay_play", 0) == 1 || pay.optInt("payplay", 0) == 1) continue
            }
            val mid = item.jsonStr("mid").ifEmpty { item.jsonStr("songmid") }
            if (mid.isEmpty()) continue
            val name = item.jsonStr("name").ifEmpty { item.jsonStr("songname") }
            val albumObj = item.optJSONObject("album")
            val album = albumObj?.jsonStr("name")?.trim().orEmpty()
                .ifEmpty { albumObj?.jsonStr("title")?.trim().orEmpty() }
                .ifEmpty { item.jsonStr("albumname") }
            val picId = albumObj?.jsonStr("mid").orEmpty().ifEmpty { item.jsonStr("albummid") }
            val artist = buildString {
                val singers = item.optJSONArray("singer")
                if (singers != null) {
                    for (j in 0 until singers.length()) {
                        val n = singers.optJSONObject(j)?.jsonStr("name").orEmpty()
                        if (n.isNotEmpty()) {
                            if (isNotEmpty()) append("/")
                            append(n)
                        }
                    }
                }
            }
            out.add(
                Song(
                    id = mid,
                    name = name,
                    artist = artist,
                    album = album,
                    source = "tencent",
                    urlId = mid,
                    picId = picId,
                    lyricId = mid,
                    pic = if (picId.isNotEmpty()) pic("tencent", picId) else "",
                )
            )
        }
        return out
    }

    /** QQ 官方 musicu.fcg 偶发 2001 频控时回退落月公共搜索接口，仍保持相同 VIP 过滤口径。 */
    private fun searchTencentVkeysFallback(keyword: String, page: Int, count: Int, filterVip: Boolean): List<Song> {
        val raw = runCatching {
            get(
                source = "audius",
                url = "https://api.vkeys.cn/v2/music/tencent",
                params = mapOf(
                    "word" to keyword,
                    "num" to count.toString(),
                    "page" to page.toString(),
                ),
            )
        }.getOrNull() ?: return emptyList()
        val arr = runCatching { JSONObject(raw) }.getOrNull()?.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (filterVip && item.jsonStr("pay") == "付费") continue
            val mid = item.jsonStr("mid")
            if (mid.isEmpty()) continue
            val cover = upgradeHttps(item.jsonStr("cover"))
            val albumMid = QQ_COVER_MID_REGEX.find(cover)?.groupValues?.getOrNull(1).orEmpty()
            out.add(
                Song(
                    id = mid,
                    name = item.jsonStr("song"),
                    artist = item.jsonStr("singer"),
                    album = item.jsonStr("album"),
                    source = "tencent",
                    urlId = mid,
                    picId = albumMid,
                    lyricId = mid,
                    pic = cover,
                )
            )
        }
        return out
    }

    private fun urlTencent(id: String, br: Int): String {
        val raw = get(
            source = "tencent",
            url = "https://c.y.qq.com/v8/fcg-bin/fcg_play_single_song.fcg",
            params = mapOf(
                "songmid" to id,
                "platform" to "yqq",
                "format" to "json",
            ),
        )
        val item = runCatching { JSONObject(raw) }.getOrNull()
            ?.optJSONArray("data")?.optJSONObject(0) ?: return ""
        val mid = item.jsonStr("mid")
        val songType = item.optInt("type", 0)
        val file = item.optJSONObject("file") ?: return ""
        val mediaMid = file.jsonStr("media_mid")
        if (mid.isEmpty() || mediaMid.isEmpty()) return ""

        val qualities = listOf(
            TencentQuality("size_flac", 999, "F000", "flac"),
            TencentQuality("size_320mp3", 320, "M800", "mp3"),
            TencentQuality("size_192aac", 192, "C600", "m4a"),
            TencentQuality("size_128mp3", 128, "M500", "mp3"),
            TencentQuality("size_96aac", 96, "C400", "m4a"),
            TencentQuality("size_48aac", 48, "C200", "m4a"),
            TencentQuality("size_24aac", 24, "C100", "m4a"),
        )

        val songmids = JSONArray()
        val filenames = JSONArray()
        val songtypes = JSONArray()
        for (q in qualities) {
            songmids.put(mid)
            filenames.put("${q.prefix}$mediaMid.${q.ext}")
            songtypes.put(songType)
        }

        val payload = JSONObject().put(
            "req_0",
            JSONObject()
                .put("module", "vkey.GetVkeyServer")
                .put("method", "CgiGetVkey")
                .put(
                    "param",
                    JSONObject()
                        .put("guid", Random.nextLong(1, 10_000_000_000L).toString())
                        .put("songmid", songmids)
                        .put("filename", filenames)
                        .put("songtype", songtypes)
                        .put("uin", "0")
                        .put("loginflag", 1)
                        .put("platform", "20"),
                ),
        )

        val vkeyRaw = get(
            source = "tencent",
            url = "https://u.y.qq.com/cgi-bin/musicu.fcg",
            params = mapOf(
                "format" to "json",
                "platform" to "yqq.json",
                "needNewCode" to "0",
                "data" to payload.toString(),
            ),
        )
        val vkeyData = runCatching { JSONObject(vkeyRaw) }.getOrNull()
            ?.optJSONObject("req_0")?.optJSONObject("data") ?: return ""
        val sipArr = vkeyData.optJSONArray("sip")
        var sip = ""
        if (sipArr != null) {
            for (i in 0 until sipArr.length()) {
                val cand = sipArr.optString(i).trim()
                if (cand.isNotEmpty()) {
                    sip = cand
                    break
                }
            }
        }
        val midUrlInfo = vkeyData.optJSONArray("midurlinfo") ?: return ""
        if (sip.isEmpty()) return ""

        for ((index, q) in qualities.withIndex()) {
            if (file.optLong(q.sizeKey, 0L) > 0L && q.br <= br && index < midUrlInfo.length()) {
                val info = midUrlInfo.optJSONObject(index) ?: continue
                val vkey = info.jsonStr("vkey")
                val purl = info.jsonStr("purl")
                if (vkey.isNotEmpty() && purl.isNotEmpty()) {
                    return sip + purl
                }
            }
        }
        return ""
    }

    private fun lyricTencent(id: String): Pair<String, String>? {
        val raw = get(
            source = "tencent",
            url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg",
            params = mapOf(
                "songmid" to id,
                "g_tk" to "5381",
            ),
        )
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val root = runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull() ?: return null
        val lrc = cleanLyricText(decodeBase64Utf8(root.jsonStr("lyric")))
        val trans = cleanLyricText(decodeBase64Utf8(root.jsonStr("trans")))
        return if (lrc.isBlank() && trans.isBlank()) null else lrc to trans
    }

    private fun commentsTencent(id: String, page: Int, count: Int): Pair<List<CommentItem>, List<CommentItem>> {
        val infoRaw = runCatching {
            get(
                source = "tencent",
                url = "https://c.y.qq.com/v8/fcg-bin/fcg_play_single_song.fcg",
                params = mapOf(
                    "songmid" to id,
                    "platform" to "yqq",
                    "format" to "json",
                ),
            )
        }.getOrDefault("")
        val topId = runCatching { JSONObject(infoRaw) }.getOrNull()
            ?.optJSONArray("data")?.optJSONObject(0)?.jsonStr("id").orEmpty()
            .takeIf { DIGITS_REGEX.matches(it) }
            ?: return emptyList<CommentItem>() to emptyList()
        val raw = get(
            source = "tencent",
            url = "https://c.y.qq.com/base/fcgi-bin/fcg_global_comment_h5.fcg",
            params = mapOf(
                "biztype" to "1",
                "topid" to topId,
                "cmd" to "8",
                "pagenum" to (page - 1).coerceAtLeast(0).toString(),
                "pagesize" to count.toString(),
            ),
        )
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList<CommentItem>() to emptyList()
        fun parse(section: String): List<CommentItem> {
            val arr = root.optJSONObject(section)?.optJSONArray("commentlist") ?: return emptyList()
            val out = ArrayList<CommentItem>(arr.length())
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                out.add(
                    CommentItem(
                        id = c.jsonStr("commentid"),
                        userName = c.jsonStr("nick"),
                        avatar = c.jsonStr("avatarurl"),
                        time = formatEpoch(c.optLong("time", 0L)),
                        content = c.jsonStr("rootcommentcontent"),
                    )
                )
            }
            return out
        }
        return parse("hot_comment") to parse("comment")
    }

    // ---------- 酷狗 (kugou) ----------

    private fun searchKugou(keyword: String, page: Int, count: Int, filterVip: Boolean): List<Song> {
        val raw = get(
            source = "kugou",
            url = "http://mobilecdn.kugou.com/api/v3/search/song",
            params = mapOf(
                "api_ver" to "1",
                "area_code" to "1",
                "correct" to "1",
                "pagesize" to count.toString(),
                "plat" to "2",
                "tag" to "1",
                "sver" to "5",
                "showtype" to "10",
                "page" to page.toString(),
                "keyword" to keyword,
                "version" to "8990",
            ),
        )
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val info = root.optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        val out = ArrayList<Song>(info.length())
        for (i in 0 until info.length()) {
            val s = info.optJSONObject(i) ?: continue
            // 对齐 api.php:219 — privilege == 0 可播放
            if (filterVip && s.optInt("privilege", 0) != 0) continue
            val hash = s.jsonStr("hash")
            if (hash.isEmpty()) continue
            val rawName = s.jsonStr("filename").ifEmpty { s.jsonStr("fileName") }
            val parts = rawName.split(" - ", limit = 2)
            val artist: String
            val name: String
            if (parts.size == 2) {
                artist = parts[0].split("、").joinToString("/")
                name = parts[1]
            } else {
                artist = s.jsonStr("singername")
                name = rawName
            }
            out.add(
                Song(
                    id = hash,
                    name = name,
                    artist = artist,
                    album = s.jsonStr("album_name"),
                    source = "kugou",
                    urlId = hash,
                    picId = hash,
                    lyricId = hash,
                )
            )
        }
        return out
    }

    private fun urlKugou(id: String, br: Int): String {
        val bodyJson = JSONObject()
            .put("relate", 1)
            .put("userid", "0")
            .put("vip", 0)
            .put("appid", 1000)
            .put("token", "")
            .put("behavior", "download")
            .put("area_code", "1")
            .put("clientver", "8990")
            .put(
                "resource",
                JSONArray().put(
                    JSONObject()
                        .put("id", 0)
                        .put("type", "audio")
                        .put("hash", id),
                ),
            )
            .toString()

        val raw = runCatching {
            postRaw("kugou", "http://media.store.kugou.com/v1/get_res_privilege", bodyJson)
        }.getOrDefault("")
        val goods = runCatching { JSONObject(raw) }.getOrNull()
            ?.optJSONArray("data")?.optJSONObject(0)
            ?.optJSONArray("relate_goods")

        var maxBr = 0
        var bestUrl = ""
        if (goods != null) {
            for (i in 0 until goods.length()) {
                val vo = goods.optJSONObject(i) ?: continue
                val bitrate = vo.optJSONObject("info")?.optInt("bitrate", 0) ?: 0
                val hash = vo.jsonStr("hash")
                if (hash.isEmpty() || bitrate > br || bitrate <= maxBr) continue

                val tRaw = runCatching {
                    get(
                        source = "kugou",
                        url = "http://trackercdn.kugou.com/i/v2/",
                        params = mapOf(
                            "hash" to hash,
                            "key" to md5Hex(hash + "kgcloudv2"),
                            "pid" to "3",
                            "behavior" to "play",
                            "cmd" to "25",
                            "version" to "8990",
                        ),
                    )
                }.getOrNull() ?: continue

                val t = runCatching { JSONObject(tRaw) }.getOrNull() ?: continue
                val urlField = t.opt("url") ?: continue
                val candidates = ArrayList<String>()
                when (urlField) {
                    is JSONArray -> {
                        for (j in 0 until urlField.length()) {
                            urlField.optString(j).takeIf { it.isNotEmpty() }?.let(candidates::add)
                        }
                    }
                    is String -> if (urlField.isNotEmpty()) candidates.add(urlField)
                }
                if (candidates.isEmpty()) continue

                // 对齐 Meting.php:1352-1374 — 优先选证书有效的 *.kugou.com（避开 *.tx.kugou.com）
                var selected = candidates.firstOrNull { isPreferredKugouHost(it) } ?: candidates.first()
                if (isPreferredKugouHost(selected)) {
                    selected = upgradeHttps(selected)
                }
                maxBr = t.optInt("bitRate", bitrate * 1000) / 1000
                bestUrl = selected
            }
        }
        if (bestUrl.isNotEmpty()) return bestUrl

        // get_res_privilege / trackercdn 失效时回退 m.kugou.com playInfo 接口
        return urlKugouFallback(id)
    }

    private fun urlKugouFallback(hash: String): String {
        val raw = runCatching {
            postForm(
                source = "kugou",
                url = "http://m.kugou.com/app/i/getSongInfo.php",
                params = mapOf(
                    "cmd" to "playInfo",
                    "hash" to hash,
                    "from" to "mkugou",
                ),
            )
        }.getOrNull() ?: return ""
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        val candidates = ArrayList<String>()
        root.jsonStr("url").takeIf { it.isNotEmpty() }?.let(candidates::add)
        root.optJSONArray("backup_url")?.let { arr ->
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotEmpty() }?.let(candidates::add)
            }
        }
        if (candidates.isEmpty()) return ""
        var selected = candidates.firstOrNull { isPreferredKugouHost(it) } ?: candidates.first()
        if (isPreferredKugouHost(selected)) {
            selected = upgradeHttps(selected)
        }
        return selected
    }

    private fun isPreferredKugouHost(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return host.endsWith(".kugou.com", ignoreCase = true) &&
            !host.endsWith(".tx.kugou.com", ignoreCase = true)
    }

    private fun picKugou(hash: String): String {
        val raw = postForm(
            source = "kugou",
            url = "http://m.kugou.com/app/i/getSongInfo.php",
            params = mapOf(
                "cmd" to "playInfo",
                "hash" to hash,
                "from" to "mkugou",
            ),
        )
        val imgUrl = runCatching { JSONObject(raw) }.getOrNull()?.jsonStr("imgUrl").orEmpty()
        return imgUrl.replace("{size}", "400")
    }

    private fun lyricKugou(hash: String): Pair<String, String>? {
        val searchRaw = get(
            source = "kugou",
            url = "http://krcs.kugou.com/search",
            params = mapOf(
                "keyword" to " - ",
                "ver" to "1",
                "hash" to hash,
                "client" to "mobi",
                "man" to "yes",
            ),
        )
        val candidate = runCatching { JSONObject(searchRaw) }.getOrNull()
            ?.optJSONArray("candidates")?.optJSONObject(0) ?: return null
        val accessKey = candidate.jsonStr("accesskey")
        val cid = candidate.jsonStr("id")
        if (accessKey.isEmpty() || cid.isEmpty()) return null

        val dlRaw = get(
            source = "kugou",
            url = "http://lyrics.kugou.com/download",
            params = mapOf(
                "charset" to "utf8",
                "accesskey" to accessKey,
                "id" to cid,
                "client" to "mobi",
                "fmt" to "lrc",
                "ver" to "1",
            ),
        )
        val content = runCatching { JSONObject(dlRaw) }.getOrNull()?.jsonStr("content").orEmpty()
        val lrc = cleanLyricText(decodeBase64Utf8(content))
        return if (lrc.isBlank()) null else lrc to ""
    }

    private fun commentsKugou(id: String, page: Int, count: Int): Pair<List<CommentItem>, List<CommentItem>> {
        val raw = get(
            source = "kugou",
            url = "http://m.comment.service.kugou.com/index.php",
            params = mapOf(
                "r" to "commentsv2/getCommentWithLike",
                "code" to "fc4be23b4e972707f36b8a828a93ba8a",
                "extdata" to id,
                "pagesize" to count.toString(),
                "p" to page.toString(),
            ),
        )
        val arr = runCatching { JSONObject(raw) }.getOrNull()?.optJSONArray("list")
            ?: return emptyList<CommentItem>() to emptyList()
        val out = ArrayList<CommentItem>(arr.length())
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            out.add(
                CommentItem(
                    id = c.jsonStr("hash"),
                    userName = c.jsonStr("user_name"),
                    avatar = c.jsonStr("user_pic"),
                    time = c.jsonStr("addtime"),
                    content = c.jsonStr("content"),
                )
            )
        }
        return emptyList<CommentItem>() to out
    }

    // ---------- GD 音乐台兼容源（joox / gd_netease） ----------

    private fun gdEndpoint(): String =
        sanitizeGdApiUrl(gdApiUrl()).ifEmpty { DEFAULT_GD_API_URL }

    private fun searchGd(
        gdSource: String,
        outputSource: String,
        keyword: String,
        page: Int,
        count: Int,
    ): List<Song> {
        val raw = get(
            source = "gdstudio",
            url = gdEndpoint(),
            params = mapOf(
                "types" to "search",
                "source" to gdSource,
                "name" to keyword,
                "count" to count.toString(),
                "pages" to page.toString(),
            ),
        )
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val sid = item.jsonStr("id")
            if (sid.isEmpty()) continue
            val picId = item.jsonStr("pic_id")
            val urlId = item.jsonStr("url_id").ifEmpty { sid }
            val lyricId = item.jsonStr("lyric_id").ifEmpty { sid }
            val artist = item.optJSONArray("artist")?.let { a ->
                buildString {
                    for (j in 0 until a.length()) {
                        val n = a.optString(j).trim()
                        if (n.isNotEmpty()) {
                            if (isNotEmpty()) append("/")
                            append(n)
                        }
                    }
                }
            } ?: item.jsonStr("artist")
            val directPic = when {
                gdSource == "joox" && picId.isNotEmpty() ->
                    if (picId.startsWith("http", ignoreCase = true)) upgradeHttps(picId)
                    else "https://image.joox.com/JOOXcover/0/$picId/300"
                gdSource == "netease" && DIGITS_REGEX.matches(picId) ->
                    "https://p3.music.126.net/${neteaseEncryptId(picId)}/$picId.jpg?param=300y300"
                else -> ""
            }
            out.add(
                Song(
                    id = sid,
                    name = item.jsonStr("name"),
                    artist = artist,
                    album = item.jsonStr("album"),
                    source = outputSource,
                    urlId = urlId,
                    picId = picId,
                    lyricId = lyricId,
                    pic = directPic,
                )
            )
        }
        return out
    }

    private fun urlGd(gdSource: String, id: String, br: Int): String {
        val raw = get(
            source = "gdstudio",
            url = gdEndpoint(),
            params = mapOf(
                "types" to "url",
                "source" to gdSource,
                "id" to id,
                "br" to br.toString(),
            ),
        )
        val url = runCatching { JSONObject(raw) }.getOrNull()?.jsonStr("url").orEmpty()
        return upgradeHttps(url)
    }

    private fun picGd(gdSource: String, picId: String, size: Int): String {
        val raw = runCatching {
            get(
                source = "gdstudio",
                url = gdEndpoint(),
                params = mapOf(
                    "types" to "pic",
                    "source" to gdSource,
                    "id" to picId,
                    "size" to size.toString(),
                ),
            )
        }.getOrNull() ?: return ""
        return upgradeHttps(runCatching { JSONObject(raw) }.getOrNull()?.jsonStr("url").orEmpty())
    }

    private fun lyricGd(gdSource: String, id: String): Pair<String, String>? {
        val raw = runCatching {
            get(
                source = "gdstudio",
                url = gdEndpoint(),
                params = mapOf(
                    "types" to "lyric",
                    "source" to gdSource,
                    "id" to id,
                ),
            )
        }.getOrNull() ?: return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val lrc = cleanLyricText(root.jsonStr("lyric"))
        val tlyric = cleanLyricText(root.jsonStr("tlyric"))
        return if (lrc.isBlank() && tlyric.isBlank()) null else lrc to tlyric
    }

    // ---------- 酷我音乐 (kuwo) ----------

    private fun searchKuwo(keyword: String, page: Int, count: Int): List<Song> {
        val raw = get(
            source = "kuwo",
            url = "http://search.kuwo.cn/r.s",
            params = mapOf(
                "all" to keyword,
                "ft" to "music",
                "itemset" to "web_2013",
                "client" to "kt",
                "pn" to (page - 1).coerceAtLeast(0).toString(),
                "rn" to count.toString(),
                "rformat" to "json",
                "encoding" to "utf8",
            ),
        )
        val root = runCatching { JSONObject(kuwoSingleQuotedToJson(raw)) }.getOrNull() ?: return emptyList()
        val list = root.optJSONArray("abslist") ?: return emptyList()
        val out = ArrayList<Song>(list.length())
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val rid = item.jsonStr("MUSICRID").removePrefix("MUSIC_").removePrefix("music_")
            if (rid.isEmpty()) continue
            val name = decodeHtmlEntities(item.jsonStr("SONGNAME"))
            val artist = decodeHtmlEntities(item.jsonStr("ARTIST"))
                .split("&").map { it.trim() }.filter { it.isNotEmpty() }.joinToString("/")
            val album = decodeHtmlEntities(item.jsonStr("ALBUM"))
            val picShort = item.jsonStr("web_albumpic_short").trim()
            val pic = when {
                picShort.isEmpty() -> ""
                picShort.startsWith("http", ignoreCase = true) -> upgradeHttps(picShort)
                else -> "https://img1.kuwo.cn/star/albumcover/${picShort.trimStart('/')}"
            }
            out.add(
                Song(
                    id = rid,
                    name = name,
                    artist = artist,
                    album = album,
                    source = "kuwo",
                    urlId = rid,
                    picId = rid,
                    lyricId = rid,
                    pic = pic,
                )
            )
        }
        return out
    }

    private fun urlKuwo(id: String): String {
        val rid = id.trim().removePrefix("MUSIC_").removePrefix("music_")
        if (!DIGITS_REGEX.matches(rid)) return ""
        val raw = get(
            source = "kuwo",
            url = "http://antiserver.kuwo.cn/anti.s",
            params = mapOf(
                "type" to "convert_url",
                "rid" to "MUSIC_$rid",
                "format" to "mp3",
                "response" to "url",
            ),
        ).trim()
        return if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            raw
        } else {
            ""
        }
    }

    private fun kuwoInfoAndLrc(id: String): JSONObject? {
        val rid = id.trim().removePrefix("MUSIC_").removePrefix("music_")
        if (!DIGITS_REGEX.matches(rid)) return null
        val raw = runCatching {
            get(
                source = "kuwo",
                url = "http://m.kuwo.cn/newh5/singles/songinfoandlrc",
                params = mapOf("musicId" to rid),
            )
        }.getOrNull() ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()?.optJSONObject("data")
    }

    private fun picKuwo(id: String): String {
        val pic = kuwoInfoAndLrc(id)?.optJSONObject("songinfo")?.jsonStr("pic").orEmpty()
        return upgradeHttps(pic)
    }

    private fun lyricKuwo(id: String): Pair<String, String>? {
        val arr = kuwoInfoAndLrc(id)?.optJSONArray("lrclist") ?: return null
        if (arr.length() == 0) return null
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val timeRaw = row.jsonStr("time").trim()
            if (timeRaw.isEmpty()) continue
            val sec = timeRaw.toDoubleOrNull() ?: continue
            if (!sec.isFinite() || sec < 0.0) continue
            val line = cleanLyricText(row.jsonStr("lineLyric")).replace('\n', ' ').trim()
            if (line.isEmpty()) continue
            val totalCentis = kotlin.math.round(sec * 100.0).toLong()
            val min = totalCentis / 6000L
            val remSec = (totalCentis % 6000L) / 100.0
            sb.append("[%02d:%05.2f]%s\n".format(Locale.US, min, remSec, line))
        }
        val lrc = sb.toString().trim()
        return if (lrc.isEmpty()) null else lrc to ""
    }

    // ---------- B 站音频 (bilibili) ----------

    private fun searchBilibili(keyword: String, page: Int, count: Int): List<Song> {
        val raw = get(
            source = "bilibili",
            url = "https://api.bilibili.com/x/web-interface/search/type",
            params = mapOf(
                "search_type" to "video",
                "keyword" to keyword,
                "page" to page.toString(),
                "page_size" to count.toString(),
            ),
        )
        val arr = runCatching { JSONObject(raw) }.getOrNull()
            ?.optJSONObject("data")?.optJSONArray("result") ?: return emptyList()
        val out = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val bvid = item.jsonStr("bvid").trim()
            if (!BVID_REGEX.matches(bvid)) continue
            val title = decodeHtmlEntities(item.jsonStr("title"))
            val author = decodeHtmlEntities(item.jsonStr("author")).ifEmpty { "Bilibili" }
            val duration = item.jsonStr("duration").trim()
            val rawPic = item.jsonStr("pic").trim()
            val pic = when {
                rawPic.startsWith("//") -> "https:$rawPic"
                else -> upgradeHttps(rawPic)
            }
            out.add(
                Song(
                    id = bvid,
                    name = title,
                    artist = author,
                    album = if (duration.isNotEmpty()) "B站 · $duration" else "B站音频",
                    source = "bilibili",
                    urlId = bvid,
                    picId = bvid,
                    lyricId = bvid,
                    pic = pic,
                )
            )
        }
        return out
    }

    private fun urlBilibili(bvid: String): String {
        val clean = bvid.trim()
        if (!BVID_REGEX.matches(clean)) return ""
        val plRaw = get(
            source = "bilibili_api",
            url = "https://api.bilibili.com/x/player/pagelist",
            params = mapOf("bvid" to clean),
        )
        val cid = runCatching { JSONObject(plRaw) }.getOrNull()
            ?.optJSONArray("data")?.optJSONObject(0)?.jsonStr("cid").orEmpty()
        if (cid.isEmpty()) return ""

        val puRaw = get(
            source = "bilibili_api",
            url = "https://api.bilibili.com/x/player/playurl",
            params = mapOf(
                "bvid" to clean,
                "cid" to cid,
                "fnval" to "16",
            ),
        )
        val data = runCatching { JSONObject(puRaw) }.getOrNull()?.optJSONObject("data") ?: return ""
        val audios = data.optJSONObject("dash")?.optJSONArray("audio")
        var bestAudio: JSONObject? = null
        var bestBw = -1L
        if (audios != null) {
            for (i in 0 until audios.length()) {
                val a = audios.optJSONObject(i) ?: continue
                val bw = a.optLong("bandwidth", 0L)
                if (bw > bestBw) {
                    bestBw = bw
                    bestAudio = a
                }
            }
        }
        if (bestAudio != null) {
            val candidates = ArrayList<String>()
            bestAudio.jsonStr("baseUrl").ifEmpty { bestAudio.jsonStr("base_url") }
                .takeIf { it.isNotEmpty() }?.let(candidates::add)
            val backups = bestAudio.optJSONArray("backupUrl") ?: bestAudio.optJSONArray("backup_url")
            if (backups != null) {
                for (i in 0 until backups.length()) {
                    backups.optString(i).takeIf { it.isNotEmpty() }?.let(candidates::add)
                }
            }
            val valid = candidates.filter { isBilibiliCdnUrl(it) }
            if (valid.isNotEmpty()) {
                // 优先选择官方 upos 镜像节点，避开跨网易超时的地域 PCDN/mcdn 节点
                val preferred = valid.firstOrNull { u ->
                    val h = u.toHttpUrlOrNull()?.host?.lowercase(Locale.US).orEmpty()
                    h.startsWith("upos-") && !h.contains("mcdn")
                } ?: valid.firstOrNull { u ->
                    val h = u.toHttpUrlOrNull()?.host?.lowercase(Locale.US).orEmpty()
                    !h.contains("mcdn")
                } ?: valid.first()
                return preferred
            }
        }
        val durl = data.optJSONArray("durl")?.optJSONObject(0)?.jsonStr("url").orEmpty()
        return if (durl.isNotEmpty() && isBilibiliCdnUrl(durl)) durl else ""
    }

    private fun picBilibili(bvid: String): String {
        val clean = bvid.trim()
        if (!BVID_REGEX.matches(clean)) return ""
        val raw = runCatching {
            get(
                source = "bilibili",
                url = "https://api.bilibili.com/x/web-interface/view",
                params = mapOf("bvid" to clean),
            )
        }.getOrNull() ?: return ""
        val pic = runCatching { JSONObject(raw) }.getOrNull()
            ?.optJSONObject("data")?.jsonStr("pic").orEmpty()
        return if (pic.startsWith("//")) "https:$pic" else upgradeHttps(pic)
    }

    // ---------- Audius 开放曲库 (audius) ----------

    private fun searchAudius(keyword: String, page: Int, count: Int): List<Song> {
        if (page > 1) return emptyList()
        val raw = get(
            source = "audius",
            url = "https://discoveryprovider.audius.co/v1/tracks/search",
            params = mapOf(
                "query" to keyword,
                "limit" to count.toString(),
            ),
        )
        val arr = runCatching { JSONObject(raw) }.getOrNull()?.optJSONArray("data") ?: return emptyList()
        val out = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val sid = item.jsonStr("id").trim()
            if (!AUDIUS_ID_REGEX.matches(sid)) continue
            val art = item.optJSONObject("artwork")
            val pic = upgradeHttps(
                art?.jsonStr("480x480").orEmpty().ifEmpty { art?.jsonStr("150x150").orEmpty() }
            )
            out.add(
                Song(
                    id = sid,
                    name = item.jsonStr("title"),
                    artist = item.optJSONObject("user")?.jsonStr("name").orEmpty().ifEmpty { "Audius" },
                    album = item.jsonStr("genre").ifEmpty { "Audius" },
                    source = "audius",
                    urlId = sid,
                    picId = sid,
                    lyricId = sid,
                    pic = pic,
                )
            )
        }
        return out
    }

    private fun urlAudius(id: String): String {
        val clean = id.trim()
        if (!AUDIUS_ID_REGEX.matches(clean)) return ""
        return "https://discoveryprovider.audius.co/v1/tracks/$clean/stream"
    }

    private fun picAudius(id: String): String {
        val clean = id.trim()
        if (!AUDIUS_ID_REGEX.matches(clean)) return ""
        val raw = runCatching {
            get("audius", "https://discoveryprovider.audius.co/v1/tracks/$clean")
        }.getOrNull() ?: return ""
        val art = runCatching { JSONObject(raw) }.getOrNull()?.optJSONObject("data")?.optJSONObject("artwork")
        return upgradeHttps(art?.jsonStr("480x480").orEmpty().ifEmpty { art?.jsonStr("150x150").orEmpty() })
    }

    // ---------- 底层 HTTP & 加解密 ----------

    private fun headersFor(source: String): Map<String, String> = when (source) {
        "netease" -> mapOf(
            "Referer" to "https://music.163.com/",
            "Cookie" to sanitizeHeaderValue(neteaseCookie()).ifEmpty { DEFAULT_NETEASE_COOKIE },
            "User-Agent" to "Mozilla/5.0 (iPhone; CPU iPhone OS 15_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148 CloudMusic/0.1.1 NeteaseMusic/8.2.30",
            "X-Real-IP" to randomChinaIp(),
            "Accept" to "*/*",
            "Accept-Language" to "zh-CN,zh;q=0.8,gl;q=0.6,zh-TW;q=0.4",
        )
        "tencent_musicu" -> mapOf(
            "Referer" to "https://y.qq.com/",
            "User-Agent" to DESKTOP_UA,
            "Accept" to "application/json",
        )
        "tencent" -> mapOf(
            "Referer" to "https://y.qq.com/",
            "Cookie" to DEFAULT_TENCENT_COOKIE,
            "User-Agent" to DESKTOP_UA,
            "Accept" to "*/*",
            "Accept-Language" to "zh-CN,zh;q=0.8,gl;q=0.6,zh-TW;q=0.4",
        )
        "kugou" -> mapOf(
            "User-Agent" to "IPhone-8990-searchSong",
            "UNI-UserAgent" to "iOS11.4-Phone8990-1009-0-WiFi",
        )
        "gdstudio" -> mapOf(
            "Referer" to "https://music.gdstudio.xyz/",
            "User-Agent" to DESKTOP_UA,
            "Accept" to "application/json, text/plain, */*",
        )
        "kuwo" -> mapOf(
            "Referer" to "http://www.kuwo.cn/",
            "User-Agent" to DESKTOP_UA,
        )
        "bilibili" -> mapOf(
            "Referer" to "https://www.bilibili.com/",
            "Origin" to "https://www.bilibili.com",
            "Cookie" to "buvid3=infoc;",
            "User-Agent" to DESKTOP_UA,
        )
        "bilibili_api" -> mapOf(
            "Referer" to "https://www.bilibili.com/",
            "User-Agent" to DESKTOP_UA,
        )
        "audius", "lrclib" -> mapOf(
            "User-Agent" to DESKTOP_UA,
            "Accept" to "application/json",
        )
        else -> emptyMap()
    }

    private fun get(source: String, url: String, params: Map<String, String> = emptyMap()): String {
        val httpUrl = url.toHttpUrl().newBuilder().apply {
            params.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
        val req = Request.Builder().url(httpUrl).apply {
            headersFor(source).forEach { (k, v) -> header(k, v) }
        }.get().build()
        return execute(req)
    }

    private fun postForm(source: String, url: String, params: Map<String, String>): String {
        val body = FormBody.Builder().apply {
            params.forEach { (k, v) -> add(k, v) }
        }.build()
        val req = Request.Builder().url(url).apply {
            headersFor(source).forEach { (k, v) -> header(k, v) }
        }.post(body).build()
        return execute(req)
    }

    private fun postRaw(source: String, url: String, jsonBody: String): String {
        val req = Request.Builder().url(url).apply {
            headersFor(source).forEach { (k, v) -> header(k, v) }
        }.post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
        return execute(req)
    }

    private fun execute(req: Request): String {
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 429) throw ApiException("音源请求过于频繁(429)，请稍后再试")
            if (!resp.isSuccessful) throw ApiException("音源请求失败: HTTP ${resp.code}")
            return body
        }
    }

    /** 网易云 weapi 双重 AES-128-CBC + RSA 加密请求。 */
    private fun neteaseWeapi(apiUrl: String, payload: JSONObject): String {
        val skey = randomHex16()
        val iv = NETEASE_IV.toByteArray(Charsets.US_ASCII)
        val first = aesCbcBase64(
            payload.toString().toByteArray(Charsets.UTF_8),
            NETEASE_NONCE.toByteArray(Charsets.US_ASCII),
            iv,
        )
        val params = aesCbcBase64(
            first.toByteArray(Charsets.US_ASCII),
            skey.toByteArray(Charsets.US_ASCII),
            iv,
        )
        val revKey = skey.reversed().toByteArray(Charsets.US_ASCII)
        val encSecKey = BigInteger(1, revKey)
            .modPow(RSA_PUBKEY, RSA_MODULUS)
            .toString(16)
            .padStart(256, '0')

        val weapiUrl = apiUrl.replace("/api/", "/weapi/")
        return postForm(
            source = "netease",
            url = weapiUrl,
            params = mapOf(
                "params" to params,
                "encSecKey" to encSecKey,
            ),
        )
    }

    private fun aesCbcBase64(data: ByteArray, key: ByteArray, iv: ByteArray): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return Base64.encodeToString(cipher.doFinal(data), Base64.NO_WRAP)
    }

    /** 网易云封面 picId 加密，对齐 Meting.php:1178 netease_encryptId。 */
    private fun neteaseEncryptId(id: String): String {
        val magic = "3go8&\$8*3*3h0k(2)2".toByteArray(Charsets.ISO_8859_1)
        val bytes = id.toByteArray(Charsets.ISO_8859_1)
        for (i in bytes.indices) {
            bytes[i] = (bytes[i].toInt() xor magic[i % magic.size].toInt()).toByte()
        }
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        return Base64.encodeToString(digest, Base64.NO_WRAP)
            .replace('/', '_')
            .replace('+', '-')
    }

    private fun randomHex16(): String {
        val bytes = ByteArray(8)
        secureRandom.nextBytes(bytes)
        return buildString(16) {
            for (b in bytes) append("%02x".format(Locale.US, b.toInt() and 0xFF))
        }
    }

    private fun randomChinaIp(): String {
        val v = Random.nextLong(1884815360L, 1884890112L)
        return "${(v shr 24) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 8) and 0xFF}.${v and 0xFF}"
    }

    private fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(32) {
            for (b in digest) append("%02x".format(Locale.US, b.toInt() and 0xFF))
        }
    }

    private fun decodeBase64Utf8(raw: String): String {
        if (raw.isBlank()) return ""
        return runCatching {
            String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrDefault("")
    }

    private fun upgradeHttps(url: String): String {
        if (!url.startsWith("http://", ignoreCase = true)) return url
        val host = url.toHttpUrlOrNull()?.host?.lowercase(Locale.US).orEmpty()
        if (host == "localhost" || host == "127.0.0.1" || host == "::1") return url
        return "https://" + url.substring(7)
    }

    private fun formatEpoch(ts: Long): String {
        if (ts <= 0L) return ""
        val millis = if (ts > 10_000_000_000L) ts else ts * 1000L
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))
    }
}
