package com.livetv.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VodCacheKeyFactoryTest {

    private fun identity(
        siteKey: String = "mgtv",
        workId: String = "work-42",
        seasonNumber: Int = 1,
        episodeNumber: Int = 3,
        providerId: String = "prov-a",
        sourceId: String = "src-1",
        episodeId: String = "ep-3",
    ) = VodCacheIdentity(siteKey, workId, seasonNumber, episodeNumber, providerId, sourceId, episodeId)

    private fun key(
        url: String,
        kind: String = "prog",
        id: VodCacheIdentity = identity(),
        activeKeys: MutableCollection<String>? = null,
    ): String = (activeKeys?.let { VodCacheKeyFactory(kind, id, it) } ?: VodCacheKeyFactory(kind, id))
        .buildCacheKey(dataSpec(url))

    @Test
    fun `key ignores dataSpec position and length for mp4 and hls segments`() {
        val id = identity()
        val mp4 = "https://cdn.example.test/media/series/ep03.mp4?token=abc&v=2"
        val m4s = "https://cdn.example.test/hls/ep03/seg12.m4s?sign=xyz&q=hd"
        val progKeys = listOf(0L to 100L, 1024L to 2048L, 99999L to -1L).map { (pos, len) ->
            VodCacheKeyFactory("prog", id).buildCacheKey(dataSpec(mp4, pos, len))
        }
        val hlsKeys = listOf(0L to 100L, 512L to 4096L, 8192L to -1L).map { (pos, len) ->
            VodCacheKeyFactory("hls", id).buildCacheKey(dataSpec(m4s, pos, len))
        }
        assertEquals(1, progKeys.toSet().size)
        assertEquals(1, hlsKeys.toSet().size)
        assertNotEquals(progKeys.distinct().single(), hlsKeys.distinct().single())
    }

    @Test
    fun `blacklisted signature params do not change key and never appear in key text`() {
        val base = key("https://p.jisuts.com:999/2026/ep01/index.m3u8?q=hd&v=2")
        val variations = listOf(
            "https://p.jisuts.com:999/2026/ep01/index.m3u8?q=hd&v=2&token=s3cr3t&expires=9999999999",
            "https://p.jisuts.com:999/2026/ep01/index.m3u8?v=2&q=hd&EXPIRE=123&SIG=deadbeef&t=1700000000",
            "https://p.jisuts.com:999/2026/ep01/index.m3u8?v=2&auth=AAAA&auth_key=BBBB&signature=CCCC&sign=DDDD&sig=EEEE&q=hd",
        )
        variations.forEach { url ->
            assertEquals(base, key(url))
        }
        assertTrue(base.startsWith("vod:v1:prog:mgtv:"))
        assertFalse("key 不得包含明文签名值或原始 URL", base.contains("s3cr3t"))
        assertFalse(base.contains("p.jisuts.com"))
        assertFalse(base.contains("index.m3u8"))
        assertFalse(base.contains("token="))
    }

    @Test
    fun `business query host port identity and kind all separate keys`() {
        val baseUrl = "https://p.jisuts.com:999/2026/ep01/seg1.ts?quality=1080p"
        val base = key(baseUrl, kind = "hls")
        val distinct = listOf(
            key("https://p.jisuts.com:999/2026/ep01/seg1.ts?quality=720p", kind = "hls"),
            key("https://other.example.test:999/2026/ep01/seg1.ts?quality=1080p", kind = "hls"),
            key("https://p.jisuts.com:443/2026/ep01/seg1.ts?quality=1080p", kind = "hls"),
            key(baseUrl, kind = "prog"),
            key(baseUrl, kind = "hls", id = identity(siteKey = "other-site")),
            key(baseUrl, kind = "hls", id = identity(workId = "work-43")),
            key(baseUrl, kind = "hls", id = identity(seasonNumber = 2)),
            key(baseUrl, kind = "hls", id = identity(episodeNumber = 4)),
            key(baseUrl, kind = "hls", id = identity(providerId = "prov-b")),
            key(baseUrl, kind = "hls", id = identity(sourceId = "src-2")),
            key(baseUrl, kind = "hls", id = identity(episodeId = "ep-4")),
        )
        assertEquals(distinct.size, distinct.toSet().size)
        distinct.forEach { assertNotEquals(base, it) }
    }

    @Test
    fun `scheme host case and query order are normalized`() {
        val a = key("HTTPS://CDN.EXAMPLE.TEST:443/a/b.mp4?z=1&a=2&token=1")
        val b = key("https://cdn.example.test/a/b.mp4?a=2&z=1&TOKEN=2")
        assertEquals(a, b)
    }

    @Test
    fun `generated key is registered to active key sink`() {
        val activeKeys = mutableSetOf<String>()
        val generated = VodCacheKeyFactory("hls", identity(), activeKeys)
            .buildCacheKey(dataSpec("https://cdn.example.test/seg1.ts"))
        assertTrue(generated in activeKeys)
    }
}
