package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** VOD 播放页左上角三段式副标题格式化纯 JVM 单测。 */
class VodPlayerSubtitleFormatterTest {

    @Test
    fun `formats full three-segment subtitle and strips generic prefixes`() {
        assertEquals(
            "720p · ikanbot · xlm3u8",
            VodPlayerSubtitleFormatter.format("720p", "ikanbot", "优选线路 · xlm3u8"),
        )
        assertEquals(
            "1080P · ikanbot · gsm3u8",
            VodPlayerSubtitleFormatter.format("1080P", null, "优选线路 · gsm3u8"),
        )
        assertEquals(
            "720p · ncat22 · 云播",
            VodPlayerSubtitleFormatter.format("720p", null, "高速线路 · 云播"),
        )
    }

    @Test
    fun `omits missing segments cleanly with zero dangling dots or placeholders`() {
        assertEquals(
            "ikanbot · gsm3u8",
            VodPlayerSubtitleFormatter.format(null, "ikanbot", "gsm3u8"),
        )
        assertEquals(
            "720p",
            VodPlayerSubtitleFormatter.format("720p", null, null),
        )
        assertEquals(
            "720p · 星帆",
            VodPlayerSubtitleFormatter.format("720p", null, "星帆线路"),
        )
        assertEquals(
            "720p · ikanbot",
            VodPlayerSubtitleFormatter.format("720p", "ikanbot", "ikanbot"),
        )
        assertNull(VodPlayerSubtitleFormatter.format(null, null, "未知来源"))
        assertNull(VodPlayerSubtitleFormatter.format("", "", ""))
    }

    @Test
    fun `rejects url domain ip and query shaped inputs via whitelist check`() {
        assertEquals(
            "720p · ikanbot",
            VodPlayerSubtitleFormatter.format("720p", "ikanbot", "https://cdn.example.com/play.m3u8?token=abc"),
        )
        assertEquals(
            "720p",
            VodPlayerSubtitleFormatter.format("720p", "192.168.1.10", "v.gsuus.com"),
        )
        assertNull(
            VodPlayerSubtitleFormatter.format(null, "evil.com", "foo=bar&token=123"),
        )
    }
}
