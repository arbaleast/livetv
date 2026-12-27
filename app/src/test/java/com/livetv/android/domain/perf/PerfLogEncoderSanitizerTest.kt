package com.livetv.android.domain.perf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日志脱敏守卫：构造携带签名 query、会话参数、Header 凭据与异常频道名的输入，
 * 断言最终单行日志不泄露任何凭据、查询串、Fragment 或完整原始 URL。
 */
class PerfLogEncoderSanitizerTest {

    private fun snapshot(channel: String) = PerfSnapshot(
        sessionId = 1,
        traceId = 42L,
        engine = PerfEngine.NATIVE,
        channelId = channel,
        status = SessionStatus.COMPLETE,
        metrics = PerfMetrics(
            selfHealEvents = mapOf("http403" to 2, "adMute" to 1),
        ),
        firstFrameMs = 100L,
    )

    @Test
    fun `encoded log strips credentials query fragment and header values`() {
        val hostileUrl = "https://cdn.example.com/live/stream.m3u8" +
            "?token=SECRET123&sign=SIGVAL&did=DEV1&npuk=NPK1#FRAGMENT"
        val headers = mapOf(
            "Cookie" to "session=abc123",
            "Authorization" to "Bearer SECRET_TOKEN",
        )
        val line = PerfLogEncoder.encode(
            "resolve",
            "source_ok",
            snapshot("mgtv:822501;bad=char"),
            hostileUrl,
            headers,
            1234L,
        )

        assertFalse(line.contains("SECRET123"))
        assertFalse(line.contains("SIGVAL"))
        assertFalse(line.contains("DEV1"))
        assertFalse(line.contains("NPK1"))
        assertFalse(line.contains("FRAGMENT"))
        assertFalse(line.contains("token="))
        assertFalse(line.contains("sign="))
        assertFalse(line.contains("abc123"))
        assertFalse(line.contains("SECRET_TOKEN"))
        assertFalse(line.contains("Bearer"))
        assertFalse(line.contains("bad=char"))

        assertFalse(line.contains(".m3u8"))
        assertTrue(line.contains("url=https://cdn.example.com/<redacted> "))
        assertTrue(line.contains("headers(2): [Authorization, Cookie]"))
        assertTrue(line.contains("channel=mgtv:822501_bad_char"))
        assertTrue(line.contains("self_heal_events=adMute:1,http403:2"))
    }

    @Test
    fun `null empty and invalid urls use placeholders`() {
        val base = snapshot("ch")
        assertTrue(PerfLogEncoder.encode("x", "y", base, null).contains("url=<none>"))
        assertTrue(PerfLogEncoder.encode("x", "y", base, "   ").contains("url=<empty>"))
        assertTrue(PerfLogEncoder.encode("x", "y", base, "not a url").contains("url=<invalid-url>"))
    }

    @Test
    fun `category and event tokens are normalized to symbols`() {
        val line = PerfLogEncoder.encode(
            "resolve;drop=table",
            "source=ok",
            snapshot("ch"),
        )
        assertFalse(line.contains("drop=table"))
        assertFalse(line.contains("source=ok"))
        assertTrue(line.startsWith("resolve_drop_table "))
        assertTrue(line.contains("event=source_ok"))
    }

    @Test
    fun `active status is omitted while terminal status is written`() {
        val active = PerfLogEncoder.encode("x", "y", snapshot("ch").copy(status = SessionStatus.ACTIVE))
        assertFalse(active.contains("status="))
        val aborted = PerfLogEncoder.encode("x", "y", snapshot("ch").copy(status = SessionStatus.ABORTED))
        assertTrue(aborted.contains("status=aborted"))
    }
}
