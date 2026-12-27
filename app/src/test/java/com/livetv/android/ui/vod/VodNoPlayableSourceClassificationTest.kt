package com.livetv.android.ui.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodEpisodePlayableIndex
import com.livetv.android.domain.vod.VodWorkLookupSummary
import com.livetv.android.domain.vod.ui.VodRetryTextPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VodNoPlayableSourceClassificationTest {

    @Test
    fun `all sites completed with empty candidates maps to NO_PLAYABLE_SOURCE`() {
        val summary = VodWorkLookupSummary(
            candidates = emptyList(),
            playableIndex = VodEpisodePlayableIndex.build(emptyList()),
            completedSites = setOf("ikanbot", "ncat22", "xingfan"),
            failedSites = emptySet(),
            isComplete = true,
        )
        val failure = VodPlaybackCoordinator.classifyNoPlayableSourceFailure(
            summary = summary,
            fallbackReason = "暂无可用播放源",
        )
        assertEquals(StreamResolveError.NO_PLAYABLE_SOURCE, failure.error)
        assertEquals("metadata_empty", failure.causeClass)
        assertTrue(failure.noAlternative)
        assertEquals("本季/本集暂无可用片源", VodRetryTextPolicy.textFor(failure.error))
    }

    @Test
    fun `upstream site failure with empty candidates keeps NETWORK_ERROR`() {
        val summary = VodWorkLookupSummary(
            candidates = emptyList(),
            playableIndex = VodEpisodePlayableIndex.build(emptyList()),
            completedSites = setOf("ikanbot"),
            failedSites = setOf("ncat22", "xingfan"),
            isComplete = true,
        )
        val failure = VodPlaybackCoordinator.classifyNoPlayableSourceFailure(
            summary = summary,
            fallbackReason = "暂无可用播放源",
        )
        assertEquals(StreamResolveError.NETWORK_ERROR, failure.error)
        assertEquals("metadata_failed", failure.causeClass)
        assertTrue(failure.noAlternative)
    }

    @Test
    fun `incomplete lookup with empty candidates keeps NETWORK_ERROR`() {
        val summary = VodWorkLookupSummary(
            candidates = emptyList(),
            playableIndex = VodEpisodePlayableIndex.build(emptyList()),
            completedSites = setOf("ikanbot"),
            failedSites = emptySet(),
            isComplete = false,
        )
        val failure = VodPlaybackCoordinator.classifyNoPlayableSourceFailure(
            summary = summary,
            fallbackReason = "暂无可用播放源",
        )
        assertEquals(StreamResolveError.NETWORK_ERROR, failure.error)
        assertEquals("metadata_failed", failure.causeClass)
        assertTrue(failure.noAlternative)
    }
}
