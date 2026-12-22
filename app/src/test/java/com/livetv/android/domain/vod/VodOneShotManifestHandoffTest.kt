package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VodOneShotManifestHandoffTest {

    private fun entry(
        siteKey: String = "site-a",
        generation: Long = 1L,
        sessionKey: String = "session-a",
        manifest: String = "#EXTM3U\n#EXT-X-VERSION:6\n",
        finalUrl: String = "https://cdn.pomo-fixture.example/final/list.m3u8",
        expiresAtMs: Long = 1_000L,
    ): VodOneShotManifestEntry = VodOneShotManifestEntry(
        siteKey = siteKey,
        generation = generation,
        sessionKey = sessionKey,
        manifestText = manifest,
        finalPlaylistUrl = finalUrl,
        expiresAtMs = expiresAtMs,
    )

    @Test
    fun `take consumes once and preserves the final redirected playlist url`() {
        var now = 0L
        val handoff = VodOneShotManifestHandoff(clockMs = { now })
        assertTrue(handoff.put(entry(finalUrl = "https://cdn.pomo-fixture.example/final/list.m3u8?token=one-shot")))
        assertEquals(1, handoff.size())

        val first = handoff.take(1L, "session-a", nowMs = 100L)
        assertNotNull(first)
        assertEquals("https://cdn.pomo-fixture.example/final/list.m3u8?token=one-shot", first?.finalPlaylistUrl)
        assertEquals("#EXTM3U\n#EXT-X-VERSION:6\n", first?.manifestText)
        assertNull(handoff.take(1L, "session-a", nowMs = 100L))
        assertEquals(0, handoff.size())
    }

    @Test
    fun `generation mismatch rejects and clears the stale session entry`() {
        val handoff = VodOneShotManifestHandoff(clockMs = { 0L })
        assertTrue(handoff.put(entry(generation = 1L, sessionKey = "same-session")))

        assertNull(handoff.take(2L, "same-session", nowMs = 100L))
        assertEquals(0, handoff.size())
    }

    @Test
    fun `expired entry is rejected at the boundary`() {
        val handoff = VodOneShotManifestHandoff(clockMs = { 0L })
        assertTrue(handoff.put(entry(expiresAtMs = 1_000L)))

        assertNull(handoff.take(1L, "session-a", nowMs = 1_000L))
        assertEquals(0, handoff.size())
    }

    @Test
    fun `unsafe final playlist url is rejected before storage`() {
        val handoff = VodOneShotManifestHandoff(clockMs = { 0L })

        assertFalse(handoff.put(entry(finalUrl = "http://cdn.pomo-fixture.example/final/list.m3u8")))
        assertFalse(handoff.put(entry(finalUrl = "https://127.0.0.1/final/list.m3u8")))
        assertEquals(0, handoff.size())
    }

    @Test
    fun `capacity evicts the oldest insertion and site cleanup removes only matching entries`() {
        var now = 0L
        val handoff = VodOneShotManifestHandoff(clockMs = { now }, maxEntries = 2)
        assertTrue(handoff.put(entry(siteKey = "site-a", sessionKey = "a", expiresAtMs = 10_000L)))
        assertTrue(handoff.put(entry(siteKey = "site-b", sessionKey = "b", expiresAtMs = 10_000L)))
        assertTrue(handoff.put(entry(siteKey = "site-a", sessionKey = "c", expiresAtMs = 10_000L)))

        assertEquals(2, handoff.size())
        assertNull(handoff.take(1L, "a", nowMs = 100L))
        assertNotNull(handoff.take(1L, "b", nowMs = 100L))
        assertNotNull(handoff.take(1L, "c", nowMs = 100L))

        assertTrue(handoff.put(entry(siteKey = "site-a", sessionKey = "s1", expiresAtMs = 10_000L)))
        assertTrue(handoff.put(entry(siteKey = "site-b", sessionKey = "s2", expiresAtMs = 10_000L)))
        handoff.clearSite("site-a")
        assertNull(handoff.take(1L, "s1", nowMs = 100L))
        assertNotNull(handoff.take(1L, "s2", nowMs = 100L))
    }

    @Test
    fun `generation cleanup removes all matching generations`() {
        val handoff = VodOneShotManifestHandoff(clockMs = { 0L })
        assertTrue(handoff.put(entry(generation = 1L, sessionKey = "s1")))
        assertTrue(handoff.put(entry(generation = 1L, sessionKey = "s2")))
        assertTrue(handoff.put(entry(generation = 2L, sessionKey = "s3")))

        handoff.clearGeneration(1L)

        assertEquals(1, handoff.size())
        assertNotNull(handoff.take(2L, "s3", nowMs = 100L))
    }
}
