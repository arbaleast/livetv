package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlayerTouchGestureMath] 纯 JVM 单元测试：覆盖边缘防误触、亮度/音量手势步进与画面比例循环。
 */
class PlayerTouchGestureMathTest {

    @Test
    fun `aspect mode cycles FIT to FILL to ZOOM and back to FIT`() {
        assertEquals(PlayerTouchGestureMath.AspectMode.FILL, PlayerTouchGestureMath.AspectMode.FIT.next())
        assertEquals(PlayerTouchGestureMath.AspectMode.ZOOM, PlayerTouchGestureMath.AspectMode.FILL.next())
        assertEquals(PlayerTouchGestureMath.AspectMode.FIT, PlayerTouchGestureMath.AspectMode.ZOOM.next())
    }

    @Test
    fun `edge exclusion zone protects left and right swipe-back margins`() {
        // 宽度 1000px，边缘保留 60px -> [0, 60) 与 (940, 1000] 被排除，中间 [60, 940] 允许手势
        assertTrue(PlayerTouchGestureMath.isInEdgeExclusionZone(xPx = 0f, viewWidthPx = 1000, edgeExclusionPx = 60f))
        assertTrue(PlayerTouchGestureMath.isInEdgeExclusionZone(xPx = 59.9f, viewWidthPx = 1000, edgeExclusionPx = 60f))
        assertFalse(PlayerTouchGestureMath.isInEdgeExclusionZone(xPx = 60f, viewWidthPx = 1000, edgeExclusionPx = 60f))
        assertFalse(PlayerTouchGestureMath.isInEdgeExclusionZone(xPx = 500f, viewWidthPx = 1000, edgeExclusionPx = 60f))
        assertFalse(PlayerTouchGestureMath.isInEdgeExclusionZone(xPx = 940f, viewWidthPx = 1000, edgeExclusionPx = 60f))
        assertTrue(PlayerTouchGestureMath.isInEdgeExclusionZone(xPx = 940.1f, viewWidthPx = 1000, edgeExclusionPx = 60f))
        assertTrue(PlayerTouchGestureMath.isInEdgeExclusionZone(xPx = 1000f, viewWidthPx = 1000, edgeExclusionPx = 60f))
    }

    @Test
    fun `edge exclusion handles degenerate dimensions safely`() {
        assertTrue(PlayerTouchGestureMath.isInEdgeExclusionZone(xPx = 10f, viewWidthPx = 0, edgeExclusionPx = 60f))
        assertFalse(PlayerTouchGestureMath.isInEdgeExclusionZone(xPx = 10f, viewWidthPx = 1000, edgeExclusionPx = 0f))
    }

    @Test
    fun `dragging up increases brightness and clamps within safe bounds`() {
        // 高度 1000px，满行程 60%（600px）对应 1.0 亮度变化 -> 向上滑 300px = +0.5
        val brighter = PlayerTouchGestureMath.adjustBrightness(
            currentBrightness = 0.25f,
            deltaY = -300f,
            viewHeightPx = 1000,
        )
        assertEquals(0.75f, brighter, 0.001f)

        // 超过上限钳位到 1.0
        val maxClamped = PlayerTouchGestureMath.adjustBrightness(
            currentBrightness = 0.8f,
            deltaY = -400f,
            viewHeightPx = 1000,
        )
        assertEquals(1.0f, maxClamped, 0.001f)

        // 向下滑超过下限钳位到 0.01（OLED 夜间保底不黑屏）
        val minClamped = PlayerTouchGestureMath.adjustBrightness(
            currentBrightness = 0.2f,
            deltaY = 400f,
            viewHeightPx = 1000,
        )
        assertEquals(0.01f, minClamped, 0.001f)
    }

    @Test
    fun `negative system-default brightness starts from 0_5 baseline`() {
        val adjusted = PlayerTouchGestureMath.adjustBrightness(
            currentBrightness = -1.0f,
            deltaY = -150f,
            viewHeightPx = 1000,
        )
        // 0.5 + (150 / 600) = 0.75
        assertEquals(0.75f, adjusted, 0.001f)
    }

    @Test
    fun `dragging up increases volume and clamps between 0 and maxVolume`() {
        // 高度 1000px，满行程 60%（600px）对应 maxVolume=15 -> 向上滑 200px = +5
        assertEquals(
            10,
            PlayerTouchGestureMath.adjustVolume(currentVolume = 5, maxVolume = 15, deltaY = -200f, viewHeightPx = 1000),
        )
        // 向下滑 200px = -5 -> 0
        assertEquals(
            0,
            PlayerTouchGestureMath.adjustVolume(currentVolume = 5, maxVolume = 15, deltaY = 200f, viewHeightPx = 1000),
        )
        // 超过最大值钳位到 15
        assertEquals(
            15,
            PlayerTouchGestureMath.adjustVolume(currentVolume = 12, maxVolume = 15, deltaY = -500f, viewHeightPx = 1000),
        )
        // maxVolume <= 0 返回 0
        assertEquals(
            0,
            PlayerTouchGestureMath.adjustVolume(currentVolume = 0, maxVolume = 0, deltaY = -200f, viewHeightPx = 1000),
        )
    }

