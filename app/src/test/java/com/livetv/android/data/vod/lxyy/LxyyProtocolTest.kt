package com.livetv.android.data.vod.lxyy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LxyyProtocolTest {

    @Test
    fun `title identity extracts season and marker codes before normalizing`() {
        val identity = LxyyProtocol.titleIdentity("名侦探柯南 第2季 特别篇 加长版 TC")

        assertEquals("名侦探柯南", identity.normalizedTitle)
        assertEquals(2, identity.season)
        assertEquals(setOf("SPL", "EX", "TC"), identity.markers)
    }

    @Test
    fun `work id roundtrips yearless and typed identities`() {
        val key = LxyyWorkKey(
            normalizedTitle = "流浪地球",
            year = null,
            mediaType = LxyyMediaType.MOVIE,
            season = null,
            markers = setOf("DC", "TC"),
        )

        val encoded = LxyyProtocol.encodeWorkId(key)
        assertTrue(encoded!!.startsWith("lxyy-1."))
        assertFalse(encoded.contains('='))
        assertTrue(encoded.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' })
        assertEquals(key, LxyyProtocol.decodeWorkId(encoded))
    }

    @Test
    fun `work id rejects malformed versions fields years and marker ordering`() {
        assertNull(LxyyProtocol.decodeWorkId("lxyy-2.AA.n.m.sx.0"))
        assertNull(LxyyProtocol.decodeWorkId("lxyy-1.AA.24.m.sx.0"))
        assertNull(LxyyProtocol.decodeWorkId("lxyy-1.AA.n.z.sx.0"))
        assertNull(LxyyProtocol.decodeWorkId("lxyy-1.AA.n.m.sx.TC-DC"))
        assertNull(LxyyProtocol.decodeWorkId("lxyy-1.AA.n.m.sa.0"))
    }

    @Test
    fun `source and episode ids are reversible and keep spaces normalized`() {
        val sourceId = LxyyProtocol.encodeSourceId("360zy", "360zy", "upstream-9")!!
        assertEquals(
            LxyySourceKey("360zy", "360zy", "upstream-9"),
            LxyyProtocol.decodeSourceId(sourceId),
        )

        val episodeId = LxyyProtocol.encodeEpisodeId("mj", "mjzy", "第  1\u00A0集 ")!!
        val decoded = LxyyProtocol.decodeEpisodeId(episodeId)!!
        assertEquals("mj", decoded.source)
        assertEquals("mjzy", decoded.group)
        assertEquals("第 1 集", decoded.normalizedName)
        assertEquals(episodeId, LxyyProtocol.encodeEpisodeId("mj", "mjzy", "第 1 集"))
    }

    @Test
    fun `protocol urls percent encode parameters and reject non direct sources`() {
        assertEquals(listOf("mj", "360zy", "ik", "md"), LxyyProtocol.DIRECT_SOURCES)
        assertTrue(LxyyProtocol.EXCLUDED_SOURCES.containsAll(listOf("jl", "dytt")))
        assertFalse(LxyyProtocol.isDirectSource("jl"))
        assertFalse(LxyyProtocol.isDirectSource("dytt"))
        assertEquals(
            "https://tv.lxyy.club/api/proxy.php?action=search&wd=%E4%B8%89%E4%BD%93%202&page=1",
            LxyyProtocol.searchUrl("  三体 2 ", 1),
        )
        assertNull(LxyyProtocol.searchUrl(" ", 1))
        assertNull(LxyyProtocol.searchUrl("三体", 0))
        assertEquals(
            "https://tv.lxyy.club/api/proxy.php?action=detail&source=mj&id=abc-1",
            LxyyProtocol.detailUrl("mj", "abc-1"),
        )
        assertNull(LxyyProtocol.detailUrl("jlplayer", "1"))
        assertNull(LxyyProtocol.detailUrl("jl", "1"))
        assertNull(LxyyProtocol.detailUrl("dytt", "1"))
    }

    @Test
    fun `only direct https m3u8 paths are accepted`() {
        assertTrue(LxyyProtocol.isDirectHttpsHls("https://cdn.example.invalid/a/index.M3U8?token=x#frag"))
        assertFalse(LxyyProtocol.isDirectHttpsHls("http://cdn.example.invalid/a/index.m3u8"))
        assertFalse(LxyyProtocol.isDirectHttpsHls("https://cdn.example.invalid/a/index.mp4"))
        assertTrue(LxyyProtocol.isDirectHttpsHls("https://cdn.example.invalid/index.m3u8"))
        assertFalse(LxyyProtocol.isDirectHttpsHls("https://127.0.0.1/index.m3u8"))
    }

    @Test
    fun `media type classification follows the documented precedence`() {
        assertEquals(LxyyMediaType.SERIES, LxyyProtocol.mediaType("国产剧"))
        assertEquals(LxyyMediaType.SERIES, LxyyProtocol.mediaType("番剧"))
        assertEquals(LxyyMediaType.MOVIE, LxyyProtocol.mediaType("科幻片"))
        assertEquals(LxyyMediaType.MOVIE, LxyyProtocol.mediaType("电影"))
        assertEquals(LxyyMediaType.MOVIE, LxyyProtocol.mediaType("纪录片"))
        assertEquals(LxyyMediaType.UNKNOWN, LxyyProtocol.mediaType("其他"))
    }

    @Test
    fun `parse year accepts bounded years and valid ranges including trailing separators`() {
        assertEquals(2023, LxyyProtocol.parseYear("2023"))
        assertEquals(1900, LxyyProtocol.parseYear("1900"))
        assertEquals(2100, LxyyProtocol.parseYear("2100"))
        assertEquals(2023, LxyyProtocol.parseYear("2023–2024"))
        assertEquals(2023, LxyyProtocol.parseYear("2023-2023"))
        assertEquals(2023, LxyyProtocol.parseYear("2023 ~ 2025"))
        assertEquals(2023, LxyyProtocol.parseYear("2023—2025"))
        assertEquals(2023, LxyyProtocol.parseYear("2023～2025"))
        assertEquals(2019, LxyyProtocol.parseYear("2019–"))
        assertEquals(2019, LxyyProtocol.parseYear("2019-"))
        assertEquals(2019, LxyyProtocol.parseYear("2019—"))
        assertEquals(2019, LxyyProtocol.parseYear("2019~"))
        assertEquals(2019, LxyyProtocol.parseYear("2019～"))
        assertEquals(2019, LxyyProtocol.parseYear("2019 – 2021"))

        listOf(
            "1899",
            "2101",
            "2024-2023",
            "24",
            "20234",
            "2023/2024",
            "2023--2024",
            "2023-20245",
            "2019-05-01",
            "2019-05",
            "未定",
            "2023年",
        ).forEach { raw ->
            assertNull(raw, LxyyProtocol.parseYear(raw))
        }
    }

    @Test
    fun `work id year must stay in protocol range`() {
        assertNull(
            LxyyProtocol.encodeWorkId(
                LxyyProtocol.workKey("三体", 1800, "国产剧"),
            ),
        )
        assertNull(
            LxyyProtocol.encodeWorkId(
                LxyyProtocol.workKey("三体", 2101, "国产剧"),
            ),
        )
        assertNull(LxyyProtocol.decodeWorkId("lxyy-1.AA.1800.m.sx.0"))
        assertNull(LxyyProtocol.decodeWorkId("lxyy-1.AA.2101.m.sx.0"))
        val lower = LxyyProtocol.encodeWorkId(LxyyProtocol.workKey("三体", 1900, "国产剧"))!!
        val upper = LxyyProtocol.encodeWorkId(LxyyProtocol.workKey("三体", 2100, "国产剧"))!!
        assertEquals(1900, LxyyProtocol.decodeWorkId(lower)!!.year)
        assertEquals(2100, LxyyProtocol.decodeWorkId(upper)!!.year)
    }
}
