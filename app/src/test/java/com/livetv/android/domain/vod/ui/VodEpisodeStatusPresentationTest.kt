package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.vod.VodEpisodeSourceStatus
import com.livetv.android.domain.vod.VodSeasonAvailabilityResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L2 剧集播放源四态文案、全集乐观可点击契约与切季世代隔离纯 JVM 单测。
 */
class VodEpisodeStatusPresentationTest {

    @Test
    fun `minimalist status labels match contract and all statuses remain clickable`() {
        assertNull(VodEpisodeStatusPresentation.labelFor(VodEpisodeSourceStatus.CHECKING))
        assertEquals("有源", VodEpisodeStatusPresentation.labelFor(VodEpisodeSourceStatus.AVAILABLE))
        assertEquals("暂无源", VodEpisodeStatusPresentation.labelFor(VodEpisodeSourceStatus.NO_MATCH))
        assertNull(VodEpisodeStatusPresentation.labelFor(VodEpisodeSourceStatus.UNKNOWN))
        assertNull(VodEpisodeStatusPresentation.labelFor(null))

        VodEpisodeSourceStatus.entries.forEach { status ->
            assertTrue("状态 $status 必须保持乐观可点击", VodEpisodeStatusPresentation.isClickable(status))
        }
        assertTrue(VodEpisodeStatusPresentation.isClickable(null))
    }

    @Test
    fun `switching seasons discards stale progress callbacks and never pollutes new season`() {
        val coordinator = VodSeasonAvailabilityCoordinator()
        val gen1 = coordinator.beginSeason(seasonNumber = 1, expectedEpisodeNumbers = listOf(1, 2))
        assertTrue(coordinator.isChecking)
        assertEquals(VodEpisodeSourceStatus.CHECKING, coordinator.episodeStatuses[1])

        // 切到第 2 季
        val gen2 = coordinator.beginSeason(seasonNumber = 2, expectedEpisodeNumbers = listOf(1, 2, 3))
        assertTrue(gen2 > gen1)
        assertEquals(2, coordinator.activeSeasonNumber)

        // 第 1 季的迟到回调必须被丢弃
        val staleApplied = coordinator.applyProgress(
            generation = gen1,
            seasonNumber = 1,
            result = VodSeasonAvailabilityResult(
                seasonNumber = 1,
                episodeStatuses = mapOf(1 to VodEpisodeSourceStatus.NO_MATCH, 2 to VodEpisodeSourceStatus.NO_MATCH),
                completedSites = setOf("ikanbot"),
                failedSites = emptySet(),
                isComplete = true,
            ),
        )
        assertFalse("旧季迟到回调不得污染新季状态", staleApplied)
        assertEquals(VodEpisodeSourceStatus.CHECKING, coordinator.episodeStatuses[1])

        // 第 2 季的正常回调生效
        val freshApplied = coordinator.applyProgress(
            generation = gen2,
            seasonNumber = 2,
            result = VodSeasonAvailabilityResult(
                seasonNumber = 2,
                episodeStatuses = mapOf(
                    1 to VodEpisodeSourceStatus.AVAILABLE,
                    2 to VodEpisodeSourceStatus.NO_MATCH,
                    3 to VodEpisodeSourceStatus.UNKNOWN,
                ),
                completedSites = setOf("ikanbot"),
                failedSites = setOf("ncat22"),
                isComplete = false,
            ),
        )
        assertTrue(freshApplied)
        assertFalse(coordinator.isChecking)
        assertEquals(VodEpisodeSourceStatus.AVAILABLE, coordinator.episodeStatuses[1])
        assertEquals(VodEpisodeSourceStatus.NO_MATCH, coordinator.episodeStatuses[2])
        assertEquals(VodEpisodeSourceStatus.UNKNOWN, coordinator.episodeStatuses[3])
    }

    @Test
    fun `cancelling active check stops checking and invalidates in-flight generation`() {
        val coordinator = VodSeasonAvailabilityCoordinator()
        val gen = coordinator.beginSeason(seasonNumber = 1, expectedEpisodeNumbers = listOf(1))
        assertTrue(coordinator.isChecking)

        coordinator.cancelActive()
        assertFalse(coordinator.isChecking)
        assertFalse(
            coordinator.applyProgress(
                generation = gen,
                seasonNumber = 1,
                result = VodSeasonAvailabilityResult(
                    seasonNumber = 1,
                    episodeStatuses = mapOf(1 to VodEpisodeSourceStatus.AVAILABLE),
                    completedSites = setOf("ikanbot"),
                    failedSites = emptySet(),
                    isComplete = true,
                ),
            ),
        )
    }
}
