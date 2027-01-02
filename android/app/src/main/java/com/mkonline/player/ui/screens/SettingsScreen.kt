package com.mkonline.player.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mkonline.player.AppContainer
import com.mkonline.player.data.AppMode
import com.mkonline.player.data.DirectMeting
import com.mkonline.player.data.Settings
import com.mkonline.player.data.ThemeMode
import com.mkonline.player.widget.PlayerWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(container: AppContainer) {
    val settings by container.prefs.settings.collectAsState()
    val pm = container.playerManager
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var neteaseCookie by remember(settings.neteaseCookie) {
        mutableStateOf(settings.neteaseCookie)
    }
    var gdApiUrl by remember(settings.gdApiUrl) {
        mutableStateOf(settings.gdApiUrl)
    }
    var recommendDomain by remember(settings.recommendDomain) {
        mutableStateOf(settings.recommendDomain)
    }
    var recommendToken by remember(settings.recommendToken) {
        mutableStateOf(settings.recommendToken)
    }
    var recommendFavCount by remember(settings.recommendFavCount) {
        mutableStateOf(settings.recommendFavCount.toString())
    }
    var syncing by remember { mutableStateOf(false) }
    var syncStatus by remember { mutableStateOf("") }

    val serverReady = settings.authenticated && settings.serverUrl.isNotBlank()

    Column(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // 运行模式
        SectionTitle("运行模式")
        AppModeRow(
            current = settings.appMode,
            onSelect = { mode ->
                if (mode == settings.appMode) return@AppModeRow
                clearSearchCache()
                container.api.clearResolvedStreamCache()
                if (mode == AppMode.DIRECT) {
                    container.prefs.update { it.copy(appMode = AppMode.DIRECT) }
                    pm.toast("已切换为直连模式（免服务端）")
                } else {
                    if (serverReady) {
                        container.prefs.update { it.copy(appMode = AppMode.SERVER) }
                        pm.toast("已切换为服务端模式")
                    } else {
                        // 尚未登录过服务器，置为服务端模式后由 AppNav 自动跳转登录页
                        container.prefs.update {
                            it.copy(appMode = AppMode.SERVER, authenticated = false)
                        }
                    }
                }
            },
        )
        Text(
            if (settings.appMode == AppMode.DIRECT) {
                "当前为直连模式（免服务端）：端上直连网易云 / JOOX / 酷我 / B站 / 酷狗 / QQ / Audius 多音源，收藏与清除记录保存在本机。"
            } else {
                "当前为服务端模式：通过 api.php 代理多音源，收藏与清除记录保存在服务端并与 Web 端同步。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (settings.appMode == AppMode.SERVER) {
            Text(
                "当前地址：${settings.serverUrl.ifEmpty { "未配置" }}",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = {
                    // 置为未认证，AppNav 会自动回到登录页
                    container.prefs.update { it.copy(appMode = AppMode.SERVER, authenticated = false) }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("更换服务器 / 重新登录") }
        } else {
            if (serverReady) {
                Text(
                    "已记录服务器：${settings.serverUrl}（可随时切回或互导收藏）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedTextField(
                value = neteaseCookie,
                onValueChange = { neteaseCookie = it },
                label = { Text("网易云 Cookie（直连模式）", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                placeholder = { Text("留空用内置默认头，受限时填入", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = {
                    val clean = DirectMeting.sanitizeHeaderValue(neteaseCookie)
                    neteaseCookie = clean
                    container.prefs.update { it.copy(neteaseCookie = clean) }
                    container.api.clearResolvedStreamCache()
                    pm.toast(if (clean.isEmpty()) "已恢复默认网易云 Cookie" else "已保存网易云 Cookie")
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("保存网易云 Cookie") }

            OutlinedTextField(
                value = gdApiUrl,
                onValueChange = { gdApiUrl = it },
                label = { Text("第三方聚合 API（GD 兼容）", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                placeholder = {
                    Text(
                        "留空默认 ${DirectMeting.DEFAULT_GD_API_URL}",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedButton(
                onClick = {
                    val raw = gdApiUrl.trim()
                    if (raw.isEmpty()) {
                        gdApiUrl = ""
                        container.prefs.update { it.copy(gdApiUrl = "") }
                        container.api.clearResolvedStreamCache()
                        pm.toast("已恢复默认第三方聚合 API")
                    } else {
                        val clean = DirectMeting.sanitizeGdApiUrl(raw)
                        if (clean.isEmpty()) {
                            pm.toast("地址格式不正确，请输入合法的 http(s) 地址")
                        } else {
                            gdApiUrl = clean
                            container.prefs.update { it.copy(gdApiUrl = clean) }
                            container.api.clearResolvedStreamCache()
                            pm.toast("已保存第三方聚合 API")
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("保存第三方聚合 API") }
        }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        // 收藏互导（服务端 ↔ 本机）
        SectionTitle("收藏互导（服务端 ↔ 本机）")
        Text(
            "服务端收藏与直连本机收藏相互独立，支持去重合并互导。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!serverReady) {
            Text(
                "尚未登录服务器，需先验证一次服务器地址后才可互导。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = {
                    container.prefs.update { it.copy(appMode = AppMode.SERVER, authenticated = false) }
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("去登录服务器") }
        } else {
            OutlinedButton(
                onClick = {
                    if (syncing) return@OutlinedButton
                    syncing = true
                    syncStatus = "正在从服务端导入到本机…"
                    scope.launch {
                        try {
                            val (added, skipped) = container.api.importCollectionsFromServer()
                            pm.refreshFavorite()
                            val msg = "已从服务端导入 $added 首到本机（跳过 $skipped 首重复）"
                            syncStatus = msg
                            pm.toast(msg)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            val msg = e.message ?: "从服务端导入失败"
                            syncStatus = msg
                            pm.toast(msg)
                        } finally {
                            syncing = false
                        }
                    }
                },
                enabled = !syncing,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("从服务端导入到本机") }

            OutlinedButton(
                onClick = {
                    if (syncing) return@OutlinedButton
                    syncing = true
                    syncStatus = "正在从本机导出到服务端…"
                    scope.launch {
                        try {
                            val (added, skipped, failed) = container.api.exportCollectionsToServer()
                            pm.refreshFavorite()
                            val msg = buildString {
                                append("已导出 $added 首到服务端（跳过 $skipped 首重复")
                                if (failed > 0) append("，$failed 首失败")
                                append("）")
                            }
                            syncStatus = msg
                            pm.toast(msg)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            val msg = e.message ?: "导出到服务端失败"
                            syncStatus = msg
                            pm.toast(msg)
                        } finally {
                            syncing = false
                        }
                    }
                },
                enabled = !syncing,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("从本机导出到服务端") }

            if (syncStatus.isNotEmpty()) {
                Text(
                    syncStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        // 外观
        SectionTitle("外观")
        ThemeModeRow(settings = settings, onUpdate = { mode ->
            container.prefs.update { it.copy(themeMode = mode) }
        })

        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        // 桌面小组件
        SectionTitle("桌面小组件")
        Text(
            "4×1 播放控制小组件：支持直接切歌、播放/暂停与专辑封面展示。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(
            onClick = {
                pm.toast(PlayerWidgetProvider.requestPin(context))
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("一键添加桌面小组件") }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        // 播放
        SectionTitle("播放")
        SwitchRow(
            label = "播放失败自动换源（JOOX / 酷我 / B站）",
            checked = settings.autoFallbackSource,
            onCheckedChange = { v -> container.prefs.update { it.copy(autoFallbackSource = v) } },
        )
        SwitchRow(
            label = "自动跳过 VIP 试听短曲（<90秒）",
            checked = settings.skipShortTrial,
            onCheckedChange = { v -> container.prefs.update { it.copy(skipShortTrial = v) } },
        )
        SwitchRow(
            label = "VIP 过滤（搜索与推荐）",
            checked = settings.filterVip,
            onCheckedChange = { v -> container.prefs.update { it.copy(filterVip = v) } },
        )
        SwitchRow(
            label = "过滤 DJ / Live / 变速（聚合、推荐与搜同款）",
            checked = settings.filterJunk,
            onCheckedChange = { v -> container.prefs.update { it.copy(filterJunk = v) } },
        )
        SwitchRow(
            label = "评论页只看热门",
            checked = settings.hotCommentsOnly,
            onCheckedChange = { v -> container.prefs.update { it.copy(hotCommentsOnly = v) } },
        )
        OutlinedButton(
            onClick = { pm.clearQueue(); pm.toast("已清空播放队列") },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("清空播放队列") }
        OutlinedButton(
            onClick = {
                container.prefs.clearHistory()
                pm.toast("已清空播放历史")
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("清空播放历史") }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        // 智能推荐
        SectionTitle("智能推荐")
        Text(
            "推荐默认搜索源（无合适结果时自动顺延备选源）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        RecommendSourceRow(
            current = settings.recommendSource,
            onSelect = { src ->
                container.prefs.update { it.copy(recommendSource = src) }
            },
        )
        OutlinedTextField(
            value = recommendDomain,
            onValueChange = { recommendDomain = it },
            label = {
                Text(
                    if (settings.appMode == AppMode.DIRECT) {
                        "推荐服务域名（直连模式必填）"
                    } else {
                        "推荐服务域名（留空用服务器地址）"
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = recommendToken,
            onValueChange = { recommendToken = it },
            label = { Text("推荐服务 Token（必填）", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = recommendFavCount,
            onValueChange = { recommendFavCount = it.filter { c -> c.isDigit() } },
            label = { Text("参考收藏数量", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                val count = recommendFavCount.toIntOrNull()?.coerceIn(1, 100) ?: 20
                container.prefs.update {
                    it.copy(
                        recommendDomain = recommendDomain.trim(),
                        recommendToken = recommendToken.trim(),
                        recommendFavCount = count,
                    )
                }
                pm.toast("已保存")
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("保存推荐设置") }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        // 关于
        SectionTitle("关于")
        Text("MKOnline 在线音乐 · Android v1.0.0", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            "支持服务端模式（api.php）与直连模式（免服务端），收藏独立存储并支持双向互导。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun AppModeRow(
    current: AppMode,
    onSelect: (AppMode) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilterChip(
            selected = current == AppMode.SERVER,
            onClick = { onSelect(AppMode.SERVER) },
            label = { Text("服务端模式") },
        )
        FilterChip(
            selected = current == AppMode.DIRECT,
            onClick = { onSelect(AppMode.DIRECT) },
            label = { Text("直连模式（免服务端）") },
        )
    }
}

@Composable
private fun RecommendSourceRow(
    current: String,
    onSelect: (String) -> Unit,
) {
    val options = listOf(
        "auto" to "自动多源",
        "joox" to "JOOX",
        "netease" to "网易云",
        "bilibili" to "B站",
        "kugou" to "酷狗",
        "kuwo" to "酷我",
        "tencent" to "QQ音乐",
    )
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(options, key = { it.first }) { (id, label) ->
            FilterChip(
                selected = current == id,
                onClick = { onSelect(id) },
                label = { Text(label) },
            )
        }
    }
}

@Composable
private fun ThemeModeRow(
    settings: Settings,
    onUpdate: (ThemeMode) -> Unit,
) {
    val modes = listOf(
        ThemeMode.SYSTEM to "跟随系统",
        ThemeMode.LIGHT to "浅色",
        ThemeMode.DARK to "深色",
    )
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        modes.forEach { (mode, label) ->
            FilterChip(
                selected = settings.themeMode == mode,
                onClick = { onUpdate(mode) },
                label = { Text(label) },
            )
        }
    }
}
