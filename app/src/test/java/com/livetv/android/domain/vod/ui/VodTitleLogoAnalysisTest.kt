package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.stream.SessionGenerationGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-7：标题 Logo 像素分析上限、裁剪/暗色判定与迟到世代拦截。 */
class VodTitleLogoAnalysisTest {

    @Test
    fun `pixel limit skips oversized logos without scanning`() {
        assertTrue(
            VodTitleLogoPresentation.shouldAnalyzePixels(
                width = 1000,
                height = 1000,
            ),
        )
        assertFalse(
            VodTitleLogoPresentation.shouldAnalyzePixels(
                width = 1001,
                height = 1000,
            ),
        )
        assertFalse(VodTitleLogoPresentation.shouldAnalyzePixels(0, 100))
        assertFalse(VodTitleLogoPresentation.shouldAnalyzePixels(100, 0))
        assertNull(
            VodTitleLogoPresentation.analyze(
                IntArray(1),
                width = 1001,
                height = 1000,
            ),
        )
    }

    @Test
    fun `analysis preserves transparent trim bounds and dark logo detection`() {
        val width = 5
        val height = 4
        val pixels = IntArray(width * height) { 0x00000000 }
        // 2x2 黑色不透明内容位于 (2,1)..(3,2)，四周透明；裁剪后仍近方型。
        for (y in 1..2) {
            for (x in 2..3) {
                pixels[y * width + x] = 0xFF000000.toInt()
            }
        }
        val analysis = VodTitleLogoPresentation.analyze(pixels, width, height)
        assertTrue(analysis != null)
        analysis!!
        assertEquals(0, analysis.bounds.left)
        assertEquals(0, analysis.bounds.top)
        assertEquals(width - 1, analysis.bounds.right)
        assertEquals(height - 1, analysis.bounds.bottom)
        assertTrue(analysis.isDark)
        assertEquals(
            VodTitleLogoPresentation.resolveHeightTier(analysis.bounds.width, analysis.bounds.height),
            analysis.heightTier,
        )

        val white = IntArray(width * height) { 0xFFFFFFFF.toInt() }
        assertFalse(VodTitleLogoPresentation.analyze(white, width, height)!!.isDark)
    }

    @Test
    fun `fully transparent logo returns null and falls back to title text`() {
        assertNull(
            VodTitleLogoPresentation.analyze(
                IntArray(16),
                width = 4,
                height = 4,
            ),
        )
    }

    @Test
    fun `generation gate drops late first logo result after second bind`() {
        val gate = SessionGenerationGate()
        val first = gate.next()
        val second = gate.next()
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
    }
}
