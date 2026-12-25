package com.livetv.android.domain.vod

import com.livetv.android.domain.stream.StreamResolveError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** C 阶段失败归因码：固定白名单、诊断字段优先、HTTP 状态码保真。 */
class VodFailureTraceCodesTest {

    private val codeRegex = Regex("^[A-Za-z][A-Za-z0-9_:-]{0,39}$")

    @Test
    fun `failure trace class prefers explicit detail code over generic error`() {
        val aggregated = VodResolveResult.Failure(
            error = StreamResolveError.UNSUPPORTED_SOURCE,
            message = "playback page requires aggregate sources",
            detailCode = "aggregate_required",
        )
        assertEquals("aggregate_required", aggregated.traceErrorClass())

        val forbidden = VodResolveResult.Failure(
            error = StreamResolveError.HTTP_FORBIDDEN,
            httpCode = 200,
            detailCode = "safety_rejected",
        )
        assertEquals("safety_rejected", forbidden.traceErrorClass())
        assertEquals(200, forbidden.httpCodeOrNull())

        val plain = VodResolveResult.Failure(StreamResolveError.HTTP_RATE_LIMITED)
        assertEquals("http_rate_limited", plain.traceErrorClass())
        assertEquals(null, plain.httpCodeOrNull())
    }

    @Test
    fun `site errors keep http code and refined class without leaking`() {
        val cases = listOf(
            Triple(VodSiteError.HttpStatus(401, VodRequestStage.RESOLVE), 401, "auth_unavailable"),
            Triple(VodSiteError.HttpStatus(403, VodRequestStage.RESOLVE), 403, "http_forbidden"),
            Triple(VodSiteError.HttpStatus(404, VodRequestStage.RESOLVE), 404, "http_not_found"),
            Triple(VodSiteError.HttpStatus(429, VodRequestStage.RESOLVE), 429, "http_429"),
            Triple(VodSiteError.HttpStatus(500, VodRequestStage.RESOLVE), 500, "http_5xx"),
            Triple(VodSiteError.HttpStatus(503, VodRequestStage.RESOLVE), 503, "http_5xx"),
        )
        for ((error, expectedHttp, expectedClass) in cases) {
            assertEquals(expectedHttp, error.httpCodeOrNull())
            assertEquals(expectedClass, error.traceErrorClass())
            assertTrue(codeRegex.matches(error.traceErrorClass()))
        }
        assertEquals(
            "safety_rejected",
            VodSiteError.TlsOrSafetyReject("secret-upstream-url").traceErrorClass(),
        )
        assertEquals(
            "contract_mismatch",
            VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "secret-field").traceErrorClass(),
        )
        assertEquals("geo_or_role_blocked", VodSiteError.GeoOrRoleBlocked.traceErrorClass())
        assertEquals("empty_source", VodSiteError.EmptyPlayableSources.traceErrorClass())
        assertEquals(null, VodSiteError.NetworkUnavailable.httpCodeOrNull())
    }

    @Test
    fun `all trace class outputs match recorder code shape without upstream text`() {
        val codes = StreamResolveError.values().map { it.traceErrorClass() } + listOf(
            "contract_mismatch",
            "geo_or_role_blocked",
            "safety_rejected",
            "aggregate_required",
            VodSiteError.HttpStatus(418, VodRequestStage.RESOLVE).traceErrorClass(),
            VodSiteError.HttpStatus(599, VodRequestStage.RESOLVE).traceErrorClass(),
            VodResolveResult.Failure(
                error = StreamResolveError.UNSUPPORTED_SOURCE,
                message = "upstream free-form text",
                detailCode = "aggregate_required",
            ).traceErrorClass(),
        )
        for (code in codes) {
            assertTrue("bad trace code: $code", codeRegex.matches(code))
        }
    }
}
