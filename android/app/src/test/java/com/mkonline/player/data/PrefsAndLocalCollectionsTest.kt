package com.mkonline.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrefsAndLocalCollectionsTest {

    private lateinit var prefs: Prefs

    private fun song(id: String, source: String = "netease", name: String = "Song $id") = Song(
        id = id,
        name = name,
        artist = "Artist $id",
        album = "Album $id",
        source = source,
        urlId = id,
        picId = id,
        lyricId = id,
        pic = "https://example.com/$id.jpg",
    )

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        ctx.getSharedPreferences("mkplayer", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(ctx)
    }

    @Test
    fun appModeAndNeteaseCookiePersistAcrossReload() {
        assertEquals(AppMode.SERVER, prefs.settings.value.appMode)
        assertEquals("", prefs.settings.value.neteaseCookie)

        prefs.update {
            it.copy(
                appMode = AppMode.DIRECT,
                neteaseCookie = "MUSIC_U=abc123",
                serverUrl = "http://127.0.0.1:4000",
                authenticated = true,
            )
        }

        val reloaded = Prefs(RuntimeEnvironment.getApplication())
        assertEquals(AppMode.DIRECT, reloaded.settings.value.appMode)
        assertEquals("MUSIC_U=abc123", reloaded.settings.value.neteaseCookie)
        assertEquals("http://127.0.0.1:4000", reloaded.settings.value.serverUrl)
        assertTrue(reloaded.settings.value.authenticated)
    }

    @Test
    fun localCollectionsOrderDedupAndCheck() {
        val s1 = song("1")
        val s2 = song("2")
        val s1Kugou = song("1", source = "kugou")

        assertTrue(prefs.addLocalCollection(s1).first)
        assertTrue(prefs.addLocalCollection(s2).first)
        assertFalse(prefs.addLocalCollection(s1).first) // 重复
        assertTrue(prefs.addLocalCollection(s1Kugou).first) // 同 id 不同源应区分

        // 最新在前
        assertEquals(listOf(s1Kugou.key, s2.key, s1.key), prefs.loadLocalCollections().map { it.key })
        assertTrue(prefs.checkLocalCollection(s1))
        assertTrue(prefs.checkLocalCollection(s1Kugou))
        assertFalse(prefs.checkLocalCollection(song("999")))
    }

    @Test
    fun removeWithRecordFailedAndRestoreLifecycle() {
        val s1 = song("1")
        val s2 = song("2")
        prefs.addLocalCollection(s1)
        prefs.addLocalCollection(s2)

        // 普通取消收藏不写清除记录
        assertTrue(prefs.removeLocalCollection(s1, recordFailed = false).first)
        assertTrue(prefs.loadLocalRemoved().isEmpty())

        // 失效移除写入清除记录
        assertTrue(prefs.removeLocalCollection(s2, recordFailed = true).first)
        assertFalse(prefs.checkLocalCollection(s2))
        val removed = prefs.loadLocalRemoved()
        assertEquals(1, removed.size)
        assertEquals(s2.key, removed[0].song.key)
        assertTrue(removed[0].removedAt > 0L)

        // 恢复到收藏：收藏恢复 + 清除记录删除
        val (restoredOk, restoredMsg) = prefs.restoreLocalRemoved(s2)
        assertTrue(restoredOk)
        assertTrue(restoredMsg.contains("恢复"))
        assertTrue(prefs.checkLocalCollection(s2))
        assertTrue(prefs.loadLocalRemoved().isEmpty())

        // 再次移除 -> 手动重新收藏 -> 再点恢复（不应重复添加，仅清记录）
        prefs.removeLocalCollection(s2, recordFailed = true)
        prefs.addLocalCollection(s2)
        val (ok2, msg2) = prefs.restoreLocalRemoved(s2)
        assertTrue(ok2)
        assertTrue(msg2.contains("已在收藏"))
        assertEquals(1, prefs.loadLocalCollections().count { it.key == s2.key })
        assertTrue(prefs.loadLocalRemoved().isEmpty())
    }

    @Test
    fun removeSingleAndClearLocalRemovedRecords() {
        val s1 = song("1")
        val s2 = song("2")
        prefs.addLocalCollection(s1)
        prefs.addLocalCollection(s2)
        prefs.removeLocalCollection(s1, recordFailed = true)
        prefs.removeLocalCollection(s2, recordFailed = true)

        assertEquals(listOf(s2.key, s1.key), prefs.loadLocalRemoved().map { it.song.key })

        assertTrue(prefs.removeLocalRemoved(s2).first)
        assertEquals(listOf(s1.key), prefs.loadLocalRemoved().map { it.song.key })
        assertFalse(prefs.removeLocalRemoved(s2).first)

        prefs.clearLocalRemoved()
        assertTrue(prefs.loadLocalRemoved().isEmpty())
    }

    @Test
    fun mergeIntoLocalCollectionsPreservesOrderAndDedupes() {
        val l1 = song("L1")
        val l2 = song("L2")
        val shared = song("SHARED")
        val s1 = song("S1")
        val s2 = song("S2")

        prefs.addLocalCollection(l1)
        prefs.addLocalCollection(shared)
        prefs.addLocalCollection(l2)
        // 当前本地最新在前：[L2, SHARED, L1]

        val (added, skipped) = prefs.mergeIntoLocalCollections(listOf(s2, shared, s1))
        assertEquals(2, added)
        assertEquals(1, skipped)
        assertEquals(
            listOf(l2.key, shared.key, l1.key, s2.key, s1.key),
            prefs.loadLocalCollections().map { it.key },
        )
    }

    @Test
    fun removedSongJsonRoundTrip() {
        val original = RemovedSong(song = song("42", "kugou"), removedAt = 1760000000L)
        val parsed = RemovedSong.fromJson(original.toJson())
        assertEquals(original, parsed)
    }

    @Test
    fun concurrentLocalCollectionWritesAreThreadSafe() {
        val threads = 8
        val perThread = 10
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        for (t in 0 until threads) {
            pool.submit {
                try {
                    for (i in 0 until perThread) {
                        prefs.addLocalCollection(song("t${t}_$i"))
                    }
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(threads * perThread, prefs.loadLocalCollections().size)
    }
}
