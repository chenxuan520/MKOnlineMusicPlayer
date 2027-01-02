package com.mkonline.player.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.mkonline.player.MainActivity
import com.mkonline.player.R
import com.mkonline.player.playback.PlaybackService
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 4x1 桌面部件：封面 + 歌名/歌手 + 上一首/播放暂停/下一首。
 *
 * 控制链路：挂件点击 → BroadcastReceiver 收到自定义 action → 连到 PlaybackService
 * 的 MediaSession 执行对应命令（切歌/播放暂停）。
 *
 * 状态链路：PlaybackService 的 Player.Listener 在切歌/播放态变化时调
 * [updateFromService]，写入 SharedPreferences 并刷新全部挂件；
 * 系统侧周期性 onUpdate 只从缓存状态渲染，不依赖服务存活。
 */
class PlayerWidgetProvider : AppWidgetProvider() {

    companion object {
        private const val ACTION_PLAY_PAUSE = "com.mkonline.player.widget.PLAY_PAUSE"
        private const val ACTION_PREV = "com.mkonline.player.widget.PREV"
        private const val ACTION_NEXT = "com.mkonline.player.widget.NEXT"

        private const val PREFS = "widget_state"
        private const val K_TITLE = "title"
        private const val K_ARTIST = "artist"
        private const val K_ART = "art"
        private const val K_PLAYING = "playing"
        private const val K_POS = "pos"
        private const val K_DUR = "dur"
        private const val MAX_ART_PX = 192
        private const val MAX_ART_BYTES = 4 * 1024 * 1024

        private val renderExecutor = Executors.newSingleThreadExecutor()
        private val renderSeq = AtomicLong(0L)

        /** 封面 bitmap 内存缓存：避免每次状态推送都重下。 */
        private val bmpCache = LinkedHashMap<String, android.graphics.Bitmap>(16, 0.75f, true)

        private fun getCachedBitmap(key: String): android.graphics.Bitmap? = synchronized(bmpCache) {
            bmpCache[key]
        }

        private fun putCachedBitmap(key: String, bmp: android.graphics.Bitmap) = synchronized(bmpCache) {
            bmpCache[key] = bmp
            while (bmpCache.size > 16) {
                val eldest = bmpCache.keys.firstOrNull() ?: break
                bmpCache.remove(eldest)
            }
        }

        /** 播放服务主动推送当前状态，写盘 + 刷新所有挂件。 */
        fun updateFromService(context: Context, title: String, artist: String, art: String, playing: Boolean, posMs: Long = 0L, durMs: Long = 0L) {
            val appContext = context.applicationContext
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(K_TITLE, title)
                .putString(K_ARTIST, artist)
                .putString(K_ART, art)
                .putBoolean(K_PLAYING, playing)
                .putLong(K_POS, posMs)
                .putLong(K_DUR, durMs)
                .apply()
            renderAll(appContext)
        }

        /** 一键向系统桌面申请固定 4x1 播放控制小组件（Android 8.0+ 支持，不支持的桌面给出手动指引）。 */
        fun requestPin(context: Context): String {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                return "当前系统不支持一键添加，请长按桌面空白处 → 小组件 → 找到「网抑云」添加"
            }
            val mgr = AppWidgetManager.getInstance(context)
                ?: return "系统小组件服务不可用"
            if (!mgr.isRequestPinAppWidgetSupported) {
                return "当前桌面不支持一键添加，请长按桌面空白处 → 小组件 → 找到「网抑云」添加"
            }
            val provider = ComponentName(context, PlayerWidgetProvider::class.java)
            val ok = runCatching { mgr.requestPinAppWidget(provider, null, null) }.getOrDefault(false)
            return if (ok) {
                "已发起添加桌面小组件，请在系统弹窗中确认"
            } else {
                "桌面未接受一键添加，请长按桌面空白处 → 小组件 → 找到「网抑云」手动添加"
            }
        }

        /** 仅把挂件状态更新为暂停，保留上次曲目标题与封面。 */
        fun setPlayingStopped(context: Context) {
            val appContext = context.applicationContext
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(K_PLAYING, false)
                .apply()
            renderAll(appContext)
        }

