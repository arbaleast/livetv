package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B-1 one-shot 清单交接：单次消费、重定向后基址改写、失败回退、零站点头泄漏。 */
class B1OneShotHandoffTest {

    private fun entry(
        manifest: String,
        finalUrl: String = "https://cdn.fixture.example/final/list.m3u8?token=one-shot",
        generation: Long = 7L,
        sessionKey: String = "session-7",
        expiresAtMs: Long = 10_000L,
    ) = VodOneShotManifestEntry(
        siteKey = "site-a",
        generation = generation,
        sessionKey = sessionKey,
        manifestText = manifest,
        finalPlaylistUrl = finalUrl,
        expiresAtMs = expiresAtMs,
    )

    private val manifest = """
        #EXTM3U
        #EXT-X-VERSION:6
        #EXT-X-KEY:METHOD=AES-128,URI="enc.key"
        #EXT-X-MAP:URI="init.mp4"
        segment1.ts
        segment2.ts
    """.trimIndent()

    @Test
    fun `one shot consumes once and rewrites relative references against redirected playlist`() {
        val handoff = VodOneShotManifestHandoff(clockMs = { 0L })
        assertTrue(handoff.put(entry(manifest)))
        val playlistUrl = "https://origin.fixture.example/redirect?sig=abc"

        val first = VodOneShotManifestResolver.resolve(
            handoff = handoff,
            generation = 7L,
            sessionKey = "session-7",
            expectedPlaylistUrl = playlistUrl,
            actualPlaylistUrl = playlistUrl,
            nowMs = 1L,
        )
        assertTrue(first is VodOneShotResolution.Hit)
        val hit = first as VodOneShotResolution.Hit
        assertTrue(hit.rewrittenManifestText.contains("#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.fixture.example/final/enc.key\""))
        assertTrue(hit.rewrittenManifestText.contains("#EXT-X-MAP:URI=\"https://cdn.fixture.example/final/init.mp4\""))
        assertTrue(hit.rewrittenManifestText.contains("https://cdn.fixture.example/final/segment1.ts"))
        assertTrue(hit.rewrittenManifestText.contains("https://cdn.fixture.example/final/segment2.ts"))
        assertEquals("https://cdn.fixture.example/final/list.m3u8?token=one-shot", hit.finalPlaylistUrl)
        assertTrue(hit.bytes.isNotEmpty())

        val second = VodOneShotManifestResolver.resolve(
            handoff = handoff,
            generation = 7L,
            sessionKey = "session-7",
            expectedPlaylistUrl = playlistUrl,
            actualPlaylistUrl = playlistUrl,
            nowMs = 1L,
        )
        assertEquals(VodOneShotResolution.Miss, second)
        assertEquals(0, handoff.size())
    }

    @Test
    fun `absolute uris stay untouched while protocol relative cross host is left for downstream rejection`() {
        val custom = """
            #EXTM3U
            #EXT-X-KEY:METHOD=AES-128,URI="https://keys.fixture.example/k.key"
            #EXT-X-MAP:URI="//other.fixture.example/init.mp4"
            absolute.ts
        """.trimIndent().replace("absolute.ts", "https://cdn.fixture.example/abs.ts")
        val rewritten = VodManifestUrlRewriter.rewrite(custom, "https://cdn.fixture.example/final/list.m3u8")
        assertTrue(rewritten.contains("https://keys.fixture.example/k.key"))
        assertTrue(rewritten.contains("//other.fixture.example/init.mp4"))
        assertTrue(rewritten.contains("https://cdn.fixture.example/abs.ts"))
    }

    @Test
    fun `generation session url mismatch expiry and missing handoff all miss`() {
        val handoff = VodOneShotManifestHandoff(clockMs = { 0L })
        assertTrue(handoff.put(entry(manifest)))
        val url = "https://origin.fixture.example/list.m3u8"

        assertEquals(
            VodOneShotResolution.Miss,
            VodOneShotManifestResolver.resolve(handoff, 8L, "session-7", url, url, 1L),
        )
        assertEquals(
            VodOneShotResolution.Miss,
            VodOneShotManifestResolver.resolve(handoff, 7L, "wrong-session", url, url, 1L),
        )
        assertEquals(
            VodOneShotResolution.Miss,
            VodOneShotManifestResolver.resolve(handoff, 7L, "session-7", url, "https://other.fixture.example/x", 1L),
        )
        assertEquals(
            VodOneShotResolution.Miss,
            VodOneShotManifestResolver.resolve(handoff, 7L, "session-7", url, url, 10_000L),
        )
        assertEquals(
            VodOneShotResolution.Miss,
            VodOneShotManifestResolver.resolve(null, 7L, "session-7", url, url, 1L),
        )
        assertEquals(0, handoff.size())
    }

    @Test
    fun `hit bytes carry no site headers cookies or tokens from request headers`() {
        val handoff = VodOneShotManifestHandoff(clockMs = { 0L })
        assertTrue(handoff.put(entry(manifest)))
        val url = "https://origin.fixture.example/list.m3u8"
        val hit = VodOneShotManifestResolver.resolve(handoff, 7L, "session-7", url, url, 1L)
        assertTrue(hit is VodOneShotResolution.Hit)
        val text = (hit as VodOneShotResolution.Hit).rewrittenManifestText
        listOf("Cookie:", "Referer:", "Authorization:", "User-Agent:", "X-Site-Header:", "xingfan", "ikanbot").forEach {
            assertFalse("清单交接不得携带站点头 $it", text.contains(it, ignoreCase = true))
        }
        // 清单文本里只允许媒体相对/绝对引用，不含请求头 kv 结构。
        assertFalse(text.contains(": "))
    }

    @Test
    fun `peek does not consume the one shot entry`() {
        val handoff = VodOneShotManifestHandoff(clockMs = { 0L })
        assertTrue(handoff.put(entry(manifest)))
        assertNotNullEqual(manifest, handoff.peek(7L, "session-7", nowMs = 1L)?.manifestText)
        assertEquals(1, handoff.size())
        assertTrue(
            VodOneShotManifestResolver.resolve(
                handoff, 7L, "session-7",
                "https://origin.fixture.example/list.m3u8",
                "https://origin.fixture.example/list.m3u8", 1L,
            ) is VodOneShotResolution.Hit,
        )
        assertEquals(0, handoff.size())
    }

    private fun assertNotNullEqual(expected: String, actual: String?) {
        assertTrue(actual != null)
        assertEquals(expected, actual)
    }
}
