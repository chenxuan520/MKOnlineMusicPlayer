package com.mkonline.player.util

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import com.mkonline.player.data.Api
import com.mkonline.player.data.Song

/** 歌曲下载：服务端模式经 api.php 中转缓存，直连模式直下 CDN 地址，再用系统下载器落到公共音乐目录。 */
object Downloads {

    private fun sanitize(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().ifEmpty { "song" }

    /** @return 用于 Toast 的提示文案。 */
    suspend fun start(context: Context, api: Api, song: Song): String {
        val stream = api.resolvePlayableStream(song)
            ?: return "无法获取播放地址，下载失败"
        val remote = try {
            api.download(song, stream.url, stream.resolvedSource)
        } catch (e: Exception) {
            return e.message ?: "下载失败"
        }
        val dm = context.getSystemService(DownloadManager::class.java)
            ?: return "系统下载服务不可用"
        val isM4a = stream.resolvedSource == "bilibili" || remote.contains(".m4a", ignoreCase = true)
        val ext = if (isM4a) "m4a" else "mp3"
        val mime = if (isM4a) "audio/mp4" else "audio/mpeg"
        val fileName = "${sanitize(song.name)} - ${sanitize(song.artist)}.$ext"
        val req = DownloadManager.Request(Uri.parse(remote))
            .apply {
                if (!stream.headers.containsKey("User-Agent")) {
                    addRequestHeader(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36",
                    )
                }
                stream.headers.forEach { (k, v) -> addRequestHeader(k, v) }
            }
            .setTitle("${song.name} - ${song.artist}")
            .setDescription(remote)
            .setMimeType(mime)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_MUSIC, fileName)
        dm.enqueue(req)
        return "已开始下载到 Music/$fileName"
    }
}
