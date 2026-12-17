package com.mkonline.player.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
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
import com.mkonline.player.AppContainer
import com.mkonline.player.data.AppMode
import com.mkonline.player.data.RemovedSong
import com.mkonline.player.data.Song
import com.mkonline.player.ui.components.EmptyHint
import com.mkonline.player.ui.components.LoadingBox
import com.mkonline.player.ui.components.SongActionDialog
import com.mkonline.player.ui.components.SongRow
import com.mkonline.player.ui.components.rememberSongActions
import com.mkonline.player.util.Downloads
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ============================ 收藏 ============================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CollectionsScreen(container: AppContainer, onOpenComments: (Song) -> Unit) {
    val api = container.api
    val pm = container.playerManager
    val settings by container.prefs.settings.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val list = remember { mutableStateListOf<Song>() }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var showRemovedDialog by remember { mutableStateOf(false) }
    val current by pm.currentSong.collectAsState()
    val (actionSong, setActionSong) = rememberSongActions()

    // fzf 风格模糊匹配（子序列匹配，忽略大小写和空格）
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

    var refreshJob by remember { mutableStateOf<Job?>(null) }
    var detectJob by remember { mutableStateOf<Job?>(null) }
    var detecting by remember { mutableStateOf(false) }
    var removingDead by remember { mutableStateOf(false) }
    var deletingKey by remember { mutableStateOf<String?>(null) }
    var detectText by remember { mutableStateOf("") }
    var deadKeys by remember { mutableStateOf<Set<String>>(emptySet()) }

    fun refresh() {
        detectJob?.cancel()
        refreshJob?.cancel()
        refreshing = true
        loading = true
        error = null
        lateinit var currentJob: Job
        currentJob = scope.launch {
            try {
                val data = api.collectionsList()
                list.clear()
                list.addAll(data)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                error = e.message ?: "加载收藏失败"
            } finally {
                if (refreshJob == currentJob) {
                    loading = false
                    refreshing = false
                }
            }
        }
        refreshJob = currentJob
    }

    // ---------- 检测收藏有效性（对齐 Web 端 checkMusicUrl） ----------

    // 首次进入或切换运行模式时重新加载对应模式的收藏
    LaunchedEffect(settings.appMode) {
        deadKeys = emptySet()
        refresh()
    }

    /** 并发探测真实可播放性（新鲜解析 + Range GET 验证 CDN，单首含 3 次重试，限 4 路并发）。 */
    fun detect() {
        if (detecting || list.isEmpty()) return
        detectJob?.cancel()
        detecting = true
        deadKeys = emptySet()
        detectJob = scope.launch {
            try {
                val songs = list.toList()
                // 状态写回都在 Main 调度器上（probePlayable 内部才切 IO），普通 list/计数即可
                val dead = mutableListOf<Song>()
                val done = java.util.concurrent.atomic.AtomicInteger(0)
                val sem = kotlinx.coroutines.sync.Semaphore(4)
                kotlinx.coroutines.coroutineScope {
                    songs.map { song ->
                        async {
                            sem.withPermit {
                                var ok = false
                                repeat(3) { attempt ->
                                    if (!ok) {
                                        ok = runCatching { api.probePlayable(song) }.getOrDefault(false)
                                        if (!ok && attempt < 2) {
                                            kotlinx.coroutines.delay(if (attempt == 0) 500L else 1000L)
                                        }
                                    }
                                }
                                if (!ok) {
                                    dead.add(song)
                                    deadKeys = deadKeys + song.key
                                }
                                detectText = "检测中 ${done.incrementAndGet()}/${songs.size}"
                            }
                        }
                    }.forEach { it.await() }
                }
                pm.toast(if (dead.isEmpty()) "全部可播放" else "发现 ${dead.size} 首失效歌曲")
            } finally {
                detecting = false
                detectText = ""
            }
        }
    }

    /** 批量删除失效歌曲（串行执行并写入失效清除记录，对齐 Web 端 reason=failed）。 */
    fun removeDead() {
        if (removingDead || deletingKey != null || deadKeys.isEmpty()) return
        removingDead = true
        scope.launch {
            try {
                val dead = list.filter { it.key in deadKeys }
                val removed = HashSet<String>()
                var failed = 0
                for (song in dead) {
                    val ok = try {
                        api.collectionRemove(song, reason = "failed").first
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        false
                    }
                    if (ok) removed.add(song.key) else failed++
                }
                if (removed.isNotEmpty()) {
                    list.removeAll { it.key in removed }
                    deadKeys = deadKeys - removed
                    pm.refreshFavorite()
                }
                val msg = if (failed == 0) {
                    "已移除 ${removed.size} 首失效歌曲（可在清除记录中恢复）"
                } else {
                    "已移除 ${removed.size} 首，${failed} 首移除失败"
                }
                pm.toast(msg)
            } finally {
                removingDead = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("我的收藏 (${shown.size}/${list.size})")
                        val subtitle = when {
                            detectText.isNotEmpty() -> detectText
                            settings.appMode == AppMode.DIRECT -> "直连模式 · 本机收藏"
                            else -> ""
                        }
                        if (subtitle.isNotEmpty()) {
                            Text(
                                subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    if (deadKeys.isNotEmpty()) {
                        TextButton(onClick = ::removeDead, enabled = !removingDead) {
                            Text(
                                if (removingDead) "删除中…" else "删失效 ${deadKeys.size}",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    IconButton(onClick = { showRemovedDialog = true }) {
                        Icon(Icons.Default.RestoreFromTrash, contentDescription = "失效清除记录")
                    }
                    IconButton(onClick = ::detect, enabled = !detecting) {
                        Icon(Icons.Default.Checklist, contentDescription = "检测收藏")
                    }
                    IconButton(onClick = ::refresh) { Icon(Icons.Default.Refresh, contentDescription = "刷新") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            // 搜索框：过滤收藏列表
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                placeholder = { Text("搜索收藏（歌名/歌手/专辑，支持模糊匹配）") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
            )
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = ::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when {
                    loading && list.isEmpty() -> LoadingBox(true)
                    error != null -> EmptyHint(error!!)
                    list.isEmpty() -> EmptyHint("还没有收藏任何歌曲")
                    shown.isEmpty() -> EmptyHint("没有匹配 \"$query\" 的收藏")
                    else -> LazyColumn(Modifier.fillMaxSize()) {
                        itemsIndexed(items = shown, key = { _, s -> s.key }) { i, song ->
                            SongRow(
                                song = song,
                                playing = current?.key == song.key,
                                index = i,
                                onClick = { pm.playAll(shown, i) },
                                onLongClick = { setActionSong(song) },
                                trailing = {
                                    IconButton(
                                        enabled = !removingDead && deletingKey == null,
                                        onClick = {
                                            if (removingDead || deletingKey != null) return@IconButton
                                            deletingKey = song.key
                                            scope.launch {
                                                try {
                                                    val isDead = song.key in deadKeys
                                                    val (ok, msg) = api.collectionRemove(
                                                        song,
                                                        reason = if (isDead) "failed" else "",
                                                    )
                                                    if (ok) {
                                                        list.removeAll { it.key == song.key }
                                                        if (isDead) deadKeys = deadKeys - song.key
                                                        pm.refreshFavorite()
                                                    }
                                                    pm.toast(msg)
                                                } catch (e: Exception) {
                                                    if (e is CancellationException) throw e
                                                    pm.toast(e.message ?: "取消收藏失败")
                                                } finally {
                                                    deletingKey = null
                                                }
                                            }
                                        },
                                    ) {
                                        // 检测出的失效歌曲删除键标红
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = "取消收藏",
                                            tint = if (song.key in deadKeys) MaterialTheme.colorScheme.error
                                                   else MaterialTheme.colorScheme.onSurfaceVariant,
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

    if (showRemovedDialog) {
        RemovedRecordsDialog(
            container = container,
            onDismiss = { showRemovedDialog = false },
            onRestored = {
                refresh()
                pm.refreshFavorite()
            },
        )
    }

    SongActionDialog(
        song = actionSong,
        onDismiss = { setActionSong(null) },
        onPlayNext = { pm.insertNext(it); pm.toast("已加入下一首播放") },
        onComments = onOpenComments,
        onDownload = { s ->
            scope.launch { pm.toast(Downloads.start(context, container.api, s)) }
        },
    )
}

/**
 * 失效清除记录弹窗（对齐 Web 端 collections/removed.json UI）：
 * 支持查看、恢复到收藏、删除单条、一键清空；所有写操作共用 busy 守卫防止并发写覆盖。
 */
@Composable
private fun RemovedRecordsDialog(
    container: AppContainer,
    onDismiss: () -> Unit,
    onRestored: () -> Unit,
) {
    val api = container.api
    val pm = container.playerManager
    val scope = rememberCoroutineScope()

    val records = remember { mutableStateListOf<RemovedSong>() }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }

    fun loadRecords() {
        loading = true
        error = null
        scope.launch {
            try {
                val data = api.removedList()
                records.clear()
                records.addAll(data)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                error = e.message ?: "加载清除记录失败"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) { loadRecords() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "失效清除记录 (${records.size})",
                    style = MaterialTheme.typography.titleMedium,
                )
                if (records.isNotEmpty()) {
                    TextButton(
                        onClick = { confirmClear = true },
                        enabled = !busy,
                    ) {
                        Text("清空", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        text = {
            Box(Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 380.dp)) {
                when {
                    loading -> LoadingBox(true)
                    error != null -> EmptyHint(error!!)
                    records.isEmpty() -> EmptyHint("暂无失效清除记录")
                    else -> LazyColumn(Modifier.fillMaxWidth()) {
                        itemsIndexed(items = records, key = { _, r -> r.song.key }) { i, item ->
                            val song = item.song
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        song.name,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    val sub = buildString {
                                        if (song.artist.isNotEmpty()) append(song.artist)
                                        if (item.removedAt > 0L) {
                                            if (isNotEmpty()) append(" · ")
                                            append(formatRemovedTime(item.removedAt))
                                        }
                                    }
                                    if (sub.isNotEmpty()) {
                                        Text(
                                            sub,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        if (busy) return@TextButton
                                        busy = true
                                        scope.launch {
                                            try {
                                                val (ok, msg) = api.removedRestore(song)
                                                if (ok) {
                                                    records.removeAll { it.song.key == song.key }
                                                    onRestored()
                                                }
                                                pm.toast(msg.ifEmpty { if (ok) "已恢复到收藏" else "恢复失败" })
                                            } catch (e: Exception) {
                                                if (e is CancellationException) throw e
                                                pm.toast(e.message ?: "恢复失败")
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                    enabled = !busy,
                                ) { Text("恢复") }
                                IconButton(
                                    onClick = {
                                        if (busy) return@IconButton
                                        busy = true
                                        scope.launch {
                                            try {
                                                val (ok, msg) = api.removedRemove(song)
                                                if (ok) records.removeAll { it.song.key == song.key }
                                                pm.toast(msg.ifEmpty { if (ok) "记录已删除" else "删除失败" })
                                            } catch (e: Exception) {
                                                if (e is CancellationException) throw e
                                                pm.toast(e.message ?: "删除失败")
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                    enabled = !busy,
                                ) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "删除记录",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (i < records.lastIndex) HorizontalDivider()
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空清除记录") },
            text = { Text("确定清空全部失效清除记录吗？不会影响当前收藏列表。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (busy) return@TextButton
                        busy = true
                        confirmClear = false
                        scope.launch {
                            try {
                                val (ok, msg) = api.removedClear()
                                if (ok) records.clear()
                                pm.toast(msg.ifEmpty { if (ok) "清除记录已清空" else "清空失败" })
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                pm.toast(e.message ?: "清空失败")
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                ) { Text("确定清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}

private fun formatRemovedTime(epochSec: Long): String {
    val millis = if (epochSec > 10_000_000_000L) epochSec else epochSec * 1000L
    return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))
}

// ============================ 历史 ============================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(container: AppContainer, onOpenComments: (Song) -> Unit) {
    val pm = container.playerManager
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val list = remember { mutableStateListOf<Song>() }
    var loaded by remember { mutableStateOf(false) }
    val current by pm.currentSong.collectAsState()
    val (actionSong, setActionSong) = rememberSongActions()

    LaunchedEffect(Unit) {
        list.clear()
        list.addAll(container.prefs.loadHistory())
        loaded = true
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("播放历史 (${list.size})") },
                actions = {
                    if (list.isNotEmpty()) {
                        IconButton(onClick = {
                            container.prefs.clearHistory()
                            list.clear()
                            pm.toast("已清空历史")
                        }) { Icon(Icons.Default.DeleteSweep, contentDescription = "清空") }
                    }
                },
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (!loaded) {
                LoadingBox(true)
            } else if (list.isEmpty()) {
                EmptyHint("暂无播放历史")
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(list.size) { i ->
                        val song = list[i]
                        SongRow(
                            song = song,
                            playing = current?.key == song.key,
                            index = i,
                            onClick = { pm.playAll(list.toList(), i) },
                            onLongClick = { setActionSong(song) },
                        )
                    }
                }
            }
        }
    }

    SongActionDialog(
        song = actionSong,
        onDismiss = { setActionSong(null) },
        onPlayNext = { pm.insertNext(it); pm.toast("已加入下一首播放") },
        onComments = onOpenComments,
        onDownload = { s ->
            scope.launch { pm.toast(Downloads.start(context, container.api, s)) }
        },
    )
}
