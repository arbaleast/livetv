package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [ChannelCardPalette] 与 [paletteFor] 的纯 JVM 测试。
 *
 * 覆盖 cctv_channels.json 全量内建频道、MGTV 卫星频道、4K/8K/5+ 边界、
 * 清晰度词尾归一、编号优先于分类、空输入兜底与七组 ARGB 精确值。
 */
class ChannelCardPaletteTest {

    private data class Fixture(
        val id: String,
        val name: String,
        val category: String?,
        val group: ChannelCardGroup,
    )

    @Test
    fun `all built-in cctv channels map to proposal groups and exact argb endpoints`() {
        val fixtures = listOf(
            Fixture("cctv:cctv1", "CCTV-1 综合", "综合·新闻", ChannelCardGroup.VARIETY_GALA),
            Fixture("cctv:cctv2", "CCTV-2 财经", "综合·新闻", ChannelCardGroup.NEWS),
            Fixture("cctv:cctv3", "CCTV-3 综艺", "文艺·国际", ChannelCardGroup.VARIETY_GALA),
            Fixture("cctv:cctv4", "CCTV-4 中文国际", "文艺·国际", ChannelCardGroup.NEWS),
            Fixture("cctv:cctv5", "CCTV-5 体育", "体育·少儿", ChannelCardGroup.SPORTS),
            Fixture("cctv:cctv6", "CCTV-6 电影", "影视·纪录", ChannelCardGroup.CINEMA),
            Fixture("cctv:cctv7", "CCTV-7 国防军事", "社会·科教", ChannelCardGroup.CULTURE),
            Fixture("cctv:cctv8", "CCTV-8 电视剧", "影视·纪录", ChannelCardGroup.CINEMA),
            Fixture("cctv:cctv9", "CCTV-9 纪录", "影视·纪录", ChannelCardGroup.CULTURE),
            Fixture("cctv:cctv10", "CCTV-10 科教", "社会·科教", ChannelCardGroup.CULTURE),
            Fixture("cctv:cctv11", "CCTV-11 戏曲", "文艺·国际", ChannelCardGroup.CULTURE),
            Fixture("cctv:cctv12", "CCTV-12 社会与法", "社会·科教", ChannelCardGroup.CULTURE),
            Fixture("cctv:cctv13", "CCTV-13 新闻", "综合·新闻", ChannelCardGroup.NEWS),
            Fixture("cctv:cctv14", "CCTV-14 少儿", "体育·少儿", ChannelCardGroup.CULTURE),
            Fixture("cctv:cctv15", "CCTV-15 音乐", "文艺·国际", ChannelCardGroup.CULTURE),
            Fixture("cctv:cctv16", "CCTV-16 奥林匹克", "体育·少儿", ChannelCardGroup.SPORTS),
            Fixture("cctv:cctv17", "CCTV-17 农业农村", "社会·科教", ChannelCardGroup.CULTURE),
            Fixture("cctv:cctv4k", "CCTV-4K 超高清", "超高清", ChannelCardGroup.VARIETY_GALA),
        )

        fixtures.forEach { fixture ->
            val palette = paletteFor(fixture.id, fixture.name, fixture.category)
            assertEquals("group for ${fixture.id}", fixture.group, palette.group)
            assertEquals("start for ${fixture.id}", expectedPalette[fixture.group]!!.first, palette.startColorArgb)
            assertEquals("end for ${fixture.id}", expectedPalette[fixture.group]!!.second, palette.endColorArgb)
        }
    }

    @Test
    fun `cctv4k and cctv8k are not captured by cctv4 or cctv8`() {
        assertEquals(ChannelCardGroup.VARIETY_GALA, paletteFor("cctv:cctv4k", "", null).group)
        assertEquals(ChannelCardGroup.VARIETY_GALA, paletteFor("cctv:cctv8k", "", null).group)
        assertEquals(ChannelCardGroup.NEWS, paletteFor("cctv:cctv4", "", null).group)
        assertEquals(ChannelCardGroup.CINEMA, paletteFor("cctv:cctv8", "", null).group)
        assertEquals(ChannelCardGroup.VARIETY_GALA, paletteFor("", "CCTV-4K", null).group)
        assertEquals(ChannelCardGroup.VARIETY_GALA, paletteFor("", "CCTV-8K 超高清", null).group)
    }

    @Test
    fun `plus channel resolves from id and display name variants`() {
        assertEquals(ChannelCardGroup.SPORTS, paletteFor("cctv:cctv5+", "", null).group)
        assertEquals(ChannelCardGroup.SPORTS, paletteFor("mgtv:cctv5plus", "", null).group)
        assertEquals(ChannelCardGroup.SPORTS, paletteFor("cctv:5+", "", null).group)
        assertEquals(ChannelCardGroup.SPORTS, paletteFor("", "CCTV-5+", null).group)
        assertEquals(ChannelCardGroup.SPORTS, paletteFor("", "CCTV5+ 体育", null).group)
        assertEquals(ChannelCardGroup.SPORTS, paletteFor("", "CCTV-5+ HD", null).group)
    }

