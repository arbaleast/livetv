package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 首帧后真实缓冲日志的纯 JVM 契约：同起播格式、滚动上限、纵深脱敏与可清空。 */
class VodSeekDiagnosticsTest {

    @Test
    fun `real load callbacks format lines in startup style`() {
        val buffer = VodSeekDiagnosticBuffer()
        assertEquals("HLS 清单请求中", buffer.onLoadStarted(VodSeekLoadKind.MANIFEST, 101L))
        assertEquals(
            "HLS 清单响应完成 (412ms)",
            buffer.onLoadCompleted(VodSeekLoadKind.MANIFEST, 2_048L, 412L, 101L),
        )
        assertEquals("视频分片请求中", buffer.onLoadStarted(VodSeekLoadKind.VIDEO, 102L))
        assertEquals(
            "视频分片加载完成 (1.25MB, 780ms)",
            buffer.onLoadCompleted(VodSeekLoadKind.VIDEO, 1_310_720L, 780L, 102L),
        )
        assertEquals(
            listOf(
                "HLS 清单响应完成 (412ms)",
                "视频分片加载完成 (1.25MB, 780ms)",
            ),
            buffer.lines(),
        )
    }

    @Test
    fun `buffer rolls to latest four lines and ignores unrelated data types`() {
        val buffer = VodSeekDiagnosticBuffer()
        assertNull(buffer.onLoadStarted(VodSeekLoadKind.OTHER))
        assertNull(buffer.onLoadCompleted(VodSeekLoadKind.OTHER, 100L, 10L, 1L))
        assertNull(buffer.onLoadError(VodSeekLoadKind.OTHER, 10L, 1L))
        assertEquals(emptyList<String>(), buffer.lines())

        buffer.onLoadStarted(VodSeekLoadKind.MANIFEST, 201L)
        buffer.onLoadStarted(VodSeekLoadKind.AUDIO, 202L)
        buffer.onLoadCompleted(VodSeekLoadKind.AUDIO, 4_096L, 90L, 202L)
        buffer.onLoadError(VodSeekLoadKind.VIDEO, 1_200L, 203L)
        assertEquals(
            listOf(
                "HLS 清单请求中",
                "音频分片加载完成 (4KB, 90ms)",
                "媒体请求失败 (1200ms)",
            ),
            buffer.lines(),
        )
        buffer.onLoadStarted(VodSeekLoadKind.VIDEO, 204L)
        assertEquals(
            listOf(
                "HLS 清单请求中",
                "音频分片加载完成 (4KB, 90ms)",
                "媒体请求失败 (1200ms)",
                "视频分片请求中",
            ),
            buffer.lines(),
        )
    }

    @Test
    fun `decoder name is sanitized and buffer can be cleared`() {
        val buffer = VodSeekDiagnosticBuffer()
        assertEquals(
            "解码器就绪：c2.android.avc.decoder (18ms)",
            buffer.onDecoderInitialized("c2.android.avc.decoder", 18L),
        )
        assertEquals(
            "解码器就绪：media3 (7ms)",
            buffer.onDecoderInitialized("https://cdn.example/live.m3u8?token=abc", 7L),
        )
        buffer.clear()
        assertEquals(emptyList<String>(), buffer.lines())
    }

    @Test
    fun `buffer keeps only latest four distinct request rows`() {
        val buffer = VodSeekDiagnosticBuffer()
        (1L..5L).forEach { id ->
            buffer.onLoadStarted(VodSeekLoadKind.VIDEO, id)
        }
        assertEquals(
            listOf(
                "视频分片请求中",
                "视频分片请求中",
                "视频分片请求中",
                "视频分片请求中",
            ),
            buffer.lines(),
        )
        buffer.onLoadCompleted(VodSeekLoadKind.VIDEO, 2_048L, 320L, 3L)
        assertEquals(
            listOf(
                "视频分片请求中",
                "视频分片加载完成 (2KB, 320ms)",
                "视频分片请求中",
                "视频分片请求中",
            ),
            buffer.lines(),
        )
    }

    @Test
    fun `repeated completion for same task replaces row in place`() {
        val buffer = VodSeekDiagnosticBuffer()
        buffer.onLoadStarted(VodSeekLoadKind.VIDEO, 301L)
        buffer.onLoadCompleted(VodSeekLoadKind.VIDEO, 2_048L, 320L, 301L)
        buffer.onLoadCompleted(VodSeekLoadKind.VIDEO, 2_048L, 320L, 301L)

        assertEquals(
            listOf("视频分片加载完成 (2KB, 320ms)"),
            buffer.lines(),
        )
    }
}
