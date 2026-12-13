package com.livetv.android.data.cctv

import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.stream.Clock
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.stream.StreamResolveResult
import com.livetv.android.domain.stream.StreamTypeDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CctvDnStreamResolver] 纯 JVM 单元测试：注入假 [CctvDnFetcher] 与固定时钟，
 * 不联网，覆盖直播频道范围校验、成功映射、各类失败映射与 TTL。
 */
class CctvDnStreamResolverTest {

    private val fixedClock = Clock { 1_000_000L }
    private val hls = "https://cdn.example.invalid/vdn/index.m3u8"

    private fun resolverWith(fetcher: CctvDnFetcher) = CctvDnStreamResolver(
        fetcher = fetcher,
        clock = fixedClock,
    )

    private fun channel(id: String) = Channel(id, "name", "")

    @Test
    fun `maps successful auth to native hls stream with ttl`() {
        val fetcher = CctvDnFetcher {
            CctvDnFetchResult.RawJson("""{"ack":"yes","status":"1","play":"1","manifest":{"hls_cdrm":"$hls"}}""")
        }
        val result = resolverWith(fetcher).resolve(channel("cctv:cctv1"), null)

        assertTrue(result is StreamResolveResult.Success)
        val stream = (result as StreamResolveResult.Success).stream
        assertEquals(hls, stream.url)
        assertEquals(StreamTypeDetector.MIME_HLS, stream.mimeType)
        assertEquals(1_000_000L + CctvDnStreamResolver.TTL_MS, stream.expiresAtMs)
        assertTrue(stream.headers.isEmpty())
        assertTrue(stream.allowedHeaderHosts.isEmpty())
        assertTrue("cdrm 直播分片需本地解密", stream.requiresDecrypt)
    }

    @Test
    fun `rejects vod channels as unsupported without fetching`() {
        var fetched = false
        val fetcher = CctvDnFetcher {
            fetched = true
            CctvDnFetchResult.RawJson("{}")
        }
        val resolver = resolverWith(fetcher)

        listOf("cctv:cctv4k", "cctv:cctv8k", "cctv:unknown", "mgtv:287").forEach { id ->
            val result = resolver.resolve(channel(id), null)
            assertTrue("$id 应为 UNSUPPORTED_SOURCE", result is StreamResolveResult.Failure)
            assertEquals(
                StreamResolveError.UNSUPPORTED_SOURCE,
                (result as StreamResolveResult.Failure).error,
            )
        }
        assertEquals("不支持的频道不应发起抓取", false, fetched)
    }

    @Test
    fun `maps auth rejected json to forbidden`() {
        val fetcher = CctvDnFetcher { CctvDnFetchResult.RawJson("""{"ack":"no","status":"23"}""") }

        val result = resolverWith(fetcher).resolve(channel("cctv:cctv1"), null)

        assertEquals(StreamResolveError.HTTP_FORBIDDEN, (result as StreamResolveResult.Failure).error)
    }

    @Test
    fun `maps http errors by status code`() {
        val cases = mapOf(
            403 to StreamResolveError.HTTP_FORBIDDEN,
            404 to StreamResolveError.HTTP_NOT_FOUND,
            429 to StreamResolveError.HTTP_RATE_LIMITED,
            500 to StreamResolveError.NETWORK_ERROR,
        )
        cases.forEach { (code, expected) ->
            val fetcher = CctvDnFetcher { CctvDnFetchResult.HttpError(code, "err") }
            val result = resolverWith(fetcher).resolve(channel("cctv:cctv1"), null)
            assertEquals("HTTP $code 映射", expected, (result as StreamResolveResult.Failure).error)
        }
    }

    @Test
    fun `maps network error to network error`() {
        val fetcher = CctvDnFetcher { CctvDnFetchResult.NetworkError("timeout") }

        val result = resolverWith(fetcher).resolve(channel("cctv:cctv1"), null)

        assertEquals(StreamResolveError.NETWORK_ERROR, (result as StreamResolveResult.Failure).error)
    }

    @Test
    fun `channel key extraction and playability helpers`() {
        assertEquals("cctv1", CctvDnStreamResolver.extractCctvKey(channel("cctv:cctv1")))
        assertEquals("cctv5", CctvDnStreamResolver.extractCctvKey(channel("  CCTV:CCTV5  ")))
        assertNull(CctvDnStreamResolver.extractCctvKey(channel("mgtv:287")))

        assertTrue(CctvDnStreamResolver.isLiveChannelKey("cctv1"))
        assertTrue(CctvDnStreamResolver.isLiveChannelKey("cctv17"))
        assertEquals(false, CctvDnStreamResolver.isLiveChannelKey("cctv18"))
        assertEquals(false, CctvDnStreamResolver.isLiveChannelKey("cctv4k"))

        assertTrue(CctvDnStreamResolver.isNativePlayable("cctv:cctv1"))
        assertEquals(false, CctvDnStreamResolver.isNativePlayable("cctv:cctv4k"))
    }
}
