package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodCircuitBreakerCleanupTest {

    @Test
    fun `closed success removes the tracked key instead of leaving a zero state`() {
        val breaker = VodCircuitBreaker(failureThreshold = 2)
        val layer = VodCircuitLayer.CATALOG_SITE
        val key = "site-a"

        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(500, VodRequestStage.CATALOG))
        assertEquals(1, breaker.trackedStateCount())
        assertFalse(breaker.isOpen(layer, key))

        breaker.recordSuccess(layer, key)

        assertEquals(0, breaker.trackedStateCount())
        assertEquals(0, breaker.consecutiveFailures(layer, key))
        assertFalse(breaker.isOpen(layer, key))
        assertFalse(breaker.isHalfOpenProbeInFlight(layer, key))
    }

    @Test
    fun `success without any prior state does not create a key`() {
        val breaker = VodCircuitBreaker(failureThreshold = 2)

        breaker.recordSuccess(VodCircuitLayer.SIGNED_SESSION, "session-a")

        assertEquals(0, breaker.trackedStateCount())
        assertFalse(breaker.isOpen(VodCircuitLayer.SIGNED_SESSION, "session-a"))
    }

    @Test
    fun `open and half open recovery semantics remain unchanged`() {
        val breaker = VodCircuitBreaker(failureThreshold = 1)
        val layer = VodCircuitLayer.PLAYBACK_PROVIDER
        val key = "provider-a"

        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(500, VodRequestStage.RESOLVE))
        assertTrue(breaker.isOpen(layer, key))
        assertEquals(1, breaker.trackedStateCount())

        // Open 态的成功不会自行关闭，也不会删除状态。
        breaker.recordSuccess(layer, key)
        assertTrue(breaker.isOpen(layer, key))
        assertEquals(1, breaker.trackedStateCount())

        assertTrue(breaker.tryHalfOpenProbe(layer, key))
        assertTrue(breaker.isHalfOpenProbeInFlight(layer, key))
        breaker.recordSuccess(layer, key)
        assertFalse(breaker.isOpen(layer, key))
        assertFalse(breaker.isHalfOpenProbeInFlight(layer, key))
        assertEquals(0, breaker.trackedStateCount())
    }

    @Test
    fun `failed half open probe remains open until a later successful probe`() {
        val breaker = VodCircuitBreaker(failureThreshold = 1)
        val layer = VodCircuitLayer.SIGNED_SESSION
        val key = "session-a"

        breaker.recordFailure(layer, key, VodSiteError.SignedUrlExpired)
        assertTrue(breaker.isOpen(layer, key))
        assertTrue(breaker.tryHalfOpenProbe(layer, key))
        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(403, VodRequestStage.MEDIA))
        assertTrue(breaker.isOpen(layer, key))
        assertFalse(breaker.isHalfOpenProbeInFlight(layer, key))
        assertEquals(1, breaker.trackedStateCount())

        // 预过滤错误释放占用但不计失败、不关闭。
        assertTrue(breaker.tryHalfOpenProbe(layer, key))
        breaker.recordFailure(layer, key, VodSiteError.Timeout(VodRequestStage.MEDIA))
        assertTrue(breaker.isOpen(layer, key))
        assertFalse(breaker.isHalfOpenProbeInFlight(layer, key))
        assertEquals(1, breaker.trackedStateCount())
    }
}
