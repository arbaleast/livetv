package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** TMDB 中文艺术字（Logo）优选纯函数单测。 */
class TmdbLogoSelectorTest {

    @Test
    fun `prefers landscape high-vote chinese logo over square or lower-rated ones`() {
        val candidates = listOf(
            TmdbLogoCandidate(filePath = "/en_wide.png", iso6391 = "en", aspectRatio = 3.0, voteAverage = 9.0, voteCount = 50),
            TmdbLogoCandidate(filePath = "/zh_square.png", iso6391 = "zh", aspectRatio = 1.0, voteAverage = 9.5, voteCount = 20),
            TmdbLogoCandidate(filePath = "/zh_low.png", iso6391 = "zh-CN", aspectRatio = 2.5, voteAverage = 5.0, voteCount = 10),
            TmdbLogoCandidate(filePath = "/zh_best.png", iso6391 = "zh", aspectRatio = 2.2, voteAverage = 8.4, voteCount = 12),
        )
        val url = TmdbLogoSelector.selectChineseLogoUrl(candidates)
        assertEquals("https://image.tmdb.org/t/p/w500/zh_best.png", url)
    }

    @Test
    fun `converts svg logo path to w500 png and honors custom proxy imageBase`() {
        val candidates = listOf(
            TmdbLogoCandidate(filePath = "/zh_vector.SVG", iso6391 = "zh-TW", aspectRatio = 2.0, voteAverage = 7.0, voteCount = 5),
        )
        val url = TmdbLogoSelector.selectChineseLogoUrl(
            candidates = candidates,
            imageBase = "https://proxy.example.com/t/p/",
        )
        assertEquals("https://proxy.example.com/t/p/w500/zh_vector.png", url)
    }

    @Test
    fun `returns null when only english or no logos exist so UI falls back to text title`() {
        val englishOnly = listOf(
            TmdbLogoCandidate(filePath = "/en_only.png", iso6391 = "en", aspectRatio = 2.5, voteAverage = 9.0, voteCount = 100),
            TmdbLogoCandidate(filePath = "/null_lang.png", iso6391 = null, aspectRatio = 2.5, voteAverage = 9.0, voteCount = 100),
        )
        assertNull(TmdbLogoSelector.selectChineseLogoUrl(englishOnly))
        assertNull(TmdbLogoSelector.selectChineseLogoUrl(emptyList()))
    }

    @Test
    fun `height tier distinguishes wide medium and square logos`() {
        assertEquals(
            com.livetv.android.domain.vod.ui.VodLogoHeightTier.WIDE,
            com.livetv.android.domain.vod.ui.VodTitleLogoPresentation.resolveHeightTier(500, 180),
        )
        assertEquals(
            com.livetv.android.domain.vod.ui.VodLogoHeightTier.MEDIUM,
            com.livetv.android.domain.vod.ui.VodTitleLogoPresentation.resolveHeightTier(360, 200),
        )
        assertEquals(
            com.livetv.android.domain.vod.ui.VodLogoHeightTier.SQUARE,
            com.livetv.android.domain.vod.ui.VodTitleLogoPresentation.resolveHeightTier(306, 281),
        )
    }

    @Test
    fun `alpha trim crops transparent margins with 2px padding and rejects fully transparent bitmaps`() {
        val w = 20
        val h = 10
        val pixels = IntArray(w * h) // all 0x00000000 (transparent)
        assertNull(com.livetv.android.domain.vod.ui.VodTitleLogoPresentation.computeTrimmedBounds(pixels, w, h))

        // 在 (6..13, 3..6) 填充非透明像素（8x4 -> 裁剪+2px余量后为 4..15 x 1..8 = 12x8，aspectRatio=1.5 -> MEDIUM）
        for (y in 3..6) {
            for (x in 6..13) {
                pixels[y * w + x] = 0xFFFFFFFF.toInt()
            }
        }
        val bounds = com.livetv.android.domain.vod.ui.VodTitleLogoPresentation.computeTrimmedBounds(pixels, w, h)!!
        assertEquals(4, bounds.left)
        assertEquals(1, bounds.top)
        assertEquals(15, bounds.right)
        assertEquals(8, bounds.bottom)
        assertEquals(12, bounds.width)
        assertEquals(8, bounds.height)
        assertEquals(
            com.livetv.android.domain.vod.ui.VodLogoHeightTier.MEDIUM,
            com.livetv.android.domain.vod.ui.VodTitleLogoPresentation.resolveHeightTier(bounds.width, bounds.height),
        )
    }

    @Test
    fun `dark logo detection flags black strokes on transparent png and preserves bright logos`() {
        val transparent = 0x00000000
        val opaqueBlack = 0xFF101010.toInt()
        val opaqueGold = 0xFFE6B84C.toInt()
        val opaqueWhite = 0xFFF5F5F5.toInt()

        // 黑字透明底 -> 判定为深色徽标需转白
        assertEquals(
            true,
            com.livetv.android.domain.vod.ui.VodTitleLogoPresentation.isDarkLogo(
                intArrayOf(transparent, transparent, opaqueBlack, opaqueBlack),
            ),
        )
        // 金色/亮色徽标 -> 保持原色
        assertEquals(
            false,
            com.livetv.android.domain.vod.ui.VodTitleLogoPresentation.isDarkLogo(
                intArrayOf(transparent, opaqueGold, opaqueWhite),
            ),
        )
    }
}
