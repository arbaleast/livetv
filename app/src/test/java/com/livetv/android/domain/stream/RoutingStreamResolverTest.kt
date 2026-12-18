package com.livetv.android.domain.stream

import com.livetv.android.domain.model.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RoutingStreamResolver] 的路由测试：`mgtv:` 前缀走 MGTV，`cctv1–17` 走 CCTV 直播解析器，
 * `cctv:cctv4k` 当前回退 WebView（不进入任何原生解析器），其余走静态解析器。
 */
class RoutingStreamResolverTest {

    private val mgtvResolverCalls = mutableListOf<Channel>()
    private val fallbackResolverCalls = mutableListOf<Channel>()
    private val cctvResolverCalls = mutableListOf<Channel>()
    private val cctv4kVodResolverCalls = mutableListOf<Channel>()

    private val mgtvResolver = object : StreamResolver {
        override fun resolve(channel: Channel, preferredDefinition: String?): StreamResolveResult {
            mgtvResolverCalls += channel
            return StreamResolveResult.Success(
                ResolvedStream(
                    url = "https://cdn.example.invalid/mgtv/index.m3u8",
                    headers = mapOf("Referer" to "https://www.mgtv.com/"),
                    expiresAtMs = 1_000L,
                    mimeType = StreamTypeDetector.MIME_HLS,
                    allowedHeaderHosts = setOf("mgtv.com"),
                ),
            )
        }
    }

    private val fallbackResolver = object : StreamResolver {
        override fun resolve(channel: Channel, preferredDefinition: String?): StreamResolveResult {
            fallbackResolverCalls += channel
            return StaticStreamResolver.resolve(channel, preferredDefinition)
        }
    }

    private val cctvResolver = object : StreamResolver {
        override fun resolve(channel: Channel, preferredDefinition: String?): StreamResolveResult {
            cctvResolverCalls += channel
            return StreamResolveResult.Success(
                ResolvedStream(
                    url = "https://cdn.example.invalid/cctv/index.m3u8",
                    mimeType = StreamTypeDetector.MIME_HLS,
                ),
            )
        }
    }

    private val cctv4kVodResolver = object : StreamResolver {
        override fun resolve(channel: Channel, preferredDefinition: String?): StreamResolveResult {
            cctv4kVodResolverCalls += channel
            return StreamResolveResult.Success(
                ResolvedStream(
                    url = "https://cdn.example.invalid/cctv4k/index.m3u8",
                    mimeType = StreamTypeDetector.MIME_HLS,
                ),
            )
        }
    }

    private val router = RoutingStreamResolver(
        mgtvResolver = mgtvResolver,
        fallbackResolver = fallbackResolver,
        cctvResolver = cctvResolver,
        cctv4kVodResolver = cctv4kVodResolver,
    )

    @Test
    fun `routes mgtv prefixed channel to mgtv resolver`() {
        val channel = Channel("mgtv:287", "金鹰卡通", "", "")

        val result = router.resolve(channel, null)

        assertEquals(1, mgtvResolverCalls.size)
        assertTrue(fallbackResolverCalls.isEmpty())
        assertEquals(setOf("mgtv.com"), (result as StreamResolveResult.Success).stream.allowedHeaderHosts)
    }

    @Test
    fun `routes ordinary channel to static resolver`() {
        val channel = Channel("news", "新闻", "", "https://iptv.example.invalid/live/news.m3u8")

        val result = router.resolve(channel, null)

        assertTrue(mgtvResolverCalls.isEmpty())
        assertEquals(1, fallbackResolverCalls.size)
        assertEquals("https://iptv.example.invalid/live/news.m3u8", (result as StreamResolveResult.Success).stream.url)
    }

