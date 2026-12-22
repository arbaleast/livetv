package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 短期负缓存纯 Kotlin JVM 单测：验证 siteKey+lineId 键约束、单调时钟 TTL、容量上限、
 * 写入边界（防误杀）与主动清除。
 */
class VodLineNegativeCacheTest {

    @Test
    fun `key rejects blank values and signed urls or query strings`() {
        assertThrows(IllegalArgumentException::class.java) {
            VodLineNegativeKey("", "p1:s1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodLineNegativeKey("ikanbot", "")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodLineNegativeKey("ncat22", "https://cdn.example.test/live.m3u8?token=abc")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodLineNegativeKey("ncat22", "line1?sign=xyz")
        }
    }

    @Test
    fun `deterministic failures are cached and expire by monotonic clock ttl`() {
        var nowMs = 10_000L
        val cache = VodLineNegativeCache(clockMs = { nowMs }, ttlMs = 30_000L, maxEntries = 8)

        assertTrue(
            cache.recordFailure(
                siteKey = "ikanbot",
                lineId = "p1:s1",
                error = VodSiteError.HttpStatus(404, VodRequestStage.MEDIA),
            ),
        )
        assertTrue(cache.isNegative("ikanbot", "p1:s1"))
        assertFalse(cache.isNegative("ikanbot", "p2:s1"))
        assertFalse(cache.isNegative("ncat22", "p1:s1"))

        nowMs += 29_999L
        assertTrue(cache.isNegative("ikanbot", "p1:s1"))

        nowMs += 1L
        assertFalse("到达 TTL 后必须自动失效", cache.isNegative("ikanbot", "p1:s1"))
        assertEquals(0, cache.size())
    }

    @Test
    fun `network dns timeout and user cancel never write to negative cache`() {
        val cache = VodLineNegativeCache(clockMs = { 1_000L }, ttlMs = 60_000L)

        assertFalse(cache.recordFailure("ikanbot", "p1:s1", VodSiteError.NetworkUnavailable))
        assertFalse(cache.recordFailure("ikanbot", "p1:s1", VodSiteError.Timeout(VodRequestStage.MEDIA)))
        assertFalse(cache.recordFailure("ikanbot", "p1:s1", VodSiteError.SignedUrlExpired))
        assertFalse(
            cache.recordFailure(
                "ikanbot",
                "p1:s1",
                VodSiteError.HttpStatus(403, VodRequestStage.MEDIA),
                userCancelled = true,
            ),
        )
        assertFalse(cache.isNegative("ikanbot", "p1:s1"))
        assertEquals(0, cache.size())
    }

    @Test
    fun `deterministic 403 410 contract mismatch and geo blocked are cached`() {
        val cache = VodLineNegativeCache(clockMs = { 1_000L }, ttlMs = 60_000L)
        listOf(
            "l1" to VodSiteError.HttpStatus(403, VodRequestStage.MEDIA),
            "l2" to VodSiteError.HttpStatus(410, VodRequestStage.MEDIA),
            "l3" to VodSiteError.ContractMismatch(VodRequestStage.MEDIA, "playlist"),
            "l4" to VodSiteError.GeoOrRoleBlocked,
        ).forEach { (lineId, err) ->
            assertTrue("确定性失效 $err 应写入负缓存", cache.recordFailure("ncat22", lineId, err))
            assertTrue(cache.isNegative("ncat22", lineId))
        }
    }

    @Test
    fun `invalidate line and invalidate site clear entries immediately`() {
        val cache = VodLineNegativeCache(clockMs = { 1_000L }, ttlMs = 60_000L)
        val err = VodSiteError.HttpStatus(404, VodRequestStage.MEDIA)
        cache.recordFailure("ikanbot", "p1:s1", err)
        cache.recordFailure("ikanbot", "p2:s1", err)
        cache.recordFailure("ncat22", "p1:s1", err)

        cache.invalidate("ikanbot", "p1:s1")
        assertFalse(cache.isNegative("ikanbot", "p1:s1"))
        assertTrue(cache.isNegative("ikanbot", "p2:s1"))

        cache.invalidateSite("ikanbot")
        assertFalse(cache.isNegative("ikanbot", "p2:s1"))
        assertTrue(cache.isNegative("ncat22", "p1:s1"))
    }

    @Test
    fun `capacity limit evicts oldest entry`() {
        var nowMs = 1_000L
        val cache = VodLineNegativeCache(clockMs = { nowMs }, ttlMs = 60_000L, maxEntries = 2)
        val err = VodSiteError.HttpStatus(410, VodRequestStage.MEDIA)

        cache.recordFailure("ikanbot", "l1", err)
        nowMs += 10L
        cache.recordFailure("ikanbot", "l2", err)
        nowMs += 10L
        cache.recordFailure("ikanbot", "l3", err)

        assertFalse("超容后应淘汰最旧条目", cache.isNegative("ikanbot", "l1"))
        assertTrue(cache.isNegative("ikanbot", "l2"))
        assertTrue(cache.isNegative("ikanbot", "l3"))
        assertEquals(2, cache.size())
    }
}
