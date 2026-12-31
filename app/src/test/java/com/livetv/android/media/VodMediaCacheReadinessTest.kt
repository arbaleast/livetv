package com.livetv.android.media

import androidx.media3.datasource.cache.Cache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** P2-10：缓存后台初始化阻塞期间，主线程就绪探测不得等待同一把锁。 */
class VodMediaCacheReadinessTest {

    private fun fakeCache(): Cache {
        val handler = java.lang.reflect.InvocationHandler { _, method, _ ->
            when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        }
        return Proxy.newProxyInstance(
            Cache::class.java.classLoader,
            arrayOf(Cache::class.java),
            handler,
        ) as Cache
    }

    @Test
    fun `ready probe returns null immediately while cache factory is blocked`() {
        val dir = Files.createTempDirectory("vod-cache-readiness").toFile()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val factoryCalls = AtomicInteger(0)
        val manager = VodMediaCache(
            appContext = null,
            cacheDir = dir,
            maxBytes = 1024L * 1024L,
            cacheFactory = {
                factoryCalls.incrementAndGet()
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                fakeCache()
            },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val initializing = executor.submit<Cache?> { manager.getCacheOrNull() }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val startedAtMs = System.nanoTime() / 1_000_000L
            val notReady = manager.getCacheIfReadyOrNull()
            val elapsedMs = System.nanoTime() / 1_000_000L - startedAtMs
            assertNull("初始化中必须立即返回 null", notReady)
            assertTrue("不得等待初始化锁，elapsed=$elapsedMs", elapsedMs < 200L)

            release.countDown()
            assertNotNull(initializing.get(3, TimeUnit.SECONDS))
            assertNotNull(manager.getCacheIfReadyOrNull())
            assertNotNull(manager.getCacheOrNull())
            assertEquals("缓存工厂只能初始化一次", 1, factoryCalls.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `initialization failure returns null without retry deadlock`() {
        val dir = Files.createTempDirectory("vod-cache-failure").toFile()
        val factoryCalls = AtomicInteger(0)
        val manager = VodMediaCache(
            appContext = null,
            cacheDir = dir,
            maxBytes = 1024L,
            cacheFactory = {
                factoryCalls.incrementAndGet()
                throw IllegalStateException("corrupt cache")
            },
        )
        try {
            assertNull(manager.getCacheOrNull())
            assertNull(manager.getCacheIfReadyOrNull())
            assertNull(manager.getCacheOrNull())
            assertEquals(1, factoryCalls.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `main thread media assembly uses non blocking probe and player warms cache off main`() {
        val playerManager = File("src/main/java/com/livetv/android/player/PlayerManager.kt")
            .readText(Charsets.UTF_8)
        assertTrue(playerManager.contains("manager.getCacheIfReadyOrNull()"))
        assertTrue(playerManager.contains("VodMediaCache.warmUpAsync(appContext)"))
        assertTrue(!playerManager.contains("val cache = manager.getCacheOrNull()"))

        val playerActivity = File("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")
            .readText(Charsets.UTF_8)
        assertTrue(playerActivity.contains("VodMediaCache.warmUpAsync(this)"))
    }
}
