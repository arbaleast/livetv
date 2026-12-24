package com.livetv.android.ui.vod

import org.junit.Assert.assertEquals
import org.junit.Test

/** Stage A 元数据结果归因纯 JVM 回归，保证诊断面板区分缓存、成功、空结果与失败。 */
class VodPlaybackMetadataTraceTest {

    @Test
    fun `metadata trace reason distinguishes cache hit success empty and failure`() {
        assertEquals(
            "metadata_cache_hit",
            VodPlaybackCoordinator.metadataTraceReason(1, 0, true, true),
        )
        assertEquals(
            "metadata_ok",
            VodPlaybackCoordinator.metadataTraceReason(2, 0, true, false),
        )
        assertEquals(
            "metadata_empty",
            VodPlaybackCoordinator.metadataTraceReason(0, 0, true, false),
        )
        assertEquals(
            "metadata_failed",
            VodPlaybackCoordinator.metadataTraceReason(0, 1, true, false),
        )
        assertEquals(
            "metadata_failed",
            VodPlaybackCoordinator.metadataTraceReason(0, 0, false, false),
        )
    }
}
