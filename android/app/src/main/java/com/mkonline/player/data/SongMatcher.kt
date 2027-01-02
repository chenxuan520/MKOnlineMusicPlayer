package com.mkonline.player.data

import java.util.Locale

/**
 * 歌曲候选打分与音源展示工具（与 PHP ExtraSources.php / Web js/ajax.js 口径完全一致）：
 * - 强过滤 DJ / Remix / Live / 现场 / 变速 / 伴奏 / 3D环绕 / 搞笑片段（-100），除非搜索词本身包含该词
 * - 翻唱 / cover 仅轻扣（-10），有原唱优先原唱，无原唱时正常保留
 */
object SongMatcher {

    private val NORM_REGEX = Regex("""[\s\-_()（）【】\[\]《》'",，.。!！?？·~～|｜/\\]+""")
    private val DJ_WORD_REGEX = Regex("""(?<![a-z])dj(?![a-z])""", RegexOption.IGNORE_CASE)
    private val LIVE_WORD_REGEX = Regex("""(?<![a-z])live(?![a-z])""", RegexOption.IGNORE_CASE)
    private val KTV_WORD_REGEX = Regex("""(?<![a-z0-9])ktv(?![a-z0-9])""", RegexOption.IGNORE_CASE)
    private val EIGHT_D_WORD_REGEX = Regex("""(?<![a-z0-9])8d(?![a-z0-9])""", RegexOption.IGNORE_CASE)

    private val HEAVY_GROUPS = listOf(
        // DJ / 慢摇 / Remix 族
        listOf("dj", "慢摇", "串烧", "电音版", "蹦迪", "remix", "mashup", "土嗨", "广场舞", "舞曲"),
        // Live / 现场 族
        listOf("live", "现场", "演唱会", "音乐节", "巡演", "liveshow", "打歌"),
        // 变速 / 升调降调 族
        listOf(
            "变速", "加速", "降速", "减速", "升调", "降调",
            "0.8x", "0.85x", "0.9x", "1.1x", "1.2x", "1.25x", "1.5x",
            "speed up", "sped up", "slowed", "nightcore",
        ),
        // 伴奏 / 恶搞 / 片段 族
        listOf("伴奏", "ktv", "消音", "纯伴奏", "instrumental", "3d环绕", "8d", "环绕版", "搞笑版", "鬼畜", "恶搞", "铃声", "片段", "试听版", "高潮版"),
    )

    private val MILD_KEYWORDS = listOf("翻唱", "cover")

    private fun containsKeyword(text: String, kw: String): Boolean = when (kw) {
        "dj" -> DJ_WORD_REGEX.containsMatchIn(text)
        "live" -> LIVE_WORD_REGEX.containsMatchIn(text)
        "ktv" -> KTV_WORD_REGEX.containsMatchIn(text)
        "8d" -> EIGHT_D_WORD_REGEX.containsMatchIn(text)
        else -> text.contains(kw)
    }

    fun sourceDisplayName(source: String): String = when (source) {
        "all" -> "聚合"
        "netease" -> "网易云"
        "tencent" -> "QQ"
        "joox" -> "JOOX"
        "bilibili" -> "B站"
        "kugou" -> "酷狗"
        "kuwo" -> "酷我"
        "audius" -> "Audius"
        "gd_netease" -> "网易云·GD"
        "local" -> "本地"
        else -> source
    }

    fun normalize(text: String): String =
        NORM_REGEX.replace(text.trim().lowercase(Locale.US), "")

    fun scoreCandidate(
        song: Song,
        targetName: String,
        targetArtist: String = "",
        filterJunk: Boolean = true,
    ): Int {
        val haystack = "${song.name} ${song.album} ${song.artist}".lowercase(Locale.US)
        val queryLower = "$targetName $targetArtist".lowercase(Locale.US)
        var score = 0

        if (filterJunk) {
            for (group in HEAVY_GROUPS) {
                if (group.any { containsKeyword(queryLower, it) }) continue
                if (group.any { containsKeyword(haystack, it) }) {
                    score -= 100
                    break
                }
            }

            for (kw in MILD_KEYWORDS) {
                if (queryLower.contains(kw)) continue
                if (haystack.contains(kw)) {
                    score -= 10
                    break
                }
            }
        }

        val normTarget = normalize(targetName)
        val normName = normalize(song.name)
        if (normTarget.isNotEmpty() && normName.isNotEmpty()) {
            when {
                normName == normTarget -> score += 50
                normName.contains(normTarget) -> score += 25
            }
        }

        val normTargetArtist = normalize(targetArtist)
        val normArtist = normalize(song.artist)
        if (normTargetArtist.isNotEmpty() && normArtist.isNotEmpty()) {
            if (normArtist == normTargetArtist ||
                normArtist.contains(normTargetArtist) ||
                normTargetArtist.contains(normArtist)
            ) {
                score += 30
            }
        }

        if (song.album.isNotBlank() && !song.album.lowercase(Locale.US).contains("抖音")) {
            score += 10
        }
        return score
    }

    /** 命中 DJ / Live / 变速 / 伴奏 等强降权规则即为低质变体。 */
    fun isLowQualityVariant(score: Int): Boolean = score < 0

    fun pickBestCandidate(
        songs: List<Song>,
        targetName: String,
        targetArtist: String = "",
        filterJunk: Boolean = true,
    ): Pair<Song, Int>? {
        var best: Song? = null
        var bestScore = Int.MIN_VALUE
        for (s in songs) {
            if (s.id.isEmpty()) continue
            val sc = scoreCandidate(s, targetName, targetArtist, filterJunk)
            if (sc > bestScore) {
                bestScore = sc
                best = s
            }
        }
        return best?.let { it to bestScore }
    }

    fun rankCandidates(
        songs: List<Song>,
        targetName: String,
        targetArtist: String = "",
        filterJunk: Boolean = true,
    ): List<Song> = songs.withIndex()
        .sortedWith(
            compareByDescending<IndexedValue<Song>> { scoreCandidate(it.value, targetName, targetArtist, filterJunk) }
                .thenBy { it.index }
        )
        .map { it.value }
}
