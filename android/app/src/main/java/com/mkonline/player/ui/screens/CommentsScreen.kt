package com.mkonline.player.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.mkonline.player.AppContainer
import com.mkonline.player.data.CommentItem
import com.mkonline.player.ui.components.EmptyHint
import com.mkonline.player.ui.components.LoadingBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 歌曲评论页：对齐 Web 端 hot_comment / comment 两段。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommentsScreen(
    container: AppContainer,
    source: String,
    id: String,
    title: String,
    onBack: () -> Unit,
) {
    val api = container.api
    val pm = container.playerManager
    val settings by container.prefs.settings.collectAsState()
    val scope = rememberCoroutineScope()

    val hot = remember(source, id) { mutableStateListOf<CommentItem>() }
    val normal = remember(source, id) { mutableStateListOf<CommentItem>() }
    var page by remember(source, id) { mutableStateOf(1) }
    var hasMore by remember(source, id) { mutableStateOf(true) }
    var loading by remember(source, id) { mutableStateOf(false) }
    var refreshing by remember(source, id) { mutableStateOf(false) }
    var loadMoreFailed by remember(source, id) { mutableStateOf(false) }
    var hotOnly by remember { mutableStateOf(settings.hotCommentsOnly) }
    var error by remember(source, id) { mutableStateOf<String?>(null) }

    fun load(reset: Boolean) {
        if (loading) return
        loading = true
        if (reset) refreshing = true
        loadMoreFailed = false
        error = null
        val targetPage = if (reset) 1 else page
        scope.launch {
            try {
                val (h, n) = api.comments(id = id, source = source, page = targetPage, count = 50)
                if (reset) {
                    hot.clear()
                    normal.clear()
                }
                if (targetPage == 1) hot.addAll(h)
                normal.addAll(n)
                hasMore = n.size >= 50
                page = targetPage + 1
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "评论加载失败"
                if (hot.isEmpty() && normal.isEmpty()) {
                    error = msg
                } else {
                    if (!reset) loadMoreFailed = true
                    pm.toast(msg)
                }
            } finally {
                loading = false
                refreshing = false
            }
        }
    }

    LaunchedEffect(source, id) { load(true) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title.ifEmpty { "评论" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    FilterChip(
                        selected = hotOnly,
                        onClick = { hotOnly = !hotOnly },
                        label = { Text("只看热门") },
                    )
                },
            )
        },
    ) { padding ->
        val listState = rememberLazyListState()

        // 滚到底部自动加载下一页
        val shouldLoadMore by remember(source, id, listState) {
            derivedStateOf {
                val info = listState.layoutInfo
                val last = info.visibleItemsInfo.lastOrNull()?.index ?: -1
                !hotOnly && hasMore && !loading && !loadMoreFailed && normal.isNotEmpty() &&
                    info.totalItemsCount > 0 && last >= info.totalItemsCount - 3
            }
        }
        LaunchedEffect(shouldLoadMore) {
            if (shouldLoadMore) load(false)
        }

        Box(Modifier.fillMaxSize().padding(padding)) {
            if (loading && hot.isEmpty() && normal.isEmpty()) {
                LoadingBox(true)
            } else {
                PullToRefreshBox(
                    isRefreshing = refreshing,
                    onRefresh = { load(true) },
                    modifier = Modifier.fillMaxSize(),
                ) {
                    val isEmptyView = if (hotOnly) hot.isEmpty() else (hot.isEmpty() && normal.isEmpty())
                    if (error != null && hot.isEmpty() && normal.isEmpty()) {
                        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            EmptyHint(error!!)
                        }
                    } else if (isEmptyView) {
                        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            EmptyHint(if (hotOnly) "暂无热门评论" else "暂无评论")
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            if (hot.isNotEmpty()) {
                                item { SectionHeader("热门评论") }
                                items(hot) { CommentRow(it) }
                                item { HorizontalDivider() }
                            }
                            if (!hotOnly) {
                                item { SectionHeader("全部评论") }
                                items(normal) { CommentRow(it) }
                                if (loading) {
                                    item { LoadingBox(true) }
                                }
                                if (loadMoreFailed && hasMore && !loading) {
                                    item {
                                        Row(
                                            Modifier.fillMaxWidth().padding(vertical = 12.dp),
                                            horizontalArrangement = Arrangement.Center,
                                        ) {
                                            TextButton(onClick = { load(false) }) {
                                                Text("加载更多失败，点击重试")
                                            }
                                        }
                                    }
                                }
                                if (!hasMore && normal.isNotEmpty()) {
                                    item { EmptyHint("没有更多了") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun CommentRow(item: CommentItem) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (item.avatar.isNotEmpty()) {
            AsyncImage(
                model = item.avatar,
                contentDescription = null,
                modifier = Modifier.size(36.dp).clip(CircleShape),
            )
        } else {
            Box(
                Modifier.size(36.dp).clip(CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(item.userName.firstOrNull()?.toString() ?: "·", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.fillMaxWidth()) {
            Text(
                item.userName.ifEmpty { "匿名用户" },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(item.content, style = MaterialTheme.typography.bodyMedium)
            if (item.time.isNotEmpty()) {
                Text(item.time, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
