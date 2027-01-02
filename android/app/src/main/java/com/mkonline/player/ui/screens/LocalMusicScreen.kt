package com.mkonline.player.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.LibraryAdd
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.mkonline.player.AppContainer
import com.mkonline.player.data.Song
import com.mkonline.player.ui.components.EmptyHint
import com.mkonline.player.ui.components.LoadingBox
import com.mkonline.player.ui.components.SongRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private class PersistableOpenMultipleDocuments : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
}

private val AUDIO_MIME_TYPES = arrayOf("audio/*", "application/ogg")

/**
 * 本地音乐与本地歌词管理页（纯本机存储，不与远端服务端同步）：
 * - 支持系统文件选择器多选导入音频（免存储权限、持久授权）
 * - 支持 MediaStore 一键扫描手机内音频文件（含 App 下载目录）
 * - 支持为单首歌曲导入或清除本地 .lrc 歌词文件
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalMusicScreen(
    container: AppContainer,
    onBack: () -> Unit,
) {
    val localRepo = container.localMusic
    val pm = container.playerManager
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val list by container.prefs.localSongs.collectAsState()
    val current by pm.currentSong.collectAsState()

    var query by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var actionSong by remember { mutableStateOf<Song?>(null) }
    var lyricImportTarget by remember { mutableStateOf<Song?>(null) }

    // 1. 多选导入本地音频文件（SAF，无需存储权限，主动附带持久授权标志）
    val pickAudioLauncher = rememberLauncherForActivityResult(
        contract = PersistableOpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            try {
                val (added, skipped) = localRepo.importUris(uris)
                pm.toast(
                    if (added > 0) "已导入 $added 首本地歌曲" + if (skipped > 0) "（跳过 $skipped 首重复）" else ""
                    else if (skipped > 0) "所选 $skipped 首歌曲均已在列表中"
                    else "未能读取所选音频文件"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pm.toast(e.message ?: "导入失败")
            } finally {
                busy = false
            }
        }
    }

    // 2. 选择本地 .lrc / .txt 歌词文件绑定到指定歌曲
    val pickLyricLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val target = lyricImportTarget
        lyricImportTarget = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val (ok, msg) = localRepo.importLocalLyric(target, uri)
                pm.toast(msg)
                if (ok && pm.currentSong.value?.key == target.key) {
                    pm.reloadLyric()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pm.toast(e.message ?: "导入歌词失败")
            }
        }
    }

    fun doScanMediaStore() {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val (added, skipped) = localRepo.scanMediaStore()
                pm.toast(
                    when {
                        added > 0 -> "扫描完成：新增 $added 首本地歌曲" + if (skipped > 0) "（跳过 $skipped 首已有）" else ""
                        skipped > 0 -> "扫描完成：本机 $skipped 首歌曲均已在列表中"
                        else -> "未扫描到时长 ≥ 15 秒的本地音频"
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pm.toast(e.message ?: "扫描失败")
            } finally {
                busy = false
            }
        }
    }

    val audioPermission = if (Build.VERSION.SDK_INT >= 33) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            doScanMediaStore()
        } else {
            pm.toast("未授予音频读取权限，可使用“添加文件”直接导入")
        }
    }

    fun requestScan() {
        if (busy) return
        val granted = ContextCompat.checkSelfPermission(context, audioPermission) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            doScanMediaStore()
        } else {
            permissionLauncher.launch(audioPermission)
        }
    }

    fun fuzzyMatch(q: String, target: String): Boolean {
        val needle = q.lowercase().replace(" ", "")
        if (needle.isEmpty()) return true
        val hay = target.lowercase()
        var i = 0
        var j = 0
        while (i < needle.length && j < hay.length) {
            if (needle[i] == hay[j]) i++
            j++
        }
        return i == needle.length
    }

    val shown = if (query.isBlank()) list else list.filter {
        fuzzyMatch(query, it.name) || fuzzyMatch(query, it.artist) || fuzzyMatch(query, it.album)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("本地音乐 (${shown.size}/${list.size})")
                        Text(
                            "仅保存在本机，不同步到远端",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (shown.isNotEmpty()) {
                        IconButton(onClick = { pm.playAll(shown, 0) }) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "播放全部")
                        }
                    }
                    IconButton(
                        enabled = !busy,
                        onClick = { pickAudioLauncher.launch(AUDIO_MIME_TYPES) },
                    ) {
                        Icon(Icons.Default.LibraryAdd, contentDescription = "添加本地音频")
                    }
                    IconButton(
                        enabled = !busy,
                        onClick = ::requestScan,
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = "扫描手机音乐")
                    }
                    if (list.isNotEmpty()) {
                        IconButton(
                            enabled = !busy,
                            onClick = { confirmClear = true },
                        ) {
                            Icon(Icons.Default.DeleteSweep, contentDescription = "清空列表")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { pickAudioLauncher.launch(AUDIO_MIME_TYPES) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("添加音频文件")
                }
                OutlinedButton(
                    onClick = ::requestScan,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("扫描手机音乐")
                }
            }

            if (list.isNotEmpty()) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    placeholder = {
                        Text(
                            "搜索本地歌曲（歌名/歌手/专辑）",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                )
            }

            if (busy) {
                LoadingBox(true)
            }

            Box(Modifier.fillMaxSize()) {
                when {
                    list.isEmpty() && !busy -> EmptyHint("暂无本地音乐\n点上方「添加音频文件」或「扫描手机音乐」导入")
                    shown.isEmpty() && !busy -> EmptyHint("没有匹配 \"$query\" 的本地歌曲")
                    else -> LazyColumn(Modifier.fillMaxSize()) {
                        itemsIndexed(items = shown, key = { idx, s -> "${s.key}#$idx" }) { i, song ->
                            SongRow(
                                song = song,
                                playing = current?.key == song.key,
                                index = i,
                                onClick = { pm.playAll(shown, i) },
                                onLongClick = { actionSong = song },
                                trailing = {
                                    IconButton(
                                        enabled = !busy,
                                        onClick = {
                                            scope.launch {
                                                localRepo.removeLocalSong(song)
                                                pm.toast("已从列表移除（原文件未删除）")
                                            }
                                        },
                                    ) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = "从列表移除",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    actionSong?.let { target ->
        val hasCustomLrc = remember(target.key) { localRepo.hasLocalLyric(target) }
        AlertDialog(
            onDismissRequest = { actionSong = null },
            title = { Text(target.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    TextButton(onClick = {
                        pm.insertNext(target)
                        pm.toast("已加入下一首播放")
                        actionSong = null
                    }) { Text("下一首播放") }

                    TextButton(onClick = {
                        lyricImportTarget = target
                        actionSong = null
                        pickLyricLauncher.launch(arrayOf("text/*", "application/octet-stream", "*/*"))
                    }) { Text(if (hasCustomLrc) "替换本地歌词 (.lrc)" else "导入本地歌词 (.lrc)") }

                    if (hasCustomLrc) {
                        TextButton(onClick = {
                            actionSong = null
                            scope.launch {
                                localRepo.deleteLocalLyric(target)
                                pm.toast("已清除导入的本地歌词")
                                if (pm.currentSong.value?.key == target.key) {
                                    pm.reloadLyric()
                                }
                            }
                        }) { Text("清除本地歌词") }
                    }

                    TextButton(onClick = {
                        actionSong = null
                        scope.launch {
                            localRepo.removeLocalSong(target)
                            pm.toast("已从列表移除（原文件未删除）")
                        }
                    }) {
                        Text("从列表移除", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { actionSong = null }) { Text("取消") }
            },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空本地音乐列表") },
            text = { Text("确定清空当前列表中的 ${list.size} 首记录吗？仅移除清单，不会删除手机里的原音频文件。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    busy = true
                    scope.launch {
                        try {
                            localRepo.clearLocalSongs()
                            pm.toast("已清空本地音乐列表")
                        } finally {
                            busy = false
                        }
                    }
                }) {
                    Text("确定清空", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}