    @Test
    fun `display name normalization strips only clarity suffixes`() {
        assertEquals(ChannelCardGroup.VARIETY_GALA, paletteFor("", "CCTV-1 高清", null).group)
        assertEquals(ChannelCardGroup.VARIETY_GALA, paletteFor("", "CCTV-4K 超高清", null).group)
        assertEquals(ChannelCardGroup.VARIETY_GALA, paletteFor("", "CCTV-8K FHD", null).group)
        assertEquals(ChannelCardGroup.SPORTS, paletteFor("", "CCTV-5+ FHD", null).group)
        assertEquals(ChannelCardGroup.CINEMA, paletteFor("", "CCTV-6 电影 HD", null).group)
        assertEquals(ChannelCardGroup.SATELLITE, paletteFor("", "湖南卫视 HD", null).group)
    }

    @Test
    fun `display name resolves satellite and keyword channels without stable cctv id`() {
        assertEquals(ChannelCardGroup.SATELLITE, paletteFor("mgtv:344", "湖南卫视", "热门").group)
        assertEquals(ChannelCardGroup.SATELLITE, paletteFor("mgtv:100", "芒果TV", "其他").group)
        assertEquals(ChannelCardGroup.SATELLITE, paletteFor("", "金鹰卡通", null).group)
        assertEquals(ChannelCardGroup.SPORTS, paletteFor("", "体育频道", null).group)
        assertEquals(ChannelCardGroup.CINEMA, paletteFor("", "电影频道", null).group)
        assertEquals(ChannelCardGroup.CULTURE, paletteFor("", "CCTV-9 纪录", null).group)
    }

    @Test
    fun `category fallback uses deterministic keyword order and neutral default`() {
        assertEquals(ChannelCardGroup.DEFAULT, paletteFor("", "", null).group)
        assertEquals(ChannelCardGroup.DEFAULT, paletteFor("", "", "").group)
        assertEquals(ChannelCardGroup.DEFAULT, paletteFor("", "", "热门").group)
        assertEquals(ChannelCardGroup.DEFAULT, paletteFor("", "", "其他").group)
        assertEquals(ChannelCardGroup.DEFAULT, paletteFor("", "", "央视").group)
        assertEquals(ChannelCardGroup.DEFAULT, paletteFor("", "", "超高清").group)
        assertEquals(ChannelCardGroup.SPORTS, paletteFor("", "", "体育").group)
        assertEquals(ChannelCardGroup.CINEMA, paletteFor("", "", "影视·纪录").group)
        assertEquals(ChannelCardGroup.CULTURE, paletteFor("", "", "社会·科教").group)
        assertEquals(ChannelCardGroup.VARIETY_GALA, paletteFor("", "", "文艺·国际").group)
        assertEquals(ChannelCardGroup.VARIETY_GALA, paletteFor("", "", "综合·新闻").group)
        assertEquals(ChannelCardGroup.SATELLITE, paletteFor("", "", "卫视·芒果").group)
    }

    @Test
    fun `stable id wins over conflicting display name and category`() {
        assertEquals(ChannelCardGroup.NEWS, paletteFor("cctv:cctv2", "湖南卫视", "体育").group)
        assertEquals(ChannelCardGroup.SPORTS, paletteFor("cctv:cctv5", "CCTV-9 纪录", "影视·纪录").group)
        assertEquals(ChannelCardGroup.CINEMA, paletteFor("cctv:cctv6", "CCTV-5+ 体育", "体育").group)
        assertEquals(ChannelCardGroup.VARIETY_GALA, paletteFor("cctv:cctv1", "电影频道", "电影").group)
    }

    @Test
    fun `unknown and blank inputs never throw and use neutral graphite fallback`() {
        val palette = paletteFor("", "", null)
        assertEquals(ChannelCardGroup.DEFAULT, palette.group)
        assertEquals(0xFF2C2C30.toInt(), palette.startColorArgb)
        assertEquals(0xFF161618.toInt(), palette.endColorArgb)

        assertEquals(ChannelCardGroup.DEFAULT, paletteFor("mgtv:344", "", "热门").group)
        assertEquals(ChannelCardGroup.DEFAULT, paletteFor("cctv:unknown", "未知频道", "其他").group)
        assertEquals(ChannelCardGroup.DEFAULT, paletteFor("  ", "  ", "  ").group)
    }

    private val expectedPalette = mapOf(
        ChannelCardGroup.VARIETY_GALA to Pair(0xFF7A1631.toInt(), 0xFF18181B.toInt()),
        ChannelCardGroup.SPORTS to Pair(0xFF0E4B73.toInt(), 0xFF0B3A42.toInt()),
        ChannelCardGroup.CINEMA to Pair(0xFF8C4B0C.toInt(), 0xFF211610.toInt()),
        ChannelCardGroup.SATELLITE to Pair(0xFFC25236.toInt(), 0xFF26252B.toInt()),
        ChannelCardGroup.NEWS to Pair(0xFF283054.toInt(), 0xFF161822.toInt()),
        ChannelCardGroup.CULTURE to Pair(0xFF0E4F47.toInt(), 0xFF141B1B.toInt()),
        ChannelCardGroup.DEFAULT to Pair(0xFF2C2C30.toInt(), 0xFF161618.toInt()),
    )
}
