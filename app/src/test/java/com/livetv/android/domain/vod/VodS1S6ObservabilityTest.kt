package com.livetv.android.domain.vod

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** S1–S6 诊断脱敏字段与串联格式纯 JVM 回归单测。 */
class VodS1S6ObservabilityTest {

    @Test
    fun `hashCdnHost produces 8-char lowercase hex and never leaks raw domain`() {
        val h1 = VodTraceRecorder.hashCdnHost("cdn-east.example.com")
        val h2 = VodTraceRecorder.hashCdnHost("  CDN-EAST.EXAMPLE.COM  ")
        assertNotNull(h1)
        assertEquals(h1, h2)
        assertTrue("cdnHash 必须为 8 位小写十六进制", h1!!.matches(Regex("^[0-9a-f]{8}$")))
        assertFalse(h1.contains("example"))
        assertNull(VodTraceRecorder.hashCdnHost("  "))
        assertNull(VodTraceRecorder.hashCdnHost(null))
    }

    @Test
    fun `VodTraceRecorder rejects raw domain in cdnHash and formats S1-S6 summary fields`() {
        VodTraceRecorder.clear()
        val sid = VodTraceRecorder.beginSession(generation = 3, startedAtMs = 1_000L)
        val validHash = VodTraceRecorder.hashCdnHost("cdn1.video.example.com")!!

        // S1/S3 跨站搜索与匹配摘要
        VodTraceRecorder.record(
            stage = VodTraceStage.B,
            sessionId = sid,
            generation = 3,
            siteKey = "ikanbot",
            droppedReason = "year_mismatch",
            count = 12,
            matchedCount = 0,
            durationMs = 310L,
            timestampMs = 1_310L,
        )
        // S4 解析成功摘要
        VodTraceRecorder.record(
            stage = VodTraceStage.C,
            sessionId = sid,
            generation = 3,
            siteKey = "ncat22",
            errorClass = "ok",
            count = 3,
            cacheHit = true,
            durationMs = 85L,
            timestampMs = 1_395L,
        )
        // S5 首包 CDN 短哈希（同时尝试注入非法原始域名应被白名单丢弃）
        VodTraceRecorder.record(
            stage = VodTraceStage.D,
            sessionId = sid,
            generation = 3,
            siteKey = "ncat22",
            cacheHit = false,
            cdnHash = validHash,
            durationMs = 120L,
            timestampMs = 1_515L,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.D,
            sessionId = sid,
            generation = 3,
            siteKey = "ncat22",
            cdnHash = "raw-domain.example.com",
            timestampMs = 1_520L,
        )

        val report = VodTraceRecorder.formatSanitizedReport()
        assertTrue(report.contains("count=12 matched=0"))
        assertTrue(report.contains("count=3 cacheHit=true"))
        assertTrue(report.contains("cdnHash=$validHash"))
        assertFalse("报告中严禁出现原始域名", report.contains("raw-domain.example.com"))
    }

    @Test
    fun `VodTtffRecorder emits sid, gen, and S6 switch and watchdog fields`() {
        val logs = ArrayList<String>()
        val sink = object : LogSink {
            override fun d(tag: LogTag, msg: () -> String) {}
            override fun i(tag: LogTag, msg: () -> String) { logs += msg() }
            override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) {}
            override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) {}
        }
        val recorder = VodTtffRecorder(logSink = sink, clockMs = { 1000L }, clickAtMs = 1000L)
        recorder.bindSession("s7", 4L)
        recorder.onPlayerPageShown(1050L)
        recorder.onFirstCandidate("优选线路", fromCache = false, nowMs = 1400L)
        recorder.onMediaUrlResolved(1650L)
        recorder.onFirstFrameRendered(
            nowMs = 2100L,
            lineSwitchCount = 1,
            siteSwitchCount = 1,
            watchdogFired = true,
        )

        assertTrue(logs.all { it.contains("sid=s7 gen=4") })
        val summary = logs.last()
        assertTrue(summary.contains("lineSwitches=1"))
        assertTrue(summary.contains("siteSwitches=1"))
        assertTrue(summary.contains("watchdog=true"))
    }
}
