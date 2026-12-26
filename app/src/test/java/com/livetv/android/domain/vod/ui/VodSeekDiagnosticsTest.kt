package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 首帧后缓冲聚合日志的纯 JVM 契约：三行结构、任务去重、类型计数与错误/解码器优先级。 */
class VodSeekDiagnosticsTest {

    private fun texts(aggregator: VodBufferDiagnosticAggregator): List<String> =
        aggregator.lines().map { it.text }

    @Test
    fun `active requests aggregate by type and latest completion is kept`() {
        val aggregator = VodBufferDiagnosticAggregator()
        aggregator.onLoadStarted(VodBufferLoadKind.VIDEO, 101L)
        aggregator.onLoadStarted(VodBufferLoadKind.AUDIO, 102L)
        aggregator.onLoadStarted(VodBufferLoadKind.VIDEO, 103L)

        assertEquals(
            listOf("请求中：视频 2 · 音频 1"),
            texts(aggregator),
        )

        aggregator.onLoadCompleted(VodBufferLoadKind.VIDEO, 1_310_720L, 780L, 103L)
        assertEquals(
            listOf(
                "请求中：视频 1 · 音频 1",
                "最近完成：视频分片 (1.25MB, 780ms)",
            ),
            texts(aggregator),
        )

        aggregator.onLoadCanceled(VodBufferLoadKind.VIDEO, 101L)
        aggregator.onLoadCanceled(VodBufferLoadKind.AUDIO, 102L)
        assertEquals(
            listOf("最近完成：视频分片 (1.25MB, 780ms)"),
            texts(aggregator),
        )
    }

    @Test
    fun `limit is three lines and error takes priority over decoder`() {
        val aggregator = VodBufferDiagnosticAggregator(maxLines = 3)
        aggregator.onLoadStarted(VodBufferLoadKind.MANIFEST, 1L)
        aggregator.onLoadCompleted(VodBufferLoadKind.MANIFEST, 2_048L, 412L, 2L)
        aggregator.onLoadError(VodBufferLoadKind.VIDEO, 1_200L, 3L)
        aggregator.onDecoderInitialized("c2.android.avc.decoder", 18L)

        assertEquals(
            listOf(
                "请求中：清单 1",
                "最近完成：HLS 清单 (412ms)",
                "最近失败：视频分片 (1200ms)",
            ),
            texts(aggregator),
        )

        val twoLines = VodBufferDiagnosticAggregator(maxLines = 2)
        twoLines.onLoadStarted(VodBufferLoadKind.VIDEO, 4L)
        twoLines.onLoadCompleted(VodBufferLoadKind.VIDEO, 2_048L, 320L, 5L)
        twoLines.onLoadError(VodBufferLoadKind.AUDIO, 80L, 6L)
        assertEquals(
            listOf(
                "请求中：视频 1",
                "最近完成：视频分片 (2KB, 320ms)",
            ),
            texts(twoLines),
        )
    }

    @Test
    fun `decoder fallback is used when no error exists and sanitizes url like input`() {
        val aggregator = VodBufferDiagnosticAggregator()
        aggregator.onDecoderInitialized("c2.android.avc.decoder", 18L)
        assertEquals(
            listOf("解码器就绪：c2.android.avc.decoder (18ms)"),
            texts(aggregator),
        )

        aggregator.onDecoderInitialized("https://cdn.example/live.m3u8?token=abc", 7L)
        assertEquals(
            listOf("解码器就绪：media3 (7ms)"),
            texts(aggregator),
        )
        assertEquals(VodDiagnosticTone.SUCCESS, aggregator.lines().single().tone)
    }

    @Test
    fun `duplicate task starts and repeated completions never undercount`() {
        val aggregator = VodBufferDiagnosticAggregator()
        aggregator.onLoadStarted(VodBufferLoadKind.VIDEO, 5L)
        aggregator.onLoadStarted(VodBufferLoadKind.VIDEO, 5L)
        assertEquals(listOf("请求中：视频 1"), texts(aggregator))

        aggregator.onLoadCompleted(VodBufferLoadKind.VIDEO, 2_048L, 320L, 5L)
        aggregator.onLoadCompleted(VodBufferLoadKind.VIDEO, 2_048L, 320L, 5L)
        aggregator.onLoadCompleted(VodBufferLoadKind.VIDEO, 2_048L, 320L, 99L)
        assertEquals(
            listOf("最近完成：视频分片 (2KB, 320ms)"),
            texts(aggregator),
        )
        assertTrue(aggregator.lines().none { it.text.startsWith("请求中") })
    }

    @Test
    fun `untracked task id does not subtract a live task and task table is bounded`() {
        val aggregator = VodBufferDiagnosticAggregator(maxTrackedTasks = 2)
        aggregator.onLoadStarted(VodBufferLoadKind.VIDEO, 1L)
        aggregator.onLoadStarted(VodBufferLoadKind.VIDEO, 2L)
        aggregator.onLoadStarted(VodBufferLoadKind.VIDEO, 3L)
        assertEquals(listOf("请求中：视频 2"), texts(aggregator))

        aggregator.onLoadCompleted(VodBufferLoadKind.VIDEO, 2_048L, 320L, 1L)
        assertEquals(
            listOf(
                "请求中：视频 2",
                "最近完成：视频分片 (2KB, 320ms)",
            ),
            texts(aggregator),
        )
    }

    @Test
    fun `missing task id falls back to kind count and clear removes all state`() {
        val aggregator = VodBufferDiagnosticAggregator()
        aggregator.onLoadStarted(VodBufferLoadKind.AUDIO, -1L)
        aggregator.onLoadStarted(VodBufferLoadKind.AUDIO, -1L)
        assertEquals(listOf("请求中：音频 2"), texts(aggregator))

        aggregator.onLoadCanceled(VodBufferLoadKind.AUDIO, -1L)
        assertEquals(listOf("请求中：音频 1"), texts(aggregator))

        aggregator.clear()
        assertTrue(aggregator.lines().isEmpty())
    }
}
