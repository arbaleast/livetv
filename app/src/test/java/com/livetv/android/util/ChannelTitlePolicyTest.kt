package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** [ChannelTitlePolicy] 的纯 JVM 测试：连字符归一与 Hero 副标题组装优先级。 */
class ChannelTitlePolicyTest {

    // ---- normalizeHyphen ----

    @Test
    fun `spaced hyphen collapses to compact form`() {
        assertEquals("CCTV-1", ChannelTitlePolicy.normalizeHyphen("CCTV - 1"))
    }

    @Test
    fun `fullwidth hyphen is normalized`() {
        assertEquals("CCTV-1", ChannelTitlePolicy.normalizeHyphen("CCTV－1"))
    }

    @Test
    fun `em dash is normalized`() {
        assertEquals("CCTV-1", ChannelTitlePolicy.normalizeHyphen("CCTV—1"))
    }

    @Test
    fun `space before hyphen is removed`() {
        assertEquals("CCTV-1", ChannelTitlePolicy.normalizeHyphen("CCTV -1"))
    }

    @Test
    fun `space after hyphen is removed`() {
        assertEquals("CCTV-1", ChannelTitlePolicy.normalizeHyphen("CCTV- 1"))
    }

    @Test
    fun `plain text without hyphen stays untouched`() {
        assertEquals("CCTV 综合高清", ChannelTitlePolicy.normalizeHyphen("CCTV 综合高清"))
        assertEquals("新闻直播", ChannelTitlePolicy.normalizeHyphen("新闻直播"))
        assertEquals("CCTV-1 高清", ChannelTitlePolicy.normalizeHyphen("CCTV-1 高清"))
    }

    @Test
    fun `en dash is normalized too`() {
        assertEquals("CCTV-1", ChannelTitlePolicy.normalizeHyphen("CCTV–1"))
    }

    @Test
    fun `spaced en dash is normalized too`() {
        assertEquals("CCTV-13", ChannelTitlePolicy.normalizeHyphen("CCTV – 13"))
    }

    @Test
    fun `empty input returns empty`() {
        assertEquals("", ChannelTitlePolicy.normalizeHyphen(""))
    }

    // ---- formatHeroSubtitle ----

    @Test
    fun `current program takes priority over channel subtitle`() {
        assertEquals(
            "CCTV-1 · 新闻联播",
            ChannelTitlePolicy.formatHeroSubtitle("CCTV-1", "新闻联播"),
        )
    }

    @Test
    fun `blank subtitle falls back to program alone`() {
        assertEquals("新闻联播", ChannelTitlePolicy.formatHeroSubtitle(null, "新闻联播"))
        assertEquals("新闻联播", ChannelTitlePolicy.formatHeroSubtitle("   ", "新闻联播"))
    }

    @Test
    fun `no current program falls back to non blank channel subtitle`() {
        assertEquals("CCTV-1", ChannelTitlePolicy.formatHeroSubtitle("CCTV-1", null))
        assertEquals("CCTV-1", ChannelTitlePolicy.formatHeroSubtitle("CCTV-1", "   "))
    }

    @Test
    fun `empty and blank inputs yield empty string`() {
        assertEquals("", ChannelTitlePolicy.formatHeroSubtitle(null, null))
        assertEquals("", ChannelTitlePolicy.formatHeroSubtitle("", ""))
        assertEquals("", ChannelTitlePolicy.formatHeroSubtitle("   ", "   "))
    }

    @Test
    fun `parts are trimmed before joining`() {
        assertEquals(
            "CCTV-1 · 新闻联播",
            ChannelTitlePolicy.formatHeroSubtitle("  CCTV-1  ", "  新闻联播  "),
        )
    }

    @Test
    fun `duplicate connectors are avoided`() {
        assertEquals(
            "CCTV-1 · 新闻联播",
            ChannelTitlePolicy.formatHeroSubtitle("CCTV-1 ·", "· 新闻联播"),
        )
    }

    // ---- splitStationAndSubtitle ----

    @Test
    fun `splits glued and spaced station codes from chinese subtitle`() {
        assertEquals("CCTV-2" to "财经", ChannelTitlePolicy.splitStationAndSubtitle("CCTV-2财经"))
        assertEquals("CCTV-4" to "中文国际", ChannelTitlePolicy.splitStationAndSubtitle("CCTV-4中文国际"))
        assertEquals("CCTV-2" to "财经", ChannelTitlePolicy.splitStationAndSubtitle("CCTV - 2 财经"))
        assertEquals("CCTV-13" to "新闻", ChannelTitlePolicy.splitStationAndSubtitle("CCTV - 13 新闻"))
        assertEquals("CCTV-5+" to "体育赛事", ChannelTitlePolicy.splitStationAndSubtitle("CCTV-5+体育赛事"))
        assertEquals("CCTV-4K" to "超高清", ChannelTitlePolicy.splitStationAndSubtitle("CCTV-4K超高清"))
        assertEquals("CGTN" to "纪录", ChannelTitlePolicy.splitStationAndSubtitle("CGTN 纪录"))
    }

    @Test
    fun `keeps full name when no station code prefix or no subtitle`() {
        assertEquals("湖南卫视" to "", ChannelTitlePolicy.splitStationAndSubtitle("湖南卫视"))
        assertEquals("CCTV-1" to "", ChannelTitlePolicy.splitStationAndSubtitle("CCTV-1"))
        assertEquals("" to "", ChannelTitlePolicy.splitStationAndSubtitle("   "))
    }
}
