package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VodKeysAndGenerationTest {

    private fun profile(
        parserVersion: String = "parser-1",
        mediaUrlPolicyId: String = "media-1",
    ) = VodSiteProfile(
        schemaVersion = 1,
        siteKey = "alpha",
        normalizedHost = "alpha.example.test",
        parserVersion = parserVersion,
        categories = emptyList(),
        pagingStrategyId = "paging-1",
        mediaUrlPolicyId = mediaUrlPolicyId,
        headerPolicyId = "header-1",
        imageUrlPolicyId = "image-1",
    )

    @Test
    fun `session key separates site provider source episode and policy stamp`() {
        val base = VodKeys.sessionKey("alpha", "w1", "p1", "s1", "e1", "stamp-1")
        assertNotEquals(base, VodKeys.sessionKey("beta", "w1", "p1", "s1", "e1", "stamp-1"))
        assertNotEquals(base, VodKeys.sessionKey("alpha", "w1", "p2", "s1", "e1", "stamp-1"))
        assertNotEquals(base, VodKeys.sessionKey("alpha", "w1", "p1", "s2", "e1", "stamp-1"))
        assertNotEquals(base, VodKeys.sessionKey("alpha", "w1", "p1", "s1", "e2", "stamp-1"))
        assertNotEquals(base, VodKeys.sessionKey("alpha", "w1", "p1", "s1", "e1", "stamp-2"))
    }

    @Test
    fun `ref overload uses provider id and policy stamp`() {
        val ref = VodEpisodeRef("alpha", "w1", "s1", "e1", "https://alpha.example.test/p", "p1")
        assertEquals(
            VodKeys.sessionKey("alpha", "w1", "p1", "s1", "e1", "stamp-1"),
            VodKeys.sessionKey(ref, "stamp-1"),
        )
        assertNotEquals(
            VodKeys.sessionKey(ref, "stamp-1"),
            VodKeys.sessionKey(ref, "p2", "stamp-1"),
        )
    }

    @Test
    fun `catalog key distinguishes cursor and filter digest`() {
        val base = VodKeys.catalogKey("alpha", "tv", "cursor-1", "filter-a")
        assertNotEquals(base, VodKeys.catalogKey("beta", "tv", "cursor-1", "filter-a"))
        assertNotEquals(base, VodKeys.catalogKey("alpha", "movie", "cursor-1", "filter-a"))
        assertNotEquals(base, VodKeys.catalogKey("alpha", "tv", "cursor-2", "filter-a"))
        assertNotEquals(base, VodKeys.catalogKey("alpha", "tv", "cursor-1", "filter-b"))
        assertNotEquals(base, VodKeys.catalogKey("alpha", "tv", null, "filter-a"))
        assertNotEquals(
            VodKeys.catalogKey("alpha", "tv", null, "filter-a"),
            VodKeys.catalogKey("alpha", "tv", "", "filter-a"),
        )
    }

    @Test
    fun `poster key separates site and url`() {
        assertNotEquals(
            VodKeys.posterKey("alpha", "https://cdn.example.test/1.jpg"),
            VodKeys.posterKey("beta", "https://cdn.example.test/1.jpg"),
        )
        assertNotEquals(
            VodKeys.posterKey("alpha", "https://cdn.example.test/1.jpg"),
            VodKeys.posterKey("alpha", "https://cdn.example.test/2.jpg"),
        )
    }

    @Test
    fun `policy stamp changes when schema or any policy id changes`() {
        val base = VodKeys.policyStamp(profile())
        assertEquals(base, VodKeys.policyStamp(profile()))
        assertNotEquals(base, VodKeys.policyStamp(profile(parserVersion = "parser-2")))
        assertNotEquals(base, VodKeys.policyStamp(profile(mediaUrlPolicyId = "media-2")))
        assertNotEquals(base, VodKeys.policyStamp(profile().copy(headerPolicyId = "header-2")))
    }

    @Test
    fun `length prefixed session keys avoid separator collisions`() {
        assertNotEquals(
            VodKeys.sessionKey("site", "work", "p", "s", "e|x", "st"),
            VodKeys.sessionKey("site", "work", "p", "s", "e", "x|st"),
        )
        assertNotEquals(
            VodKeys.sessionKey("alpha", "w1", "", "s1", "e1", "stamp-1"),
            VodKeys.sessionKey("alpha", "w1", "p", "s1", "e1", "stamp-1"),
        )
    }

    @Test
    fun `catalog key distinguishes null cursor from null literal`() {
        assertNotEquals(
            VodKeys.catalogKey("alpha", "tv", null, "filter-a"),
            VodKeys.catalogKey("alpha", "tv", "<null>", "filter-a"),
        )
    }

    @Test
    fun `policy stamp fields with separators are unambiguous`() {
        val left = profile(parserVersion = "parser|1").copy(pagingStrategyId = "paging-1")
        val right = profile(parserVersion = "parser").copy(pagingStrategyId = "1|paging-1")
        assertNotEquals(VodKeys.policyStamp(left), VodKeys.policyStamp(right))
    }

    @Test
    fun `poster key avoids separator collisions between site and url`() {
        assertNotEquals(
            VodKeys.posterKey("a", "b|c"),
            VodKeys.posterKey("a|b", "c"),
        )
    }

    @Test
    fun `invalidate site increments generation and only invalidates that site`() {
        val tracker = VodSiteGenerationTracker()
        assertEquals(0L, tracker.currentGeneration("alpha"))
        val initial = tracker.beginRequest("alpha")
        assertEquals(0L, initial)
        assertTrue(tracker.isCurrent("alpha", initial))
        assertFalse(tracker.isStale("alpha", initial))

        val invalidated = tracker.invalidateSite("alpha")
        assertEquals(1L, invalidated)
        assertFalse(tracker.isCurrent("alpha", initial))
        assertTrue(tracker.isStale("alpha", initial))
        assertTrue(tracker.isCurrent("alpha", tracker.beginRequest("alpha")))

        assertEquals(0L, tracker.currentGeneration("beta"))
        assertTrue(tracker.isCurrent("beta", 0L))

        assertEquals(2L, tracker.invalidateSite("alpha"))
        tracker.clear()
        assertEquals(0L, tracker.currentGeneration("alpha"))
    }
}
