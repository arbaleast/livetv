package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodMatchCandidate
import com.livetv.android.domain.vod.VodMatchStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PomoMatcherTest {

    private fun candidate(
        provider: String,
        recordId: String,
        title: String = "合成多来源剧集",
        year: Int? = 2024,
        area: String? = "大陆",
        genres: List<String> = listOf("剧情", "悬疑"),
    ): PomoAggregateCandidate = PomoAggregateCandidate(
        sourceName = provider,
        sourceRecordId = recordId,
        providerId = provider,
        display = VodMatchCandidate(
            title = title,
            year = year,
            area = area,
            genres = genres,
        ),
    )

    private val target = VodMatchCandidate(
        title = "合成多来源剧集",
        year = 2024,
        area = "大陆",
        genres = listOf("剧情", "悬疑"),
    )

    @Test
    fun `unique title and year produce exact match`() {
        val result = PomoMatcher.match(target, listOf(candidate("fengbao", "f1001")))
        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertEquals("f1001", result.selected?.sourceRecordId)
        assertEquals(1, result.selectedSources.size)
        assertEquals("合成多来源剧集", result.selectedCandidate?.title)
        assertEquals(VodMatchStatus.EXACT_MATCH, result.toDecision().status)
    }

    @Test
    fun `same title different year is rejected rather than fuzzy matched`() {
        val result = PomoMatcher.match(target, listOf(candidate("fengbao", "f1001", year = 2023)))
        assertEquals(VodMatchStatus.NOT_FOUND, result.status)
        assertNull(result.selected)
        assertTrue(result.candidates.isEmpty())
    }

    @Test
    fun `same title and year different area is ambiguous and never selects the first entry`() {
        val result = PomoMatcher.match(
            target.copy(area = null, genres = emptyList()),
            listOf(
                candidate("fengbao", "f1001", area = "大陆"),
                candidate("xigua", "x1002", area = "香港"),
            ),
        )
        assertEquals(VodMatchStatus.AMBIGUOUS, result.status)
        assertNull(result.selected)
        assertTrue(result.selectedSources.isEmpty())
        assertEquals(2, result.candidates.size)
        assertTrue(result.candidates.all { it.title == "合成多来源剧集" && it.year == 2024 })
        assertEquals(VodMatchStatus.AMBIGUOUS, result.toDecision().status)
        assertNull(result.toDecision().selected)
    }

    @Test
    fun `missing title or year is insufficient metadata`() {
        val missingYear = PomoMatcher.match(target.copy(year = null), listOf(candidate("fengbao", "f1001")))
        val blankTitle = PomoMatcher.match(target.copy(title = "   "), listOf(candidate("fengbao", "f1001")))
        val invalidYear = PomoMatcher.match(target.copy(year = 0), listOf(candidate("fengbao", "f1001")))
        assertEquals(VodMatchStatus.INSUFFICIENT_METADATA, missingYear.status)
        assertEquals(VodMatchStatus.INSUFFICIENT_METADATA, blankTitle.status)
        assertEquals(VodMatchStatus.INSUFFICIENT_METADATA, invalidYear.status)
    }

    @Test
    fun `no candidate is not found`() {
        val result = PomoMatcher.match(target, listOf(candidate("fengbao", "f9001", title = "另一部剧")))
        assertEquals(VodMatchStatus.NOT_FOUND, result.status)
    }

    @Test
    fun `multiple providers for the same work are selected as sources instead of ambiguity`() {
        val result = PomoMatcher.match(
            target,
            listOf(
                candidate("fengbao", "f1001"),
                candidate("xigua", "x1001"),
                candidate("tiantang", "t1001"),
            ),
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertNull(result.selected)
        assertEquals(3, result.selectedSources.size)
        assertEquals(setOf("fengbao", "xigua", "tiantang"), result.selectedSources.map { it.providerId }.toSet())
    }

    @Test
    fun `area and genres narrow candidates only after title and year match`() {
        val result = PomoMatcher.match(
            target,
            listOf(
                candidate("fengbao", "f1001", area = "香港", genres = listOf("动作")),
                candidate("xigua", "x1002", area = "大陆", genres = listOf("剧情")),
            ),
        )
        assertEquals(VodMatchStatus.EXACT_MATCH, result.status)
        assertEquals("x1002", result.selected?.sourceRecordId)
    }

    @Test
    fun `cache key includes site work and policy stamp without delimiter collisions`() {
        val base = PomoMatcher.cacheKey("pomo", "work-1", "v1")
        assertEquals(base, PomoMatcher.cacheKey("pomo", "work-1", "v1"))
        assertNotEquals(base, PomoMatcher.cacheKey("pomo", "work-1", "v2"))
        assertNotEquals(base, PomoMatcher.cacheKey("pomo", "work-2", "v1"))
        assertNotEquals(base, PomoMatcher.cacheKey("other", "work-1", "v1"))
        assertNotEquals(
            PomoMatcher.cacheKey("pomo", "a|b", "c"),
            PomoMatcher.cacheKey("pomo", "a", "b|c"),
        )
    }
}
