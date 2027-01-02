package com.mkonline.player.data

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale

/**
 * 本地音乐与本地歌词（.lrc）管理仓库：
 * - 全部保存在本机（SharedPreferences + app filesDir），绝不同步到远端服务端
 * - 支持 SAF 多选文件导入（免权限、持久授权）与 MediaStore 批量扫描
 * - 自动解析音频标签（歌名/歌手/专辑）与内嵌封面，并支持为任意歌曲导入/读取本地 .lrc 歌词
 */
class LocalMusicRepo(
    private val context: Context,
    private val prefs: Prefs,
) {
    private val coversDir: File by lazy {
        File(context.filesDir, "local_covers").apply { mkdirs() }
    }
    private val lyricsDir: File by lazy {
        File(context.filesDir, "local_lyrics").apply { mkdirs() }
    }

    companion object {
        private const val MAX_LYRIC_BYTES = 2 * 1024 * 1024
        private const val MAX_COVER_PX = 300
        private const val MIN_SCAN_DURATION_MS = 15_000L
        private val EXT_REGEX = Regex("""\.[^.]+$""")
        private val FILENAME_SEP_REGEX = Regex("""\s+[-–—]\s+""")

        /** 生成短而稳定的十六进制哈希，用作本地曲目 ID 或歌词文件名。 */
        internal fun stableId(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return buildString(24) {
                for (i in 0 until 12) append("%02x".format(Locale.US, digest[i].toInt() and 0xFF))
            }
        }

        /**
         * 从文件名拆分 (歌名, 歌手)：
         * 例："周杰伦 - 晴天.mp3" -> ("晴天", "周杰伦")；无分隔符时返回 (去扩展名, "")。
         */
        internal fun parseDisplayName(displayName: String): Pair<String, String> {
            val stem = EXT_REGEX.replace(displayName.trim(), "").trim()
            if (stem.isEmpty()) return "未知歌曲" to ""
            val parts = FILENAME_SEP_REGEX.split(stem, limit = 2).map { it.trim() }.filter { it.isNotEmpty() }
            return if (parts.size == 2) {
                parts[1] to parts[0]
            } else {
                stem to ""
            }
        }

        /**
         * 智能解码本地 .lrc / .txt 字节流：
         * 1. 识别 UTF-8 / UTF-16LE / UTF-16BE BOM；
         * 2. 严格校验 UTF-8；
         * 3. 非 UTF-8 时回退 GB18030（兼容 Windows 常见的 GBK 编码中文歌词文件）。
         */
        internal fun decodeLyricBytes(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
                return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            }
            if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            }
            if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            }
            val utf8Ok = runCatching {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            }.getOrNull()
            if (utf8Ok != null) return utf8Ok

            val gb = runCatching { Charset.forName("GB18030") }.getOrNull()
                ?: runCatching { Charset.forName("GBK") }.getOrNull()
            return if (gb != null) String(bytes, gb) else String(bytes, Charsets.UTF_8)
        }
    }

    // ---------- 导入本地音频（SAF 多选，免存储权限） ----------

    suspend fun importUris(uris: List<Uri>): Pair<Int, Int> = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext 0 to 0
        val resolver = context.contentResolver
        val existingUrls = prefs.loadLocalSongs().mapNotNullTo(HashSet()) { it.url.takeIf { u -> u.isNotEmpty() } }
        val imported = ArrayList<Song>(uris.size)
        var skipped = 0
        for (uri in uris) {
            coroutineContext.ensureActive()
            val uriStr = uri.toString()
            if (uriStr.isBlank()) continue
            if (uriStr in existingUrls) {
                skipped++
                continue
            }
            runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val song = extractSongFromUri(uri) ?: continue
            existingUrls.add(uriStr)
            imported.add(song)
        }
        val (added, dupDuringMerge) = prefs.mergeLocalSongs(imported)
        added to (skipped + dupDuringMerge)
    }

    private fun extractSongFromUri(uri: Uri): Song? {
        val uriStr = uri.toString()
        if (uriStr.isBlank()) return null
        val id = stableId(uriStr)
        val displayName = queryDisplayName(uri).orEmpty()
        val (fallbackTitle, fallbackArtist) = parseDisplayName(displayName)

        var title = ""
        var artist = ""
        var album = ""
        var coverUri = ""

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty().trim()
            artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty().trim()
            album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty().trim()
            val artBytes = retriever.embeddedPicture
            if (artBytes != null && artBytes.isNotEmpty()) {
                coverUri = saveCoverThumbnail(id, artBytes)
            }
        } catch (_: Exception) {
            // 部分特殊音频格式可能无法读取 ID3，回退到文件名
        } finally {
            runCatching { retriever.release() }
        }

        val finalName = title.ifBlank { fallbackTitle }
        val finalArtist = artist.ifBlank { fallbackArtist }.ifBlank { "本地音乐" }
        val finalAlbum = album.ifBlank { "本地歌曲" }

        return Song(
            id = id,
            name = finalName,
            artist = finalArtist,
            album = finalAlbum,
            source = "local",
            urlId = id,
            picId = "",
            lyricId = id,
            pic = coverUri,
            url = uriStr,
        )
    }

    private fun queryDisplayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
    }

    // ---------- 一键扫描本机音乐（MediaStore） ----------

    suspend fun scanMediaStore(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DURATION,
        )
        val selection = "${MediaStore.Audio.Media.DURATION} >= ? AND " +
            "COALESCE(${MediaStore.Audio.Media.IS_RINGTONE}, 0) = 0 AND " +
            "COALESCE(${MediaStore.Audio.Media.IS_NOTIFICATION}, 0) = 0 AND " +
            "COALESCE(${MediaStore.Audio.Media.IS_ALARM}, 0) = 0"
        val selectionArgs = arrayOf(MIN_SCAN_DURATION_MS.toString())
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        val scanned = ArrayList<Song>()
        resolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sortOrder,
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)

            while (c.moveToNext()) {
                val mediaId = c.getLong(idCol)
                val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, mediaId)
                val uriStr = uri.toString()
                val rawTitle = c.getString(titleCol).orEmpty().trim()
                val rawArtist = c.getString(artistCol).orEmpty().trim()
                val rawAlbum = c.getString(albumCol).orEmpty().trim()
                val displayName = c.getString(nameCol).orEmpty()
                val (parsedTitle, parsedArtist) = parseDisplayName(displayName)

                val cleanArtist = if (rawArtist.equals("<unknown>", ignoreCase = true)) "" else rawArtist
                val cleanAlbum = if (rawAlbum.equals("<unknown>", ignoreCase = true)) "" else rawAlbum
                val finalTitle = rawTitle.ifBlank { parsedTitle }
                val finalArtist = cleanArtist.ifBlank { parsedArtist }.ifBlank { "本地音乐" }
                val finalAlbum = cleanAlbum.ifBlank { "本地歌曲" }
                val sid = stableId(uriStr)
                val cachedCover = File(coversDir, "$sid.jpg").takeIf { it.exists() }?.let { Uri.fromFile(it).toString() }.orEmpty()

                scanned.add(
                    Song(
                        id = sid,
                        name = finalTitle,
                        artist = finalArtist,
                        album = finalAlbum,
                        source = "local",
                        urlId = sid,
                        picId = "",
                        lyricId = sid,
                        pic = cachedCover,
                        url = uriStr,
                    )
                )
            }
        }
        prefs.mergeLocalSongs(scanned)
    }

    /** 按需为本地曲目提取内嵌封面并写入本机缓存（MediaStore 扫描曲目首次播放时懒提取）。 */
    fun extractAndCacheCoverBlocking(song: Song): String {
        if (!song.isLocal || song.url.isBlank()) return ""
        val existing = File(coversDir, "${song.id}.jpg")
        if (existing.exists() && existing.length() > 0L) {
            return Uri.fromFile(existing).toString()
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, Uri.parse(song.url))
            val bytes = retriever.embeddedPicture ?: return ""
            if (bytes.isEmpty()) return ""
            val uri = saveCoverThumbnail(song.id, bytes)
            if (uri.isNotEmpty()) {
                prefs.updateLocalSongPic(song.id, uri)
            }
            uri
        } catch (_: Exception) {
            ""
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun saveCoverThumbnail(songId: String, rawBytes: ByteArray): String {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
            var sample = 1
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxDim > MAX_COVER_PX) {
                while (maxDim / (sample * 2) >= MAX_COVER_PX) sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts) ?: return ""
            try {
                val outFile = File(coversDir, "$songId.jpg")
                val tmpFile = File(coversDir, "$songId.jpg.tmp.${System.nanoTime()}")
                FileOutputStream(tmpFile).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, fos)
                }
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
                Uri.fromFile(outFile).toString()
            } finally {
                bmp.recycle()
            }
        }.getOrDefault("")
    }

    fun isUriAccessible(uriStr: String): Boolean {
        if (uriStr.isBlank()) return false
        return runCatching {
            val uri = Uri.parse(uriStr)
            if (uri.scheme == "file") {
                val path = uri.path ?: return false
                File(path).let { it.exists() && it.canRead() }
            } else {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }
        }.getOrDefault(false)
    }

    // ---------- 本地歌词（.lrc / .txt，支持任意本地或在线歌曲绑定） ----------

    private fun lyricFileFor(song: Song): File = File(lyricsDir, "${stableId(song.key)}.lrc")

    fun hasLocalLyric(song: Song): Boolean = lyricFileFor(song).let { it.exists() && it.length() > 0L }

    suspend fun importLocalLyric(song: Song, uri: Uri): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val bytes = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_LYRIC_BYTES) return@use null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }.getOrNull() ?: return@withContext false to "歌词文件读取失败或超过 2MB 限制"

        val decoded = decodeLyricBytes(bytes)
        if (decoded.contains('\u0000')) {
            return@withContext false to "所选文件不是有效的文本歌词"
        }
        val text = DirectMeting.cleanLyricText(decoded)
        if (text.isBlank()) return@withContext false to "歌词文件内容为空"

        val ok = runCatching {
            val target = lyricFileFor(song)
            val tmp = File(lyricsDir, "${target.name}.tmp.${System.nanoTime()}")
            try {
                tmp.writeText(text, Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                true
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
        }.getOrDefault(false)
        if (ok) true to "已导入本地歌词" else false to "保存本地歌词失败"
    }

    fun loadLocalLyricBlocking(song: Song): String? {
        val f = lyricFileFor(song)
        if (f.exists() && f.length() > 0L) {
            val txt = runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
            if (!txt.isNullOrBlank()) return txt
        }
        // 对于 file:// 本地音频，自动探测同目录同名 .lrc 文件
        if (song.isLocal && song.url.startsWith("file://", ignoreCase = true)) {
            val audioPath = runCatching { Uri.parse(song.url).path }.getOrNull()
            if (!audioPath.isNullOrBlank()) {
                val sidecar = File(EXT_REGEX.replace(audioPath, ".lrc"))
                if (sidecar.exists() && sidecar.canRead() && sidecar.length() in 1..MAX_LYRIC_BYTES) {
                    val raw = runCatching { decodeLyricBytes(sidecar.readBytes()) }.getOrNull()
                    if (!raw.isNullOrBlank()) return DirectMeting.cleanLyricText(raw)
                }
            }
        }
        return null
    }

    suspend fun deleteLocalLyric(song: Song): Boolean = withContext(Dispatchers.IO) {
        runCatching { lyricFileFor(song).delete() }.getOrDefault(false)
    }

    // ---------- 列表移除（仅移出本机清单与缓存，绝不删除手机原音频文件） ----------

    suspend fun removeLocalSong(song: Song): Boolean = withContext(Dispatchers.IO) {
        val removed = prefs.removeLocalSong(song)
        if (removed) {
            runCatching { File(coversDir, "${song.id}.jpg").delete() }
            runCatching { lyricFileFor(song).delete() }
        }
        removed
    }

    suspend fun clearLocalSongs() = withContext(Dispatchers.IO) {
        val existing = prefs.loadLocalSongs()
        prefs.clearLocalSongs()
        existing.forEach { song ->
            runCatching { File(coversDir, "${song.id}.jpg").delete() }
            runCatching { lyricFileFor(song).delete() }
        }
    }
}
