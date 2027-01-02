package com.mkonline.player.data

import org.json.JSONArray
import org.json.JSONObject

/** 与 Web 端 js/ajax.js 中的音乐对象保持一致。 */
data class Song(
    val id: String,
    val name: String,
    val artist: String,
    val album: String,
    val source: String,
    val urlId: String,
    val picId: String,
    val lyricId: String,
    val pic: String = "",
    val url: String = "",
) {
    /** 全局唯一键，用于历史/收藏去重。 */
    val key: String get() = "$source:$id"

    /** 是否为本机音频文件（不参与远端服务端同步）。 */
    val isLocal: Boolean get() = source == "local"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("artist", artist); put("album", album)
        put("source", source); put("url_id", urlId); put("pic_id", picId)
        put("lyric_id", lyricId); put("pic", pic); put("url", url)
    }

    companion object {
        fun fromJson(o: JSONObject): Song = Song(
            id = o.jsonStr("id"),
            name = o.jsonStr("name"),
            artist = o.jsonStr("artist"),
            album = o.jsonStr("album"),
            source = o.jsonStr("source", "netease"),
            urlId = o.jsonStr("url_id"),
            picId = o.jsonStr("pic_id"),
            lyricId = o.jsonStr("lyric_id"),
            pic = o.jsonStr("pic"),
            url = o.jsonStr("url"),
        )

        /** 解析 search 接口（format=true）的单条结果，artist 为数组。 */
        fun fromSearchJson(o: JSONObject): Song = fromJson(o).let {
            it.copy(artist = o.optJSONArray("artist")?.let { arr ->
                buildString {
                    for (i in 0 until arr.length()) {
                        if (i > 0) append("/")
                        append(arr.optString(i))
                    }
                }
            } ?: it.artist)
        }
    }
}

/** 歌单元信息（详情加载前可能只知道 id）。 */
data class SheetMeta(
    val id: String,
    val name: String = "",
    val cover: String = "",
    val creatorName: String = "",
)

/** 歌单详情（types=playlist 返回 web 原生结构）。 */
data class Sheet(
    val id: String,
    val name: String,
    val cover: String,
    val creatorName: String,
    val creatorAvatar: String,
    val songs: List<Song>,
)

data class CommentItem(
    val id: String,
    val userName: String,
    val avatar: String,
    val time: String,
    val content: String,
)

/** 因失效被移除的收藏记录（对齐服务端 collections/removed.json）。 */
data class RemovedSong(
    val song: Song,
    val removedAt: Long = 0L,
) {
    fun toJson(): JSONObject = song.toJson().apply {
        put("removed_at", removedAt)
    }

    companion object {
        fun fromJson(o: JSONObject): RemovedSong = RemovedSong(
            song = Song.fromJson(o),
            removedAt = o.optLong("removed_at", 0L),
        )
    }
}

data class LyricLine(val timeMs: Long, val text: String)

/** 搜索音源选项（服务端模式下由 api.php?types=sources 下发，直连模式使用客户端内置列表）。 */
data class SourceOption(
    val id: String,
    val name: String,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name)

    companion object {
        fun fromJson(o: JSONObject): SourceOption? {
            val id = o.jsonStr("id").trim()
            val name = o.jsonStr("name").trim()
            return if (id.isNotEmpty() && name.isNotEmpty()) SourceOption(id, name) else null
        }
    }
}

/** org.json 的 optString 会把 JSON null 变成字符串 "null"，这里统一处理。 */
fun JSONObject.jsonStr(key: String, def: String = ""): String =
    if (isNull(key)) def else optString(key, def)

fun JSONArray.songList(mapper: (JSONObject) -> Song): List<Song> {
    val out = ArrayList<Song>(length())
    for (i in 0 until length()) {
        optJSONObject(i)?.let { out.add(mapper(it)) }
    }
    return out
}
