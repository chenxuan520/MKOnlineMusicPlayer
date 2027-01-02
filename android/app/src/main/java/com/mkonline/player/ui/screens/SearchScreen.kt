package com.mkonline.player.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import com.mkonline.player.AppContainer
import com.mkonline.player.data.Api
import com.mkonline.player.data.AppMode
import com.mkonline.player.data.Song
import com.mkonline.player.data.SourceOption
import com.mkonline.player.ui.components.EmptyHint
import com.mkonline.player.ui.components.LoadingBox
import com.mkonline.player.ui.components.SongActionDialog
import com.mkonline.player.ui.components.SongRow
import com.mkonline.player.ui.components.rememberSongActions
import com.mkonline.player.util.Downloads
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 搜索状态进程级缓存：切换 Tab 时保留已搜到的结果。 */
private object SearchHolder {
    var keyword: String = ""
    var source: String = "netease"
    val results: MutableList<Song> = mutableListOf<Song>().toMutableStateList()
    var page: Int = 1
    var hasMore: Boolean = false
    var searched: Boolean = false
    var loading: Boolean = false

    fun reset() {
        results.clear()
        page = 1
        hasMore = false
        searched = false
        loading = false
    }
}

/** 登出/切换服务器时清理进程级搜索缓存，避免跨会话泄漏旧结果。 */
fun clearSearchCache() = SearchHolder.reset()

@Composable
fun SearchScreen(
    container: AppContainer,
    onOpenComments: (Song) -> Unit,
) {
    val pm = container.playerManager
    val settings by container.prefs.settings.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current

    var sources by remember(settings.appMode, settings.serverUrl) {
        mutableStateOf(
            if (settings.appMode == AppMode.DIRECT) Api.DEFAULT_SOURCES
            else container.prefs.loadServerSources().ifEmpty { Api.DEFAULT_SOURCES }
        )
    }
    var keyword by remember { mutableStateOf(SearchHolder.keyword) }
    var source by remember { mutableStateOf(SearchHolder.source) }

    LaunchedEffect(settings.appMode, settings.serverUrl, settings.authenticated) {
        val loaded = container.api.searchSources()
        if (loaded.isNotEmpty()) {
            sources = loaded
            if (loaded.none { it.id == source }) {
                source = loaded.first().id
                SearchHolder.source = source
            }
        }
    }
    val results = SearchHolder.results
    val listState = rememberLazyListState()
    // 进入页面时强制清除可能残留的 loading 状态（上次切 Tab 时协程被取消可能没走到 finally）
    var loading by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(SearchHolder.searched) }
    var hasMore by remember { mutableStateOf(SearchHolder.hasMore) }
    var loadMoreFailed by remember { mutableStateOf(false) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var searchSeq by remember { mutableIntStateOf(0) }
    val (actionSong, setActionSong) = rememberSongActions()

    fun doSearch(reset: Boolean) {
        if (reset) {
            if (keyword.isBlank()) return
            searchJob?.cancel()
            SearchHolder.keyword = keyword
            SearchHolder.source = source
            results.clear()
            SearchHolder.page = 1
            SearchHolder.hasMore = false
            SearchHolder.searched = false
            searched = false
            hasMore = false
            loadMoreFailed = false
        } else if (loading) {
            return
        }
        loadMoreFailed = false
        loading = true
        SearchHolder.loading = true
        val seq = ++searchSeq
        searchJob = scope.launch {
            if (reset) listState.scrollToItem(0)
            val page = SearchHolder.page
            try {
                val list = container.api.search(
                    keyword = SearchHolder.keyword,
                    source = SearchHolder.source,
                    page = page,
                    count = 20,
                    filterVip = settings.filterVip,
                    filterJunk = settings.filterJunk,
                )
                if (searchSeq != seq) return@launch
                results.addAll(list)
                SearchHolder.hasMore = SearchHolder.source != "all" && list.size >= 20
                SearchHolder.page = page + 1
                SearchHolder.searched = true
                searched = true
                hasMore = SearchHolder.hasMore
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (searchSeq == seq) {
                    if (!reset) loadMoreFailed = true
                    pm.toast(e.message ?: "搜索失败")
                }
            } finally {
                if (searchSeq == seq) {
                    loading = false
                    SearchHolder.loading = false
                }
            }
        }
    }

    // 滚到接近底部自动加载下一页（分页失败后暂停自动重试，交由底部手动重试按钮触发）
    val shouldLoadMore by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            hasMore && !loading && !loadMoreFailed && results.isNotEmpty() && last >= results.size - 3
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) doSearch(false)
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(sources, key = { it.id }) { opt ->
                FilterChip(
                    selected = source == opt.id,
                    onClick = {
                        source = opt.id
                        SearchHolder.source = opt.id
                        if (keyword.isNotBlank() && (SearchHolder.searched || results.isNotEmpty())) {
                            doSearch(true)
                        }
                    },
                    label = { Text(opt.name) },
                )
            }
        }

        OutlinedTextField(
            value = keyword,
            onValueChange = { keyword = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp),
            placeholder = { Text("搜索歌曲、歌手", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            trailingIcon = {
                Row {
                    if (keyword.isNotEmpty()) {
                        IconButton(onClick = { keyword = "" }) {
                            Icon(Icons.Default.Clear, contentDescription = "清空")
                        }
                    }
                    IconButton(onClick = {
                        keyboard?.hide()
                        doSearch(true)
                    }) {
                        Icon(Icons.Default.Search, contentDescription = "搜索")
                    }
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = {
                keyboard?.hide()
                doSearch(true)
            }),
        )

        LoadingBox(loading = loading && results.isEmpty())

        if (results.isEmpty() && !loading && searched) {
            EmptyHint("没有找到相关歌曲")
        } else if (results.isEmpty() && !searched && !loading) {
            EmptyHint("输入关键词开始搜索")
        } else {
            val currentSong by pm.currentSong.collectAsState()
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
            ) {
                items(results.size) { i ->
                    val song = results[i]
                    SongRow(
                        song = song,
                        playing = currentSong?.key == song.key,
                        index = i,
                        onClick = { pm.playAll(results.toList(), i) },
                        onLongClick = { setActionSong(song) },
                    )
                }
                if (loading && results.isNotEmpty()) {
                    item { LoadingBox(true) }
                }
                if (loadMoreFailed && hasMore && !loading) {
                    item {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 12.dp),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            TextButton(onClick = { doSearch(false) }) {
                                Text("加载更多失败，点击重试")
                            }
                        }
                    }
                }
                if (!hasMore && results.isNotEmpty()) {
                    item { EmptyHint("没有更多了") }
                }
            }
        }
    }

    SongActionDialog(
        song = actionSong,
        onDismiss = { setActionSong(null) },
        onPlayNext = {
            pm.insertNext(it)
            pm.toast("已加入下一首播放")
        },
        onComments = onOpenComments,
        onDownload = { s ->
            scope.launch { pm.toast(Downloads.start(context, container.api, s)) }
        },
    )
}
