package com.mkonline.player.data

import kotlin.math.abs

data class LyricParseResult(
    val lines: List<LyricLine>,
    val isSynced: Boolean,
)

/**
 * 解析 LRC 歌词：
 * - 支持 [mm:ss] / [mm:ss.xx] / [mm:ss.xxx] / [mmm:ss.xx]，一行多时间戳
 * - 自动去除 UTF-8 BOM 与 CRLF，保留同时间戳多行（如双语/合唱）
 * - 翻译歌词按 ±50ms 容差匹配原文；原文为空时回退显示翻译歌词
 * - 无时间轴的纯文本歌词自动按行拆分并返回 isSynced = false，不再丢弃
 */
object LrcParser {

    private val tagRegex = Regex("""\[(ti|ar|al|by|offset|re|ve|length|id|hash|sign|qq|total):[^\]]*]""", RegexOption.IGNORE_CASE)
    private val timeRegex = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d+))?]""")

    fun parse(lrc: String?, tlyric: String? = null): List<LyricLine> =
        parseResult(lrc, tlyric).lines

    fun parseResult(lrc: String?, tlyric: String? = null): LyricParseResult {
        val cleanLrc = normalizeRaw(lrc)
        val cleanTlyric = normalizeRaw(tlyric)

        val merged = LinkedHashMap<Long, MutableList<String>>()
        parseInto(cleanLrc, merged)

        if (merged.isEmpty() && cleanTlyric.isNotEmpty()) {
            // 原文无时间戳时，尝试直接解析翻译歌词
            parseInto(cleanTlyric, merged)
        } else if (merged.isNotEmpty() && cleanTlyric.isNotEmpty()) {
            val trans = LinkedHashMap<Long, MutableList<String>>()
            parseInto(cleanTlyric, trans)
            if (trans.isNotEmpty()) {
                val keys = merged.keys.toList()
                trans.forEach { (t, texts) ->
                    val joinedTrans = texts.joinToString(" / ")
                    if (joinedTrans.isBlank()) return@forEach
                    val exact = merged[t]
                    if (exact != null) {
                        val lastIdx = exact.lastIndex
                        exact[lastIdx] = "${exact[lastIdx]}\n$joinedTrans"
                    } else {
                        val nearest = keys.minByOrNull { abs(it - t) }
                        if (nearest != null && abs(nearest - t) <= 50L) {
                            val list = merged[nearest]
                            if (list != null && list.isNotEmpty()) {
                                val lastIdx = list.lastIndex
                                list[lastIdx] = "${list[lastIdx]}\n$joinedTrans"
                            }
                        }
                    }
                }
            }
        }

        if (merged.isNotEmpty()) {
            val lines = merged.entries
                .sortedBy { it.key }
                .mapNotNull { (t, texts) ->
                    val joined = texts.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
                    if (joined.isEmpty()) null else LyricLine(t, joined)
                }
            if (lines.isNotEmpty()) {
                return LyricParseResult(lines = lines, isSynced = true)
            }
        }

        // 兜底：纯文本无时间轴歌词（若原文仅含元信息标签则顺延检查译文）
        val plainLines = extractPlainLines(cleanLrc).ifEmpty { extractPlainLines(cleanTlyric) }
        if (plainLines.isNotEmpty()) {
            return LyricParseResult(lines = plainLines, isSynced = false)
        }

        return LyricParseResult(lines = emptyList(), isSynced = false)
    }

    private fun extractPlainLines(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        return raw.lineSequence()
            .map { line -> timeRegex.replace(tagRegex.replace(line, ""), "").trim() }
            .filter { it.isNotEmpty() }
            .map { LyricLine(-1L, it) }
            .toList()
    }

    private fun normalizeRaw(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
    }

    private fun parseInto(lrc: String, out: MutableMap<Long, MutableList<String>>) {
        if (lrc.isBlank()) return
        lrc.lineSequence().forEach { raw ->
            val line = tagRegex.replace(raw, "")
            val stamps = timeRegex.findAll(line).toList()
            if (stamps.isEmpty()) return@forEach
            val text = timeRegex.replace(line, "").trim()
            if (text.isEmpty()) return@forEach
            stamps.forEach { m ->
                val min = m.groupValues[1].toLongOrNull() ?: return@forEach
                val sec = m.groupValues[2].toLongOrNull() ?: return@forEach
                val msPart = m.groupValues[3]
                val ms = when {
                    msPart.isEmpty() -> 0L
                    msPart.length == 1 -> (msPart.toLongOrNull() ?: 0L) * 100L
                    msPart.length == 2 -> (msPart.toLongOrNull() ?: 0L) * 10L
                    else -> msPart.substring(0, 3).toLongOrNull() ?: 0L
                }
                val t = (min * 60L + sec) * 1000L + ms
                val bucket = out.getOrPut(t) { ArrayList(2) }
                if (bucket.none { it == text }) {
                    bucket.add(text)
                }
            }
        }
    }
}
