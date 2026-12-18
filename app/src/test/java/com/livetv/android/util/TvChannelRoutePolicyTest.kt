package com.livetv.android.util

import com.livetv.android.domain.model.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [TvChannelRoutePolicy] 纯 JVM 单元测试：
 * 覆盖 TV 端 cctv1–cctv17 直播走原生播放、cctv4k 当前暂停原生走不支持提示（TV 无 WebView）、cctv8k 等其他点播轮播拦截，
 * 保留 MGTV 与普通 IPTV 原生播放路由，以及 TV 端零 WebView 守卫。
 */
class TvChannelRoutePolicyTest {

    @Test
    fun `tv mode routes cctv live channels to native player`() {
        listOf(
            Channel(id = "cctv:cctv1", name = "CCTV-1 综合", description = "", streamUrl = ""),
            Channel(id = "cctv:cctv13", name = "CCTV-13 新闻", description = "", streamUrl = ""),
            Channel(id = "cctv:cctv17", name = "CCTV-17 农业农村", description = "", streamUrl = ""),
            Channel(id = "  CCTV:CCTV5  ", name = "CCTV-5 体育", description = "", streamUrl = ""),
        ).forEach { channel ->
            assertTrue("应识别为 CCTV 频道: ${channel.id}", TvChannelRoutePolicy.isCctvChannel(channel.id))
            assertEquals(
                "TV 端 cctv 直播应走原生: ${channel.id}",
                TvChannelRouteAction.PlayNative,
                TvChannelRoutePolicy.decide(channel),
            )
        }
    }

    @Test
    fun `tv mode intercepts cctv4k and other cctv vod as unsupported`() {
        val cctv4k = Channel(id = "cctv:cctv4k", name = "CCTV-4K 超高清", description = "", streamUrl = "")
        val cctv8k = Channel(id = "cctv:cctv8k", name = "CCTV-8K 超高清", description = "", streamUrl = "")

        assertTrue("应识别为 CCTV 频道: ${cctv4k.id}", TvChannelRoutePolicy.isCctvChannel(cctv4k.id))
        assertEquals(
            "TV 端 cctv4k 原生解密暂停，应回退不支持提示: ${cctv4k.id}",
            TvChannelRouteAction.UnsupportedCctv,
            TvChannelRoutePolicy.decide(cctv4k),
        )

        assertTrue("应识别为 CCTV 频道: ${cctv8k.id}", TvChannelRoutePolicy.isCctvChannel(cctv8k.id))
        assertEquals(
            "TV 端 cctv8k 等其他点播轮播应拦截: ${cctv8k.id}",
            TvChannelRouteAction.UnsupportedCctv,
            TvChannelRoutePolicy.decide(cctv8k),
        )
    }

    @Test
    fun `tv mode routes mgtv dynamic channels to native player`() {
        val mgtv = Channel(id = "mgtv:287", name = "金鹰卡通", description = "", streamUrl = "")

        assertFalse(TvChannelRoutePolicy.isCctvChannel(mgtv.id))
        assertEquals(TvChannelRouteAction.PlayNative, TvChannelRoutePolicy.decide(mgtv))
    }

    @Test
    fun `tv mode routes static iptv channels with streamUrl to native player`() {
        val iptv = Channel(
            id = "iptv:1",
            name = "测试频道",
            description = "",
            streamUrl = "https://example.invalid/live.m3u8",
        )

        assertFalse(TvChannelRoutePolicy.isCctvChannel(iptv.id))
        assertEquals(TvChannelRouteAction.PlayNative, TvChannelRoutePolicy.decide(iptv))
    }

    @Test
    fun `tv mode returns NoStreamUrl for non-cctv non-mgtv channels without url`() {
        val empty = Channel(id = "custom:1", name = "空源频道", description = "", streamUrl = "   ")

        assertFalse(TvChannelRoutePolicy.isCctvChannel(empty.id))
        assertEquals(TvChannelRouteAction.NoStreamUrl, TvChannelRoutePolicy.decide(empty))
    }

    @Test
    fun `tv browse fragment never imports webplayer or webview`() {
        val tvFragment = File("src/main/java/com/livetv/android/ui/MainBrowseFragment.kt")
        assertTrue(tvFragment.isFile)
        val text = tvFragment.readText(Charsets.UTF_8)
        assertFalse("TV 主页严禁引入 webplayer 包", text.contains("com.livetv.android.webplayer"))
        assertFalse("TV 主页严禁引入 android.webkit.WebView", text.contains("android.webkit.WebView"))
    }
}
