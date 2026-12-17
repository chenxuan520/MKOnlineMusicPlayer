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
 * 移植自仓库内 plugns/Meting.php 的 netease / tencent / kugou 三大音源逻辑及 api.php 的 VIP 过滤，
 * 直接通过 OkHttp 与上游音乐平台通信，无需自建 api.php 后端。
 */
internal class DirectMeting(
    private val client: OkHttpClient,
    private val neteaseCookie: () -> String,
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

        private val PIC_ID_REGEX = Regex("""/(\d+)\.""")
        private val QQ_DATA_ID_REGEX = Regex("data-id=\"(\\d+?)\"")
        private val NEWLINE_REGEX = Regex("""[\r\n]+""")

        /** 清理 Cookie 等 HTTP Header 中的换行与非可见 ASCII 字符，避免 OkHttp 抛 IllegalArgumentException。 */
        fun sanitizeHeaderValue(raw: String): String =
            NEWLINE_REGEX.replace(raw.trim(), "; ")
                .filter { it == '\t' || it in '\u0020'..'\u007E' }
                .trim()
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
        "tencent" -> searchTencent(keyword, page, count, filterVip)
        "kugou" -> searchKugou(keyword, page, count, filterVip)
        else -> searchNetease(keyword, page, count, filterVip)
    }

    fun url(source: String, id: String, br: Int = 320): String = when (source) {
        "tencent" -> urlTencent(id, br)
        "kugou" -> urlKugou(id, br)
        else -> urlNetease(id, br)
    }

    fun pic(source: String, picId: String, size: Int = 300): String {
        if (picId.isEmpty()) return ""
        return when (source) {
            "netease" -> "https://p3.music.126.net/${neteaseEncryptId(picId)}/$picId.jpg?param=${size}y$size"
            "tencent" -> "https://y.gtimg.cn/music/photo_new/T002R${size}x${size}M000$picId.jpg?max_age=2592000"
            "kugou" -> picKugou(picId)
            else -> ""
        }
    }

    fun lyric(source: String, id: String): Pair<String, String>? = when (source) {
        "tencent" -> lyricTencent(id)
        "kugou" -> lyricKugou(id)
        else -> lyricNetease(id)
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
        "tencent" -> commentsTencent(id, page, count)
        "kugou" -> commentsKugou(id, page, count)
        else -> commentsNetease(id, page, count)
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
                    pic = if (picUrl.isNotEmpty()) "$picUrl?param=300y300" else "",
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
        val lrc = root.optJSONObject("lrc")?.jsonStr("lyric").orEmpty()
        val tlyric = root.optJSONObject("tlyric")?.jsonStr("lyric").orEmpty()
        return if (lrc.isBlank() && tlyric.isBlank()) null else lrc to tlyric
    }

    private fun commentsNetease(id: String, page: Int, count: Int): Pair<List<CommentItem>, List<CommentItem>> {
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
        val raw = get(
            source = "tencent",
            url = "https://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp",
            params = mapOf(
                "format" to "json",
                "p" to page.toString(),
                "n" to count.toString(),
                "w" to keyword,
                "aggr" to "1",
                "lossless" to "1",
                "cr" to "1",
                "new_json" to "1",
            ),
        )
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val list = root.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list") ?: return emptyList()
        val out = ArrayList<Song>(list.length())
        for (i in 0 until list.length()) {
            val rawItem = list.optJSONObject(i) ?: continue
            val item = rawItem.optJSONObject("musicData") ?: rawItem
            val pay = item.optJSONObject("pay")
            if (filterVip && pay != null) {
                if (pay.optInt("pay_play", 0) == 1 || pay.optInt("payplay", 0) == 1) continue
            }
            val mid = item.jsonStr("mid").ifEmpty { item.jsonStr("songmid") }
            if (mid.isEmpty()) continue
            val name = item.jsonStr("name").ifEmpty { item.jsonStr("songname") }
            val albumObj = item.optJSONObject("album")
            val album = albumObj?.jsonStr("title")?.trim().orEmpty().ifEmpty { item.jsonStr("albumname") }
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
        val sip = vkeyData.optJSONArray("sip")?.optString(0).orEmpty()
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
        val lrc = decodeBase64Utf8(root.jsonStr("lyric"))
        val trans = decodeBase64Utf8(root.jsonStr("trans"))
        return if (lrc.isBlank() && trans.isBlank()) null else lrc to trans
    }

    private fun commentsTencent(id: String, page: Int, count: Int): Pair<List<CommentItem>, List<CommentItem>> {
        val html = runCatching { get("tencent", "https://y.qq.com/n/yqq/song/$id.html") }.getOrDefault("")
        val topId = QQ_DATA_ID_REGEX.find(html)?.groupValues?.getOrNull(1)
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

        val raw = postRaw("kugou", "http://media.store.kugou.com/v1/get_res_privilege", bodyJson)
        val goods = runCatching { JSONObject(raw) }.getOrNull()
            ?.optJSONArray("data")?.optJSONObject(0)
            ?.optJSONArray("relate_goods") ?: return ""

        var maxBr = 0
        var bestUrl = ""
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
        if (bestUrl.isNotEmpty()) return bestUrl

        // trackercdn 失效（如 errcode=20028）时回退 m.kugou.com playInfo 接口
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
        val lrc = decodeBase64Utf8(content)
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
        "tencent" -> mapOf(
            "Referer" to "http://y.qq.com",
            "Cookie" to DEFAULT_TENCENT_COOKIE,
            "User-Agent" to "QQ%E9%9F%B3%E4%B9%90/54409 CFNetwork/901.1 Darwin/17.6.0 (x86_64)",
            "Accept" to "*/*",
            "Accept-Language" to "zh-CN,zh;q=0.8,gl;q=0.6,zh-TW;q=0.4",
        )
        "kugou" -> mapOf(
            "User-Agent" to "IPhone-8990-searchSong",
            "UNI-UserAgent" to "iOS11.4-Phone8990-1009-0-WiFi",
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

    private fun upgradeHttps(url: String): String =
        if (url.startsWith("http://", ignoreCase = true)) "https://" + url.substring(7) else url

    private fun formatEpoch(ts: Long): String {
        if (ts <= 0L) return ""
        val millis = if (ts > 10_000_000_000L) ts else ts * 1000L
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))
    }
}
