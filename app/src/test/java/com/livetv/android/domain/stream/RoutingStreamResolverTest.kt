package com.livetv.android.domain.stream

import com.livetv.android.domain.model.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RoutingStreamResolver] 的路由测试：`mgtv:` 前缀走 MGTV，其余走静态解析器。
 */
class RoutingStreamResolverTest {

    private val mgtvResolverCalls = mutableListOf<Channel>()
    private val fallbackResolverCalls = mutableListOf<Channel>()
    private val cctvResolverCalls = mutableListOf<Channel>()

    /** 模拟 cctv1–cctv17 直播可原生播放；4k/8k 不可。 */
    private val isCctvNativePlayable: (String) -> Boolean = { id ->
        val key = id.removePrefix("cctv:").lowercase()
        val number = key.removePrefix("cctv").toIntOrNull()
        number != null && number in 1..17 && key == "cctv$number"
    }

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

    private val router = RoutingStreamResolver(
        mgtvResolver = mgtvResolver,
        fallbackResolver = fallbackResolver,
        cctvResolver = cctvResolver,
        isCctvNativePlayable = isCctvNativePlayable,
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
    fun `falls back to static resolver for cctv vod channels`() {
        val channel = Channel("cctv:cctv4k", "CCTV-4K", "", "")

        router.resolve(channel, null)

        assertTrue(cctvResolverCalls.isEmpty())
        assertEquals(1, fallbackResolverCalls.size)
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
}
