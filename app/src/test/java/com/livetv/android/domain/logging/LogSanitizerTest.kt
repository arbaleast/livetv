package com.livetv.android.domain.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LogSanitizerTest {

    @Test
    fun `sanitizeUrl strips MGTV signing query params and preserves scheme host path`() {
        val raw = "https://pwlp.bz.mgtv.com/v1/live/source?cameraId=287&did=abc123&deviceId=abc123&token=secret&_t=1700000000&npuk=node1&vf=v1&sign=DEADBEEF"
        val sanitized = LogSanitizer.sanitizeUrl(raw)
        assertEquals("https://pwlp.bz.mgtv.com/v1/live/source", sanitized)
        assertFalse(sanitized.contains("sign="))
        assertFalse(sanitized.contains("did="))
        assertFalse(sanitized.contains("token="))
        assertFalse(sanitized.contains("npuk="))
    }

    @Test
    fun `sanitizeUrl strips query and fragment from redirect Location`() {
        val location = "http://hlsal-test.qing.mgtv.com/nn_live/nn_x64/playlist.m3u8?auth=xyz&t=123#frag"
        assertEquals(
            "http://hlsal-test.qing.mgtv.com/nn_live/nn_x64/playlist.m3u8",
            LogSanitizer.sanitizeUrl(location),
        )
    }

    @Test
    fun `sanitizeUrl handles null blank and invalid urls safely without leaking query`() {
        assertEquals("<none>", LogSanitizer.sanitizeUrl(null))
        assertEquals("<empty>", LogSanitizer.sanitizeUrl("   "))
        assertEquals("<invalid-url>", LogSanitizer.sanitizeUrl("not a url?token=secret"))
        assertEquals("<invalid-url>", LogSanitizer.sanitizeUrl("/relative/path?sign=123"))
    }

    @Test
    fun `sanitizeHeaders outputs sorted key names and count without values`() {
        val headers = mapOf(
            "Cookie" to "session=secret_cookie_value",
            "Authorization" to "Bearer secret_token",
            "Referer" to "https://www.mgtv.com/",
        )
        val result = LogSanitizer.sanitizeHeaders(headers)
        assertEquals("headers(3): [Authorization, Cookie, Referer]", result)
        assertFalse(result.contains("secret_cookie_value"))
        assertFalse(result.contains("secret_token"))
        assertFalse(result.contains("www.mgtv.com"))
    }

    @Test
    fun `sanitizeHeaders handles empty map`() {
        assertEquals("headers(0): []", LogSanitizer.sanitizeHeaders(emptyMap()))
    }
}
