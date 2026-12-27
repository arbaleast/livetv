package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 纯 JVM 单测：验证纯选集抽屉、20 集动态分段策略、只读来源画质格式化与上下集按钮规则（零 Android 依赖）。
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

        val fortyFive = VodDrawerChunkPolicy.buildChunks(totalEpisodes = 45, activeEpisodeIndex = 44)
        assertEquals(listOf("1-20", "21-40", "41-45"), fortyFive.chunks.map { it.label })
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
            VodPrevNextState(visible = true, prevEnabled = true, nextEnabled = false),
            VodDrawerChunkPolicy.resolvePrevNext(totalEpisodes = 6, currentIndex = 5),
        )
    }

    @Test
    fun `drawer header only exposes pure episodes drawer without line tab switcher`() {
        assertEquals(
            VodDrawerHeaderPlan(
                topEntryVisible = true,
                showTabSwitcher = false,
                defaultTab = VodDrawerTab.EPISODES,
            ),
            VodDrawerChunkPolicy.resolveDrawerHeader(episodeCount = 24),
        )
        assertEquals(
            VodDrawerHeaderPlan(
                topEntryVisible = false,
                showTabSwitcher = false,
                defaultTab = VodDrawerTab.EPISODES,
            ),
            VodDrawerChunkPolicy.resolveDrawerHeader(episodeCount = 1),
        )
        assertEquals(listOf(VodDrawerTab.EPISODES), VodDrawerTab.entries)
    }

    @Test
    fun `top capsule and readonly source summary format cleanly without line numbers`() {
        assertEquals(
            "第02集",
            VodDrawerChunkPolicy.formatTopCapsuleLabel(episodeTitle = "第02集", episodeCount = 25),
        )
        assertEquals(
            "第 4 集",
            VodDrawerChunkPolicy.formatTopCapsuleLabel(
                episodeTitle = "主母有手段仇人有报应",
                episodeCount = 25,
                episodeNumber = 4,
            ),
        )
        assertEquals(
            "选集",
            VodDrawerChunkPolicy.formatTopCapsuleLabel(
                episodeTitle = "主母有手段仇人有报应",
                episodeCount = 25,
                episodeNumber = null,
            ),
        )
        assertNull(
            VodDrawerChunkPolicy.formatTopCapsuleLabel(episodeTitle = "正片", episodeCount = 1),
        )
        assertEquals(
            "当前来源：星帆 · 1080p",
            VodDrawerChunkPolicy.formatReadonlySourceInfo("星帆", "1080p"),
        )
        assertEquals(
            "当前来源：星帆",
            VodDrawerChunkPolicy.formatReadonlySourceInfo("星帆", null),
        )
        assertEquals(
            "1080p",
            VodDrawerChunkPolicy.formatReadonlySourceInfo(null, "1080p"),
        )
        assertNull(VodDrawerChunkPolicy.formatReadonlySourceInfo(null, null))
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
