package com.livetv.android.ui.vod

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P1-7：同目标在途请求保留策略与活跃 token 判定。 */
class VodPosterLoaderTest {

    private fun read(path: String): String {
        val file = File(path)
        assertTrue("缺少文件：$path", file.isFile)
        return file.readText()
    }

    @Test
    fun `same url bucket scope and compatible policy retains in-flight request`() {
        assertTrue(
            shouldRetainPosterInFlight(
                tokenActive = true,
                sameNormalizedCacheKey = true,
                sameMemoryKey = true,
                sameScope = true,
                previousMemoryOnly = false,
                requestedMemoryOnly = false,
            ),
        )
        assertTrue(
            shouldRetainPosterInFlight(
                tokenActive = true,
                sameNormalizedCacheKey = true,
                sameMemoryKey = true,
                sameScope = true,
                previousMemoryOnly = false,
                requestedMemoryOnly = true,
            ),
        )
        assertFalse(
            shouldRetainPosterInFlight(
                tokenActive = true,
                sameNormalizedCacheKey = true,
                sameMemoryKey = true,
                sameScope = true,
                previousMemoryOnly = true,
                requestedMemoryOnly = false,
            ),
        )
    }

    @Test
    fun `changed url bucket scope or inactive token never retains old request`() {
        val base = Triple(true, true, true)
        assertFalse(
            shouldRetainPosterInFlight(
                tokenActive = false,
                sameNormalizedCacheKey = base.first,
                sameMemoryKey = base.second,
                sameScope = base.third,
                previousMemoryOnly = false,
                requestedMemoryOnly = false,
            ),
        )
        assertFalse(
            shouldRetainPosterInFlight(
                tokenActive = true,
                sameNormalizedCacheKey = false,
                sameMemoryKey = true,
                sameScope = true,
                previousMemoryOnly = false,
                requestedMemoryOnly = false,
            ),
        )
        assertFalse(
            shouldRetainPosterInFlight(
                tokenActive = true,
                sameNormalizedCacheKey = true,
                sameMemoryKey = false,
                sameScope = true,
                previousMemoryOnly = false,
                requestedMemoryOnly = false,
            ),
        )
        assertFalse(
            shouldRetainPosterInFlight(
                tokenActive = true,
                sameNormalizedCacheKey = true,
                sameMemoryKey = true,
                sameScope = false,
                previousMemoryOnly = false,
                requestedMemoryOnly = false,
            ),
        )
    }

    @Test
    fun `load checks in-flight retention before cancelling old token`() {
        val source = read(
            "src/main/java/com/livetv/android/ui/vod/VodPosterLoader.kt",
        )
        val loadStart = source.indexOf("    fun load(\n        siteKey: String,")
        val loadEnd = source.indexOf("    /** 当前 ImageView 上已绑定的海报目标", loadStart)
        assertTrue("缺少 poster load 方法", loadStart >= 0)
        assertTrue("缺少 poster load 边界", loadEnd > loadStart)
        val body = source.substring(loadStart, loadEnd)
        val retainIndex = body.indexOf("shouldRetainPosterInFlight(")
        val cancelIndex = body.indexOf("sharedCoordinator?.cancelToken(previous.tokenId)")
        assertTrue("必须使用在途保留策略", retainIndex >= 0)
        assertTrue("保留判断必须早于 cancelToken", cancelIndex > retainIndex)
        assertTrue(
            "保留判断必须校验 coordinator token 仍活跃",
            body.contains("sharedCoordinator?.isTokenActive(previous.tokenId)"),
        )
    }

    @Test
    fun `coordinator reports token active only while flight is queued or running`() {
        val executor = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val coordinator = VodPosterFlightCoordinator<String>(
            executor = executor,
            fetchBytes = { _, _, _ ->
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                "ok".toByteArray() to 200
            },
            diskGet = { null },
            diskPut = { _, _ -> },
            diskRemove = {},
            isCoolingDown = { false },
            markCooldown = {},
            decode = { _, _, _ -> "ok" },
            memoryPut = { _, _, _ -> },
            deliver = { sub, v, s -> sub.callback(v, s) },
        )
        try {
            coordinator.submit(1L, 10L, "k", "https://img/a.jpg", 300, 450) { _, _ -> }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(coordinator.isTokenActive(1L))
            coordinator.cancelToken(1L)
            assertFalse(coordinator.isTokenActive(1L))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }
}