        /** 从缓存状态渲染所有挂件（单线程顺序执行 + 代际号去重，封面下采样防 Binder 超限）。 */
        fun renderAll(context: Context) {
            val appContext = context.applicationContext
            val mgr = AppWidgetManager.getInstance(appContext) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(appContext, PlayerWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val sp = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val title = sp.getString(K_TITLE, "") ?: ""
            val artist = sp.getString(K_ARTIST, "") ?: ""
            val art = sp.getString(K_ART, "") ?: ""
            val playing = sp.getBoolean(K_PLAYING, false)
            val posMs = sp.getLong(K_POS, 0L)
            val durMs = sp.getLong(K_DUR, 0L)
            val seq = renderSeq.incrementAndGet()

            renderExecutor.execute {
                if (renderSeq.get() != seq) return@execute
                val cachedBmp = if (art.isNotEmpty()) getCachedBitmap(art) else null
                // 封面未命中缓存时先立刻刷文字与播放态，避免网络下载期间按钮状态卡顿
                if (art.isEmpty() || cachedBmp != null) {
                    ids.forEach { id ->
                        mgr.updateAppWidget(id, buildView(appContext, id, title, artist, playing, posMs, durMs, cachedBmp))
                    }
                    return@execute
                }
                ids.forEach { id ->
                    mgr.updateAppWidget(id, buildView(appContext, id, title, artist, playing, posMs, durMs, null))
                }
                val loadedBmp = runCatching { loadBitmap(appContext, art) }.getOrNull()?.also { putCachedBitmap(art, it) }
                if (loadedBmp != null && renderSeq.get() == seq) {
                    ids.forEach { id ->
                        mgr.updateAppWidget(id, buildView(appContext, id, title, artist, playing, posMs, durMs, loadedBmp))
                    }
                }
            }
        }

        private fun buildView(
            context: Context, widgetId: Int,
            title: String, artist: String, playing: Boolean,
            posMs: Long, durMs: Long,
            artBitmap: android.graphics.Bitmap?,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_player)
            views.setTextViewText(R.id.widget_title, title.ifEmpty { context.getString(R.string.widget_placeholder) })
            views.setTextViewText(R.id.widget_artist, artist)
            views.setImageViewResource(
                R.id.widget_play,
                if (playing) R.drawable.widget_ic_pause else R.drawable.widget_ic_play,
            )
            if (artBitmap != null) {
                views.setImageViewBitmap(R.id.widget_cover, artBitmap)
            } else {
                views.setImageViewResource(R.id.widget_cover, R.drawable.widget_ic_play)
            }

            fun pi(action: String): PendingIntent = PendingIntent.getBroadcast(
                context, action.hashCode(),
                Intent(context, PlayerWidgetProvider::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            views.setOnClickPendingIntent(R.id.widget_play, pi(ACTION_PLAY_PAUSE))
            views.setOnClickPendingIntent(R.id.widget_prev, pi(ACTION_PREV))
            views.setOnClickPendingIntent(R.id.widget_next, pi(ACTION_NEXT))

            // 点击歌名区域打开 App
            val openApp = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_info, openApp)
            views.setOnClickPendingIntent(R.id.widget_cover, openApp)

            return views
        }

        private fun decodeDownsampled(bytes: ByteArray): android.graphics.Bitmap? {
            if (bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxDim > MAX_ART_PX) {
                while (maxDim / (sample * 2) >= MAX_ART_PX) sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }

        private fun readBounded(input: java.io.InputStream): ByteArray? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > MAX_ART_BYTES) return null
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }

        private fun loadBitmap(context: Context, art: String): android.graphics.Bitmap? {
            if (art.startsWith("file://", ignoreCase = true) || art.startsWith("content://", ignoreCase = true)) {
                val uri = Uri.parse(art)
                val bytes = context.contentResolver.openInputStream(uri)?.use(::readBounded) ?: return null
                return decodeDownsampled(bytes)
            }
            val conn = URL(art).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = true
            return try {
                val bytes = conn.inputStream.use(::readBounded) ?: return null
                decodeDownsampled(bytes)
            } finally {
                conn.disconnect()
            }
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        renderAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_PLAY_PAUSE -> commandPlayer(context, 0)
            ACTION_PREV -> commandPlayer(context, 1)
            ACTION_NEXT -> commandPlayer(context, 2)
            else -> super.onReceive(context, intent)
        }
    }

    /** 连 MediaSession 发送命令；goAsync 保活进程到命令发完。 */
    private fun commandPlayer(context: Context, cmd: Int) {
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                val latch = CountDownLatch(1)
                Handler(Looper.getMainLooper()).post {
                    val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
                    val future = MediaController.Builder(appContext, token)
                        .setApplicationLooper(Looper.getMainLooper())
                        .buildAsync()
                    future.addListener({
                        runCatching {
                            val c = future.get()
                            when (cmd) {
                                0 -> if (c.isPlaying) c.pause() else {
                                    // 冷启动/恢复队列后处于 IDLE，先 prepare 再播放
                                    if (c.playbackState == androidx.media3.common.Player.STATE_IDLE && c.mediaItemCount > 0) c.prepare()
                                    c.play()
                                }
                                1 -> if (c.mediaItemCount > 0) {
                                    c.seekToPreviousMediaItem()
                                    if (c.playbackState == androidx.media3.common.Player.STATE_IDLE) {
                                        c.prepare()
                                        c.play()
                                    }
                                }
                                2 -> if (c.mediaItemCount > 0) {
                                    c.seekToNextMediaItem()
                                    if (c.playbackState == androidx.media3.common.Player.STATE_IDLE) {
                                        c.prepare()
                                        c.play()
                                    }
                                }
                            }
                            c.release()
                        }
                        latch.countDown()
                    }, Executor { r -> r.run() })
                }
                latch.await(5, TimeUnit.SECONDS)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
