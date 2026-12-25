package com.livetv.android.domain.vod

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class VodCacheMetricsAndWarmUpTest {

    @Before
    fun setUp() {
        VodTraceRecorder.clear()
    }

    @After
    fun tearDown() {
        VodTraceRecorder.clear()
    }

    @Test
    fun `accumulates cached and network bytes and computes hitRatePercent`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 1000L)
        VodTraceRecorder.registerCacheMetricsGeneration(sid, 1)
        VodTraceRecorder.recordCacheBytes(sid, 1, cachedBytesDelta = 300_000L)
        VodTraceRecorder.recordCacheBytes(sid, 1, networkMediaBytesDelta = 100_000L)

        val metrics = VodTraceRecorder.snapshot().single().cacheMetrics
        assertEquals(300_000L, metrics.cachedBytes)
        assertEquals(100_000L, metrics.networkMediaBytes)
        assertEquals(75, metrics.hitRatePercent)
        assertTrue(metrics.hasAnyActivity)
        assertTrue(metrics.formatSummaryLine().orEmpty().contains("75%"))
    }

    @Test
    fun `generation isolation drops stale callbacks and retains bytes on same-session advance`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 1000L)
        VodTraceRecorder.registerCacheMetricsGeneration(sid, 1)
        VodTraceRecorder.recordCacheBytes(sid, 1, networkMediaBytesDelta = 200_000L)

        // 同会话递增 generation（例如重解析/切线）：保留已有字节并接受新世代
        VodTraceRecorder.registerCacheMetricsGeneration(sid, 2)
        VodTraceRecorder.recordCacheBytes(sid, 2, cachedBytesDelta = 200_000L)
        // 旧世代迟到回调必须丢弃
        VodTraceRecorder.recordCacheBytes(sid, 1, networkMediaBytesDelta = 999_999L)
        // 未知 sessionId 严禁回退写入全局活跃会话
        VodTraceRecorder.recordCacheBytes("s99999", 2, cachedBytesDelta = 888_888L)

        val metrics = VodTraceRecorder.snapshot().single().cacheMetrics
        assertEquals(200_000L, metrics.cachedBytes)
        assertEquals(200_000L, metrics.networkMediaBytes)
        assertEquals(50, metrics.hitRatePercent)
    }

    @Test
    fun `fallbackUsed marks hitRatePercent as null and shows degraded summary`() {
        val sid = VodTraceRecorder.beginSession(generation = 1, startedAtMs = 1000L)
        VodTraceRecorder.registerCacheMetricsGeneration(sid, 1)
        VodTraceRecorder.recordCacheBytes(sid, 1, cachedBytesDelta = 100_000L)
        VodTraceRecorder.recordCacheIgnored(sid, 1, isUnsetLength = true)
        VodTraceRecorder.recordCacheFallbackUsed(sid, 1)

        val metrics = VodTraceRecorder.snapshot().single().cacheMetrics
        assertNull(metrics.hitRatePercent)
        assertEquals(1, metrics.cacheIgnoredCount)
        assertEquals(1, metrics.cacheIgnoredUnsetLengthCount)
        assertTrue(metrics.fallbackUsed)
        val summary = metrics.formatSummaryLine().orEmpty()
        assertTrue(summary.contains("—"))
        assertTrue(summary.contains("已降级在线"))
        assertTrue(summary.contains("忽略 1"))
    }

    @Test
    fun `empty session hides cache summary in report`() {
        VodTraceRecorder.beginSession(generation = 1, startedAtMs = 1000L)
        val snapshot = VodTraceRecorder.snapshot().single()
        assertFalse(snapshot.cacheMetrics.hasAnyActivity)
        assertNull(snapshot.cacheMetrics.formatSummaryLine())
        val report = VodTraceRecorder.formatSanitizedReport()
        assertFalse(report.contains("缓存命中率"))
    }

    @Test
    fun `warmUpAsync triggers only from VOD entry points via decorView post`() {
        val mobileMain = File("src/main/java/com/livetv/android/ui/mobile/MobileMainActivity.kt").readText()
        val vodDetail = File("src/main/java/com/livetv/android/ui/vod/VodDetailActivity.kt").readText()
        val vodCatalog = File("src/main/java/com/livetv/android/ui/vod/VodCatalogActivity.kt").readText()
        assertTrue(mobileMain.contains("VodMediaCache.warmUpAsync(this)"))
        assertTrue(vodDetail.contains("VodMediaCache.warmUpAsync(this)"))
        assertTrue(vodCatalog.contains("VodMediaCache.warmUpAsync(this)"))
    }
}