    @Test
    fun `routes native cctv live channel to cctv resolver`() {
        val channel = Channel("cctv:cctv1", "CCTV-1", "", "")

        val result = router.resolve(channel, null)

        assertEquals(1, cctvResolverCalls.size)
        assertTrue(mgtvResolverCalls.isEmpty())
        assertTrue(fallbackResolverCalls.isEmpty())
        assertEquals("https://cdn.example.invalid/cctv/index.m3u8", (result as StreamResolveResult.Success).stream.url)
    }

    @Test
    fun `cctv4k falls back to WebView without native resolver calls`() {
        val channel = Channel("cctv:cctv4k", "CCTV-4K", "", "")

        val result = router.resolve(channel, null)

        assertTrue(RoutingStreamResolver.isCctvWebViewFallback(channel.id))
        assertTrue(cctv4kVodResolverCalls.isEmpty())
        assertTrue(cctvResolverCalls.isEmpty())
        assertEquals(1, fallbackResolverCalls.size)
        assertTrue(result is StreamResolveResult.Failure)
    }

    @Test
    fun `identifies mgtv channels by prefix`() {
        assertTrue(router.isMgtvChannel(Channel("mgtv:287", "x", "")))
        assertFalse(router.isMgtvChannel(Channel("287", "x", "")))
        assertFalse(router.isMgtvChannel(Channel("mgtv2:287", "x", "")))
    }

    @Test
    fun `identifies native cctv channels by prefix and playability`() {
        assertTrue(router.isCctvNativeChannel(Channel("cctv:cctv1", "x", "")))
        assertTrue(router.isCctvNativeChannel(Channel("cctv:cctv17", "x", "")))
        assertFalse(router.isCctvNativeChannel(Channel("cctv:cctv4k", "x", "")))
        assertFalse(router.isCctvNativeChannel(Channel("mgtv:287", "x", "")))
    }

    @Test
    fun `isCctvNativePlayable covers live range only`() {
        assertTrue(RoutingStreamResolver.isCctvNativePlayable("cctv:cctv1"))
        assertTrue(RoutingStreamResolver.isCctvNativePlayable("cctv:cctv17"))
        assertFalse(RoutingStreamResolver.isCctvNativePlayable("cctv:cctv4k"))
        assertFalse(RoutingStreamResolver.isCctvNativePlayable("  CCTV:CCTV4K  "))
        assertFalse(RoutingStreamResolver.isCctvNativePlayable("cctv:cctv8k"))
        assertFalse(RoutingStreamResolver.isCctvNativePlayable("cctv:cctv0"))
        assertFalse(RoutingStreamResolver.isCctvNativePlayable("cctv:cctv18"))
        assertFalse(RoutingStreamResolver.isCctvNativePlayable("mgtv:foo"))
        assertFalse(RoutingStreamResolver.isCctvNativePlayable(""))
        assertFalse(RoutingStreamResolver.isCctvNativePlayable(null))
    }

    @Test
    fun `isDynamicChannel covers mgtv prefix and native cctv only`() {
        assertTrue(RoutingStreamResolver.isDynamicChannel("mgtv:abc"))
        assertTrue(RoutingStreamResolver.isDynamicChannel("cctv:cctv1"))
        assertFalse(RoutingStreamResolver.isDynamicChannel("cctv:cctv4k"))
        assertFalse(RoutingStreamResolver.isDynamicChannel("cctv:cctv8k"))
        assertFalse(RoutingStreamResolver.isDynamicChannel("news"))
        assertFalse(RoutingStreamResolver.isDynamicChannel(""))
        assertFalse(RoutingStreamResolver.isDynamicChannel(null))
    }

    @Test
    fun `cctv4k is classified as WebView fallback`() {
        assertTrue(RoutingStreamResolver.isCctvWebViewFallback("cctv:cctv4k"))
        assertTrue(RoutingStreamResolver.isCctvWebViewFallback("  CCTV:CCTV4K  "))
        assertFalse(RoutingStreamResolver.isCctvWebViewFallback("cctv:cctv1"))
        assertFalse(RoutingStreamResolver.isCctvWebViewFallback("mgtv:287"))
    }
}
