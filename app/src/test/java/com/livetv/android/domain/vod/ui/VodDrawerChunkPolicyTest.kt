package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯 JVM 单测：验证 20 集动态分段策略与上下集按钮状态规则（零 Android 依赖）。
 */
class VodDrawerChunkPolicyTest {

    @Test
    fun `episodes up to 20 hide segment bar and compute offset directly`() {
        val empty = VodDrawerChunkPolicy.buildChunks(totalEpisodes = 0, activeEpisodeIndex = 0)
        assertFalse(empty.showSegmentBar)
        assertEquals(emptyList<VodEpisodeChunk>(), empty.chunks)
        assertEquals(-1, empty.activeChunkIndex)
        assertEquals(-1, empty.offsetInChunk)

        val six = VodDrawerChunkPolicy.buildChunks(totalEpisodes = 6, activeEpisodeIndex = 4)
        assertFalse(six.showSegmentBar)
        assertTrue(six.chunks.isEmpty())
        assertEquals(-1, six.activeChunkIndex)
        assertEquals(4, six.offsetInChunk)

        val twenty = VodDrawerChunkPolicy.buildChunks(totalEpisodes = 20, activeEpisodeIndex = 19)
        assertFalse("恰好 20 集不显示分段栏", twenty.showSegmentBar)
        assertTrue(twenty.chunks.isEmpty())
        assertEquals(19, twenty.offsetInChunk)
    }

    @Test
    fun `episodes over 20 split into 20-episode chunks and locate active offset`() {
        val twentyOne = VodDrawerChunkPolicy.buildChunks(totalEpisodes = 21, activeEpisodeIndex = 20)
        assertTrue(twentyOne.showSegmentBar)
        assertEquals(listOf("1-20", "21-21"), twentyOne.chunks.map { it.label })
        assertEquals(1, twentyOne.activeChunkIndex)
        assertEquals(0, twentyOne.offsetInChunk)

        val twentyFour = VodDrawerChunkPolicy.buildChunks(totalEpisodes = 24, activeEpisodeIndex = 22)
        assertEquals(listOf("1-20", "21-24"), twentyFour.chunks.map { it.label })
        assertEquals(1, twentyFour.activeChunkIndex)
        assertEquals(2, twentyFour.offsetInChunk)

        val fortyFive = VodDrawerChunkPolicy.buildChunks(totalEpisodes = 45, activeEpisodeIndex = 44)
        assertEquals(listOf("1-20", "21-40", "41-45"), fortyFive.chunks.map { it.label })
        assertEquals(0, fortyFive.chunks[0].startInclusive)
        assertEquals(20, fortyFive.chunks[0].endExclusive)
        assertEquals(20, fortyFive.chunks[1].startInclusive)
        assertEquals(40, fortyFive.chunks[1].endExclusive)
        assertEquals(40, fortyFive.chunks[2].startInclusive)
        assertEquals(45, fortyFive.chunks[2].endExclusive)
        assertEquals(2, fortyFive.activeChunkIndex)
        assertEquals(4, fortyFive.offsetInChunk)
    }

    @Test
    fun `prev next state hides for single episode and disables at boundaries`() {
        assertEquals(
            VodPrevNextState(visible = false, prevEnabled = false, nextEnabled = false),
            VodDrawerChunkPolicy.resolvePrevNext(totalEpisodes = 0, currentIndex = 0),
        )
        assertEquals(
            VodPrevNextState(visible = false, prevEnabled = false, nextEnabled = false),
            VodDrawerChunkPolicy.resolvePrevNext(totalEpisodes = 1, currentIndex = 0),
        )
        assertEquals(
            VodPrevNextState(visible = true, prevEnabled = false, nextEnabled = true),
            VodDrawerChunkPolicy.resolvePrevNext(totalEpisodes = 6, currentIndex = 0),
        )
        assertEquals(
            VodPrevNextState(visible = true, prevEnabled = true, nextEnabled = true),
            VodDrawerChunkPolicy.resolvePrevNext(totalEpisodes = 6, currentIndex = 2),
        )
        assertEquals(
            VodPrevNextState(visible = true, prevEnabled = true, nextEnabled = false),
            VodDrawerChunkPolicy.resolvePrevNext(totalEpisodes = 6, currentIndex = 5),
        )
    }

    @Test
    fun `drawer header resolves episodes and lines tabs across all four combinations`() {
        assertEquals(
            VodDrawerHeaderPlan(
                topEntryVisible = true,
                topEntryIsLinesOnly = false,
                showTabSwitcher = true,
                defaultTab = VodDrawerTab.EPISODES,
            ),
            VodDrawerChunkPolicy.resolveDrawerHeader(episodeCount = 24, lineCount = 4),
        )
        assertEquals(
            VodDrawerHeaderPlan(
                topEntryVisible = true,
                topEntryIsLinesOnly = false,
                showTabSwitcher = false,
                defaultTab = VodDrawerTab.EPISODES,
            ),
            VodDrawerChunkPolicy.resolveDrawerHeader(episodeCount = 6, lineCount = 1),
        )
        assertEquals(
            VodDrawerHeaderPlan(
                topEntryVisible = true,
                topEntryIsLinesOnly = true,
                showTabSwitcher = false,
                defaultTab = VodDrawerTab.LINES,
            ),
            VodDrawerChunkPolicy.resolveDrawerHeader(episodeCount = 1, lineCount = 4),
        )
        assertEquals(
            VodDrawerHeaderPlan(
                topEntryVisible = false,
                topEntryIsLinesOnly = false,
                showTabSwitcher = false,
                defaultTab = VodDrawerTab.EPISODES,
            ),
            VodDrawerChunkPolicy.resolveDrawerHeader(episodeCount = 1, lineCount = 1),
        )
    }

    @Test
    fun `top capsule label covers all four episode and line combinations`() {
        assertEquals(
            "第02集 · 线路 3",
            VodDrawerChunkPolicy.formatTopCapsuleLabel(
                episodeTitle = "第02集",
                episodeCount = 25,
                lineIndex = 2,
                lineCount = 5,
            ),
        )
        assertEquals(
            "线路 1",
            VodDrawerChunkPolicy.formatTopCapsuleLabel(
                episodeTitle = "HD高清",
                episodeCount = 1,
                lineIndex = 0,
                lineCount = 4,
            ),
        )
        assertEquals(
            "第02集",
            VodDrawerChunkPolicy.formatTopCapsuleLabel(
                episodeTitle = "第02集",
                episodeCount = 10,
                lineIndex = 0,
                lineCount = 1,
            ),
        )
        assertEquals(
            null,
            VodDrawerChunkPolicy.formatTopCapsuleLabel(
                episodeTitle = "HD高清",
                episodeCount = 1,
                lineIndex = 0,
                lineCount = 1,
            ),
        )
    }

    @Test
    fun `next episode button hides for single episode and last episode`() {
        assertFalse(VodDrawerChunkPolicy.shouldShowNextEpisode(totalEpisodes = 0, currentIndex = 0))
        assertFalse(VodDrawerChunkPolicy.shouldShowNextEpisode(totalEpisodes = 1, currentIndex = 0))
        assertTrue(VodDrawerChunkPolicy.shouldShowNextEpisode(totalEpisodes = 6, currentIndex = 0))
        assertTrue(VodDrawerChunkPolicy.shouldShowNextEpisode(totalEpisodes = 6, currentIndex = 4))
        assertFalse(VodDrawerChunkPolicy.shouldShowNextEpisode(totalEpisodes = 6, currentIndex = 5))
    }
}
