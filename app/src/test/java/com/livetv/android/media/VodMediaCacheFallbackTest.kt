package com.livetv.android.media

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.File

/**
 * 会话级单次有界降级 + 活跃会话清理 + Live 不装缓存的纯 JVM 契约验证。
 */
class VodMediaCacheFallbackTest {

    @Test
    fun `cache exception triggers exactly one bounded fallback and preserves resume position`() {
        val policy = VodCacheFallbackPolicy()
        val error = IOException("upstream", Cache.CacheException("index corrupted"))

        assertTrue(policy.onCacheException(VodCacheExceptionMatcher.containsCacheException(error)))
        assertTrue(policy.isFallbackUsed)

        // prepareVod(failedUrl, currentPosition, isRetry = true) 之后即使 markPlaying 也不得复位
        assertFalse(policy.onCacheException(VodCacheExceptionMatcher.containsCacheException(error)))

        // 下一次新会话/start/switchChannel/stop 复位
        policy.reset()
        assertFalse(policy.isFallbackUsed)
        assertTrue(policy.onCacheException(true))
    }

    @Test
    fun `non cache client error never triggers cache fallback`() {
        val policy = VodCacheFallbackPolicy()
        assertFalse(policy.onCacheException(VodCacheExceptionMatcher.containsCacheException(IOException("403"))))
        assertFalse(policy.isFallbackUsed)

        val sinkError = IllegalStateException("writer", CacheDataSink.CacheDataSinkException(IOException("EIO")))
        assertTrue(policy.onCacheException(VodCacheExceptionMatcher.containsCacheException(sinkError)))
        assertFalse(policy.onCacheException(true))
    }

    @Test
    fun `clearUnusedResources skips active session keys and removes only inactive ones`() {
        val delegate = TestCache(initialKeys = setOf("active-key", "stale-key", "stale-key-2"), perKeyBytes = 100L)
        val manager = VodMediaCache(
            appContext = null,
            cacheDir = File("/tmp/livetv-vod-cache-test"),
            maxBytes = 1024L,
            injectedCache = delegate,
        )
        val sessionId = manager.registerActiveSession()
        manager.recordActiveKey(sessionId, "active-key")

        val result = manager.clearUnusedResources()

        assertEquals(300L, result.bytesBefore)
        assertEquals(100L, result.bytesAfter)
        assertEquals(200L, result.clearedBytes)
        assertEquals(1, result.skippedActiveKeys)
        assertEquals(listOf("stale-key", "stale-key-2"), delegate.removedKeys.sorted())
        assertTrue("active-key 必须保留", "active-key" in delegate.getKeys())

        manager.unregisterActiveSession(sessionId)
        val afterUnregister = manager.clearUnusedResources()
        assertEquals(0, afterUnregister.skippedActiveKeys)
        assertEquals(0L, afterUnregister.bytesAfter)
    }

    @Test
    fun `player manager assembly guards live purity and position sampling order`() {
        val src = File("src/main/java/com/livetv/android/player/PlayerManager.kt").readText()
        assertTrue("Live/CCTV 4K 必须在 channel != null 时走纯网络分支", src.contains("channel == null && isVod && !vodCacheFallback.isFallbackUsed"))
        val fallbackIndex = src.indexOf("vodCacheFallback.onCacheException(")
        val positionIndex = src.indexOf("controller.notePosition(pos)", fallbackIndex - 800)
        assertTrue("降级必须在 currentPosition 采样之后", positionIndex in 0..fallbackIndex)
        assertTrue("降级必须调用 prepareVod 并传入采样位置", src.contains("prepareVod(failedUrl, resumeMs, isRetry = true)"))
        assertTrue("resetVodCacheSession 仅在生命周期入口重置", src.contains("private fun resetVodCacheSession()"))
        assertFalse("markPlaying 不得复位降级状态", src.contains("private fun markPlaying() {\n        resetVodCacheSession()"))
        assertTrue("降级路径必须带 FLAG_IGNORE_CACHE_ON_ERROR", src.contains("CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR"))
    }
}