    @Test
    fun `toPercent rounds and clamps into 0 to 100`() {
        assertEquals(0, PlayerTouchGestureMath.toPercent(-0.2f))
        assertEquals(5, PlayerTouchGestureMath.toPercent(0.05f))
        assertEquals(75, PlayerTouchGestureMath.toPercent(0.75f))
        assertEquals(100, PlayerTouchGestureMath.toPercent(1.4f))
    }

    @Test
    fun `four-edge exclusion combines WindowInsets for landscape cutout and portrait bars`() {
        // 全屏横屏左挖孔（density=2f, safeLeft=96px > 48px, safeTop=0, safeBottom=0）
        val landscapeCutout = PlayerTouchGestureMath.computeEdgeExclusionInsets(
            density = 2f,
            safeLeftPx = 96,
            safeTopPx = 0,
            safeRightPx = 0,
            safeBottomPx = 0,
        )
        assertEquals(96f, landscapeCutout.leftPx, 0.001f)
        assertEquals(56f, landscapeCutout.topPx, 0.001f) // maxOf(28*2, 0+12*2)
        assertEquals(48f, landscapeCutout.rightPx, 0.001f)
        assertEquals(48f, landscapeCutout.bottomPx, 0.001f)
        assertTrue(PlayerTouchGestureMath.isInEdgeExclusionZone(90f, 300f, 2000, 1000, landscapeCutout))
        assertFalse(PlayerTouchGestureMath.isInEdgeExclusionZone(100f, 300f, 2000, 1000, landscapeCutout))
        assertTrue(PlayerTouchGestureMath.isInEdgeExclusionZone(500f, 50f, 2000, 1000, landscapeCutout))
        assertTrue(PlayerTouchGestureMath.isInEdgeExclusionZone(500f, 960f, 2000, 1000, landscapeCutout))

        // 竖屏状态栏 + 底部导航条（density=3f, safeTop=120px, safeBottom=108px）
        val portraitBars = PlayerTouchGestureMath.computeEdgeExclusionInsets(
            density = 3f,
            safeLeftPx = 0,
            safeTopPx = 120,
            safeRightPx = 0,
            safeBottomPx = 108,
        )
        assertEquals(72f, portraitBars.leftPx, 0.001f)
        assertEquals(156f, portraitBars.topPx, 0.001f) // maxOf(28*3, 120 + 12*3)
        assertEquals(108f, portraitBars.bottomPx, 0.001f)
        assertTrue(PlayerTouchGestureMath.isInEdgeExclusionZone(500f, 150f, 1080, 2400, portraitBars))
        assertFalse(PlayerTouchGestureMath.isInEdgeExclusionZone(500f, 160f, 1080, 2400, portraitBars))
        assertTrue(PlayerTouchGestureMath.isInEdgeExclusionZone(500f, 2300f, 1080, 2400, portraitBars))
    }

    @Test
    fun `system brightness normalization supports 255 4095 8191 and fallback`() {
        assertEquals(0.01f, PlayerTouchGestureMath.normalizeSystemBrightness(0), 0.001f)
        assertEquals(1.0f, PlayerTouchGestureMath.normalizeSystemBrightness(255), 0.001f)
        assertEquals(2048f / 4095f, PlayerTouchGestureMath.normalizeSystemBrightness(2048), 0.001f)
        assertEquals(4096f / 8191f, PlayerTouchGestureMath.normalizeSystemBrightness(4096), 0.001f)
        assertEquals(PlayerTouchGestureMath.DEFAULT_BRIGHTNESS, PlayerTouchGestureMath.normalizeSystemBrightness(-1), 0.001f)
        assertEquals(PlayerTouchGestureMath.DEFAULT_BRIGHTNESS, PlayerTouchGestureMath.normalizeSystemBrightness(99999), 0.001f)
    }

    @Test
    fun `brightnessToPercent linearly maps 0_01f to 0 and 1_0f to 100`() {
        assertEquals(0, PlayerTouchGestureMath.brightnessToPercent(0.01f))
        assertEquals(0, PlayerTouchGestureMath.brightnessToPercent(0.0f))
        assertEquals(50, PlayerTouchGestureMath.brightnessToPercent(0.505f))
        assertEquals(100, PlayerTouchGestureMath.brightnessToPercent(1.0f))
    }

    @Test
    fun `volume fraction adjusts smoothly and maps to integer stream index`() {
        val f1 = PlayerTouchGestureMath.adjustVolumeFraction(0.5f, deltaY = -6f, viewHeightPx = 1000)
        assertEquals(0.51f, f1, 0.001f)
        assertEquals(51, PlayerTouchGestureMath.toPercent(f1))
        assertEquals(8, PlayerTouchGestureMath.volumeFractionToStreamIndex(f1, maxVolume = 15))
        assertEquals(0, PlayerTouchGestureMath.volumeFractionToStreamIndex(0f, maxVolume = 15))
        assertEquals(15, PlayerTouchGestureMath.volumeFractionToStreamIndex(1f, maxVolume = 15))
    }
}
