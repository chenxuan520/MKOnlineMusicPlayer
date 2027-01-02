package com.mkonline.player.util

import android.Manifest
import android.app.DownloadManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import com.mkonline.player.data.Api
import com.mkonline.player.data.DirectMeting
import com.mkonline.player.data.Song
import kotlinx.coroutines.CancellationException

/** 歌曲下载：服务端模式经 api.php 中转缓存，直连模式直下 CDN 地址，再用系统下载器落到公共音乐目录。 */
object Downloads {

    private fun sanitize(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_").trim().ifEmpty { "song" }

    /** 按 Unicode 码点安全限制在 maxBytes UTF-8 字节内，避免截断多字节字符或 Emoji 代理对。 */
    private fun clampUtf8Bytes(input: String, maxBytes: Int): String {
        if (input.toByteArray(Charsets.UTF_8).size <= maxBytes) return input
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            val piece = input.substring(i, i + charCount)
            val pieceLen = piece.toByteArray(Charsets.UTF_8).size
            if (used + pieceLen > maxBytes) break
            sb.append(piece)
            used += pieceLen
            i += charCount
        }
        return sb.toString().trim().ifEmpty { "song" }
    }

    /** @return 用于 Toast 的提示文案。 */
    suspend fun start(context: Context, api: Api, song: Song): String {
        if (song.isLocal) return "该歌曲已是本地文件，无需下载"
        val stream = api.resolvePlayableStream(song)
            ?: return "无法获取播放地址，下载失败"
        val remote = try {
            api.download(song, stream.url, stream.resolvedSource)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return e.message ?: "下载失败"
        }
        val dm = context.getSystemService(DownloadManager::class.java)
            ?: return "系统下载服务不可用"
        val isM4a = stream.resolvedSource == "bilibili" || remote.contains(".m4a", ignoreCase = true)
        val ext = if (isM4a) "m4a" else "mp3"
        val mime = if (isM4a) "audio/mp4" else "audio/mpeg"
        val baseName = clampUtf8Bytes("${sanitize(song.name)} - ${sanitize(song.artist)}", 180)
        val fileName = "$baseName.$ext"

        // 仅直下上游 CDN 时透传 CDN 请求头（避免把 B 站 Referer 发往用户自建服务端）
        val forwardHeaders = if (remote == stream.url || DirectMeting.isBilibiliCdnUrl(remote)) {
            stream.headers
        } else {
            emptyMap()
        }

        fun buildRequest(): DownloadManager.Request = DownloadManager.Request(Uri.parse(remote))
            .apply {
                if (!forwardHeaders.containsKey("User-Agent")) {
                    addRequestHeader(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36",
                    )
                }
                forwardHeaders.forEach { (k, v) -> addRequestHeader(k, v) }
            }
            .setTitle("${song.name} - ${song.artist}")
            .setDescription(remote)
            .setMimeType(mime)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)

        fun enqueueAppExternal(): String {
            val req = buildRequest()
                .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_MUSIC, fileName)
            dm.enqueue(req)
            return "已开始下载到 应用专属 Music/$fileName"
        }

        return try {
            val canWritePublic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED

            if (!canWritePublic) {
                enqueueAppExternal()
            } else {
                try {
                    val req = buildRequest()
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_MUSIC, fileName)
                    dm.enqueue(req)
                    "已开始下载到 Music/$fileName"
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                        (e is SecurityException || e is IllegalStateException)
                    ) {
                        enqueueAppExternal()
                    } else {
                        throw e
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "下载启动失败：${e.message ?: "未知错误"}"
        }
    }
}
