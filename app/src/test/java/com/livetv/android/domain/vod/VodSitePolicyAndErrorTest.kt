package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VodSitePolicyAndErrorTest {

    @Test
    fun `403 classification covers signed url budget and non media stages`() {
        assertEquals(
            VodSiteError.SignedUrlExpired,
            classifyHttp403(
                stage = VodRequestStage.MEDIA,
                isSignedUrl = true,
                alreadyRefetched = false,
            ),
        )
        assertEquals(
            VodSiteError.GeoOrRoleBlocked,
            classifyHttp403(
                stage = VodRequestStage.MEDIA,
                isSignedUrl = true,
                alreadyRefetched = true,
            ),
        )
        assertEquals(
            VodSiteError.GeoOrRoleBlocked,
            classifyHttp403(
                stage = VodRequestStage.MEDIA,
                isSignedUrl = false,
                alreadyRefetched = false,
            ),
        )
        assertEquals(
            VodSiteError.HttpStatus(403, VodRequestStage.DETAIL),
            classifyHttp403(
                stage = VodRequestStage.DETAIL,
                isSignedUrl = true,
                alreadyRefetched = false,
            ),
        )
    }

    @Test
    fun `request policy container requires matching stage and empty media poster headers`() {
        val defaultPolicies = VodSiteRequestPolicies()
        assertEquals(VodRequestStage.CATALOG, defaultPolicies.policyFor(VodRequestStage.CATALOG).stage)
        assertEquals(VodRequestStage.DETAIL, defaultPolicies.policyFor(VodRequestStage.DETAIL).stage)
        assertEquals(VodRequestStage.RESOLVE, defaultPolicies.policyFor(VodRequestStage.RESOLVE).stage)
        assertEquals(VodRequestStage.PLAYBACK_PAGE, defaultPolicies.policyFor(VodRequestStage.PLAYBACK_PAGE).stage)
        assertEquals(VodRequestStage.MEDIA, defaultPolicies.policyFor(VodRequestStage.MEDIA).stage)
        assertEquals(VodRequestStage.POSTER, defaultPolicies.policyFor(VodRequestStage.POSTER).stage)
        assertTrue(defaultPolicies.all.size == 6)

        assertThrows(IllegalArgumentException::class.java) {
            VodSiteRequestPolicies(
                catalog = VodRequestPolicy(VodRequestStage.DETAIL),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodSiteRequestPolicies(
                media = VodRequestPolicy(
                    stage = VodRequestStage.MEDIA,
                    siteHeaders = mapOf("Referer" to "https://alpha.example.test/"),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodSiteRequestPolicies(
                poster = VodRequestPolicy(
                    stage = VodRequestStage.POSTER,
                    siteHeaders = mapOf("Cookie" to "a=b"),
                ),
            )
        }
    }

    @Test
    fun `site header policy requires exact host and never uses suffix or wildcard`() {
        val endpoint = VodSiteEndpointConfig(
            baseUrl = "https://alpha.example.test",
            exactSiteHeaderHosts = setOf("alpha.example.test"),
        )
        val policy = VodRequestPolicy(
            stage = VodRequestStage.CATALOG,
            siteHeaders = mapOf("Referer" to "https://alpha.example.test/"),
        )

        assertEquals(
            policy.siteHeaders,
            VodRequestHeaderPolicy.headersFor(
                policy,
                endpoint,
                "https://alpha.example.test/list",
            ),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policy,
                endpoint,
                "https://sub.alpha.example.test/list",
            ).isEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policy,
                endpoint,
                "https://example.test/list",
            ).isEmpty(),
        )

        val suffixLikeEndpoint = VodSiteEndpointConfig(
            baseUrl = "https://example.test",
            exactSiteHeaderHosts = setOf(".example.test", "*.example.test", "example.test"),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policy,
                suffixLikeEndpoint,
                "https://api.example.test/list",
            ).isEmpty(),
        )
        assertEquals(
            policy.siteHeaders,
            VodRequestHeaderPolicy.headersFor(
                policy,
                suffixLikeEndpoint,
                "https://example.test/list",
            ),
        )
    }

    @Test
    fun `media and poster stages always clear site headers`() {
        val endpoint = VodSiteEndpointConfig(
            baseUrl = "https://media.example.test",
            exactSiteHeaderHosts = setOf("media.example.test"),
        )
        val mediaPolicy = VodRequestPolicy(
            stage = VodRequestStage.MEDIA,
            siteHeaders = mapOf("Referer" to "https://media.example.test/"),
        )
        val posterPolicy = VodRequestPolicy(
            stage = VodRequestStage.POSTER,
            siteHeaders = mapOf("Referer" to "https://media.example.test/"),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                mediaPolicy,
                endpoint,
                "https://media.example.test/1.m3u8",
            ).isEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                posterPolicy,
                endpoint,
                "https://media.example.test/1.jpg",
            ).isEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies = VodSiteRequestPolicies(),
                endpoint = endpoint,
                url = "https://media.example.test/1.m3u8",
                stage = VodRequestStage.MEDIA,
            ).isEmpty(),
        )
    }

    @Test
    fun `circuit breaker ignores prefiltered failures and opens by threshold`() {
        val breaker = VodCircuitBreaker(failureThreshold = 2)
        val layer = VodCircuitLayer.CATALOG_SITE
        val key = "alpha"

        breaker.recordFailure(layer, key, VodSiteError.NetworkUnavailable)
        breaker.recordFailure(layer, key, VodSiteError.Timeout(VodRequestStage.CATALOG))
        breaker.recordCancellation(layer, key)
        assertFalse(breaker.isOpen(layer, key))
        assertEquals(0, breaker.consecutiveFailures(layer, key))

        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(500, VodRequestStage.CATALOG))
        assertFalse(breaker.isOpen(layer, key))
        assertEquals(1, breaker.consecutiveFailures(layer, key))

        breaker.recordFailure(layer, key, VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "title"))
        assertTrue(breaker.isOpen(layer, key))
    }

    @Test
    fun `circuit breaker requires explicit half open probe to close`() {
        val breaker = VodCircuitBreaker(failureThreshold = 1)
        val layer = VodCircuitLayer.PLAYBACK_PROVIDER
        val key = "p1"
        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(502, VodRequestStage.RESOLVE))
        assertTrue(breaker.isOpen(layer, key))

        // 打开后普通成功不能自动关闭，必须显式申请一次半开探测。
        breaker.recordSuccess(layer, key)
        assertTrue(breaker.isOpen(layer, key))
        assertFalse(breaker.tryHalfOpenProbe(layer, key).not())

        assertFalse(breaker.tryHalfOpenProbe(layer, key))
        assertTrue(breaker.isHalfOpenProbeInFlight(layer, key))

        // 取消探测不计数，但释放探测资格。
        breaker.recordCancellation(layer, key)
        assertFalse(breaker.isHalfOpenProbeInFlight(layer, key))
        assertTrue(breaker.tryHalfOpenProbe(layer, key))
        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(503, VodRequestStage.RESOLVE))
        assertTrue(breaker.isOpen(layer, key))

        assertTrue(breaker.tryHalfOpenProbe(layer, key))
        breaker.recordSuccess(layer, key)
        assertFalse(breaker.isOpen(layer, key))
        assertEquals(0, breaker.consecutiveFailures(layer, key))
        assertFalse(breaker.tryHalfOpenProbe(layer, key))
    }

    @Test
    fun `prefiltered timeout releases half open probe without closing or counting`() {
        val breaker = VodCircuitBreaker(failureThreshold = 1)
        val layer = VodCircuitLayer.SIGNED_SESSION
        val key = "session"
        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(502, VodRequestStage.RESOLVE))
        assertTrue(breaker.isOpen(layer, key))
        assertEquals(1, breaker.consecutiveFailures(layer, key))

        assertTrue(breaker.tryHalfOpenProbe(layer, key))
        breaker.recordFailure(layer, key, VodSiteError.Timeout(VodRequestStage.RESOLVE))

        assertTrue(breaker.isOpen(layer, key))
        assertEquals(1, breaker.consecutiveFailures(layer, key))
        assertFalse(breaker.isHalfOpenProbeInFlight(layer, key))
        assertTrue(breaker.tryHalfOpenProbe(layer, key))
    }

    @Test
    fun `prefiltered network unavailable releases half open probe for retry`() {
        val breaker = VodCircuitBreaker(failureThreshold = 1)
        val layer = VodCircuitLayer.PLAYBACK_PROVIDER
        val key = "provider"
        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(502, VodRequestStage.RESOLVE))
        assertTrue(breaker.isOpen(layer, key))

        assertTrue(breaker.tryHalfOpenProbe(layer, key))
        breaker.recordFailure(layer, key, VodSiteError.NetworkUnavailable)

        assertTrue(breaker.isOpen(layer, key))
        assertEquals(1, breaker.consecutiveFailures(layer, key))
        assertFalse(breaker.isHalfOpenProbeInFlight(layer, key))
        assertTrue(breaker.tryHalfOpenProbe(layer, key))
    }

    @Test
    fun `non prefiltered probe failure keeps open and releases probe for retry`() {
        val breaker = VodCircuitBreaker(failureThreshold = 1)
        val layer = VodCircuitLayer.CATALOG_SITE
        val key = "alpha"
        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(502, VodRequestStage.CATALOG))
        assertTrue(breaker.isOpen(layer, key))

        assertTrue(breaker.tryHalfOpenProbe(layer, key))
        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(503, VodRequestStage.CATALOG))

        assertTrue(breaker.isOpen(layer, key))
        assertEquals(1, breaker.consecutiveFailures(layer, key))
        assertFalse(breaker.isHalfOpenProbeInFlight(layer, key))
        assertTrue(breaker.tryHalfOpenProbe(layer, key))
    }

    @Test
    fun `explicit half open probe release allows another probe`() {
        val breaker = VodCircuitBreaker(failureThreshold = 1)
        val layer = VodCircuitLayer.SIGNED_SESSION
        val key = "session-release"
        breaker.recordFailure(layer, key, VodSiteError.HttpStatus(502, VodRequestStage.RESOLVE))
        assertTrue(breaker.isOpen(layer, key))

        assertTrue(breaker.tryHalfOpenProbe(layer, key))
        assertTrue(breaker.isHalfOpenProbeInFlight(layer, key))
        breaker.releaseHalfOpenProbe(layer, key)

        assertTrue(breaker.isOpen(layer, key))
        assertFalse(breaker.isHalfOpenProbeInFlight(layer, key))
        assertTrue(breaker.tryHalfOpenProbe(layer, key))
        breaker.recordSuccess(layer, key)
        assertFalse(breaker.isOpen(layer, key))
    }

    @Test
    fun `circuit breaker layers are independent and success resets closed count`() {
        val breaker = VodCircuitBreaker(failureThreshold = 2)
        breaker.recordFailure(VodCircuitLayer.SIGNED_SESSION, "key", VodSiteError.NoTrustedMatch)
        breaker.recordFailure(VodCircuitLayer.SIGNED_SESSION, "key", VodSiteError.EmptyPlayableSources)
        assertTrue(breaker.isOpen(VodCircuitLayer.SIGNED_SESSION, "key"))
        assertFalse(breaker.isOpen(VodCircuitLayer.PLAYBACK_PROVIDER, "key"))
        assertFalse(breaker.isOpen(VodCircuitLayer.CATALOG_SITE, "key"))

        val other = VodCircuitBreaker(failureThreshold = 2)
        other.recordFailure(VodCircuitLayer.CATALOG_SITE, "alpha", VodSiteError.NoTrustedMatch)
        assertEquals(1, other.consecutiveFailures(VodCircuitLayer.CATALOG_SITE, "alpha"))
        other.recordSuccess(VodCircuitLayer.CATALOG_SITE, "alpha")
        assertEquals(0, other.consecutiveFailures(VodCircuitLayer.CATALOG_SITE, "alpha"))
        assertNotNull(VodSiteError.TlsOrSafetyReject("rejected"))
    }
}
