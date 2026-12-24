package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VOD 起播诊断事件流纯 JVM 单测：
 * 覆盖 4 行上限、旧世代丢弃、同请求切源保留前序失败、首帧锁定、
 * 音/视频/未知轨道分类、双缓存区分及 URL/Token 脱敏防护。
 */
class VodStartupDiagnosticsTest {

    @Test
    fun `buffer keeps at most 4 lines and drops stale generation events`() {
        val buffer = VodStartupDiagnosticBuffer(maxLines = 4)
        buffer.startSession(10L)

        // 旧世代事件必须被丢弃
        assertFalse(buffer.append(VodStartupEvent.LookupStarted(9L, listOf("优选线路"))))
        assertTrue(buffer.lines().isEmpty())

        assertTrue(buffer.append(VodStartupEvent.LookupStarted(10L, listOf("优选线路", "高速线路"))))
        assertTrue(buffer.append(VodStartupEvent.SiteLookupCompleted(10L, "优选线路", true, 120L)))
        assertTrue(buffer.append(VodStartupEvent.CandidateFound(10L, "优选线路", "优选线路 · gsm3u8", 125L, candidateCacheHit = false)))
        assertTrue(buffer.append(VodStartupEvent.MediaResolveCompleted(10L, 42L, sessionCacheHit = true)))
        assertTrue(buffer.append(VodStartupEvent.HlsManifestLoaded(10L, 380L)))

        // 超过 4 行自动滚动淘汰最早行
        assertEquals(4, buffer.lines().size)
        assertFalse(buffer.lines().first().contains("正在并发检索"))
        assertTrue(buffer.lines().last().contains("HLS 清单响应完成 (380ms)"))

        // 同一请求内重复的 HlsManifestLoaded 被忽略
        assertFalse(buffer.append(VodStartupEvent.HlsManifestLoaded(10L, 999L)))
    }

    @Test
    fun `failover preserves prior history and first frame locks further startup logs`() {
        val buffer = VodStartupDiagnosticBuffer(maxLines = 4)
        buffer.startSession(2L)

        assertTrue(buffer.append(VodStartupEvent.CandidateFound(2L, "优选线路", "优选线路", 100L, candidateCacheHit = true)))
        assertTrue(buffer.append(VodStartupEvent.FailoverTriggered(2L, "HTTP_403", "高速线路")))
        assertTrue(buffer.append(VodStartupEvent.DecoderInitialized(2L, "c2.qti.avc.decoder", 95L)))
        assertTrue(buffer.append(VodStartupEvent.FirstFrameRendered(2L)))

        assertTrue(buffer.firstFrameLocked)
        assertTrue(buffer.lines().any { it.contains("切换备用源 (HTTP_403) → 高速线路") })
        assertTrue(buffer.lines().last().contains("首帧渲染完成"))

        // 首帧后不再追加任何启动日志
        assertFalse(buffer.append(VodStartupEvent.MediaDataLoaded(2L, VodMediaTrackKind.VIDEO, 1024_000L, 500L)))
        assertEquals(4, buffer.lines().size)
    }

    @Test
    fun `distinguishes candidate cache vs session cache and formats video audio unknown tracks`() {
        val candidateCached = VodStartupDiagnosticFormatter.format(
            VodStartupEvent.CandidateFound(1L, "优选线路", "优选线路 · gsm3u8", 15L, candidateCacheHit = true),
        )
        assertTrue(candidateCached.contains("已找到候选：优选线路 · gsm3u8 (15ms) · 候选缓存"))
        assertFalse("不得把候选找到误写为已连接", candidateCached.contains("已连接"))

        val sessionCached = VodStartupDiagnosticFormatter.format(
            VodStartupEvent.MediaResolveCompleted(1L, 8L, sessionCacheHit = true),
        )
        assertEquals("媒体地址解析成功 (8ms) · 解析缓存命中", sessionCached)

        val videoLine = VodStartupDiagnosticFormatter.format(
            VodStartupEvent.MediaDataLoaded(1L, VodMediaTrackKind.VIDEO, 2L * 1024L * 1024L, 1200L),
        )
        assertEquals("首个视频媒体数据加载完成 (2.00MB, 1200ms)", videoLine)

        val audioLine = VodStartupDiagnosticFormatter.format(
            VodStartupEvent.MediaDataLoaded(1L, VodMediaTrackKind.AUDIO, 256L * 1024L, 300L),
        )
        assertEquals("首个音频媒体数据加载完成 (256KB, 300ms)", audioLine)

        val unknownLine = VodStartupDiagnosticFormatter.format(
            VodStartupEvent.MediaDataLoaded(1L, VodMediaTrackKind.UNKNOWN, 512L, 80L),
        )
        assertEquals("首个媒体数据加载完成 (512B, 80ms)", unknownLine)
    }

    @Test
    fun `formatter strips any url or token shaped text as defense in depth`() {
        val poisoned = VodStartupDiagnosticFormatter.format(
            VodStartupEvent.CandidateFound(
                generation = 1L,
                siteLabel = "https://evil.example/play?token=secret",
                sourceLabel = "https://cdn.example.test/index.m3u8?token=abc",
                elapsedMs = 50L,
                candidateCacheHit = false,
            ),
        )
        assertFalse(poisoned.contains("://"))
        assertFalse(poisoned.contains("token="))
        assertFalse(poisoned.contains("secret"))
        assertTrue(poisoned.contains("自动线路"))
    }

    @Test
    fun `deduplicates consecutive MediaResolveCompleted unless FailoverTriggered occurs`() {
        val buffer = VodStartupDiagnosticBuffer(maxLines = 4)
        buffer.startSession(5L)

        assertTrue(buffer.append(VodStartupEvent.MediaResolveCompleted(5L, 1200L, sessionCacheHit = false)))
        // 同一轮起播未切源，重复的 MediaResolveCompleted 必须被去重
        assertFalse(buffer.append(VodStartupEvent.MediaResolveCompleted(5L, 3L, sessionCacheHit = true)))
        assertEquals(1, buffer.lines().size)

        // 显式切源后允许记录新一轮 MediaResolveCompleted
        assertTrue(buffer.append(VodStartupEvent.FailoverTriggered(5L, "SWITCH_SOURCE", "高速线路")))
        assertTrue(buffer.append(VodStartupEvent.MediaResolveCompleted(5L, 45L, sessionCacheHit = false)))
        assertEquals(3, buffer.lines().size)
    }

    @Test
    fun `explicit attempt after first frame preserves history and locks again on next first frame`() {
        val buffer = VodStartupDiagnosticBuffer(maxLines = 4)
        buffer.startSession(8L)
        assertTrue(buffer.append(VodStartupEvent.LineConnecting(8L, "优选线路")))
        assertTrue(buffer.append(VodStartupEvent.FirstFrameRendered(8L)))
        assertTrue(buffer.firstFrameLocked)

        buffer.beginAttempt()

        assertFalse(buffer.firstFrameLocked)
        assertTrue(buffer.append(VodStartupEvent.FailoverTriggered(8L, "SWITCH_SOURCE", "高速线路")))
        assertEquals(3, buffer.lines().size)
        assertTrue(buffer.lines().any { it.contains("正在连接线路：优选线路") })
        assertTrue(buffer.lines().last().contains("切换备用源 (SWITCH_SOURCE) → 高速线路"))

        assertTrue(buffer.append(VodStartupEvent.FirstFrameRendered(8L)))
        assertTrue(buffer.firstFrameLocked)
        assertFalse(buffer.append(VodStartupEvent.DecoderInitialized(8L, "c2.qti.avc.decoder", 80L)))
    }

    @Test
    fun `ordinary late startup events stay rejected after first frame without a new attempt`() {
        val buffer = VodStartupDiagnosticBuffer(maxLines = 4)
        buffer.startSession(11L)
        assertTrue(buffer.append(VodStartupEvent.FirstFrameRendered(11L)))

        assertFalse(buffer.append(VodStartupEvent.LineConnecting(11L, "高速线路")))
        assertFalse(buffer.append(VodStartupEvent.RetryScheduled(11L, 1_000L, 1)))
        assertFalse(buffer.append(VodStartupEvent.FirstFrameRendered(12L)))
        assertEquals(1, buffer.lines().size)
    }
}
