package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [HeroFrameVisualPolicy] 的纯 JVM 测试：黑边裁剪与偏上 centerCrop 矩阵。 */
class HeroFrameVisualPolicyTest {

    @Test
    fun `pillarbox columns are cropped from both sides`() {
        val crop = HeroFrameVisualPolicy.detectCrop(200, 90) { x, _ -> x < 20 || x >= 180 }

        assertNotNull(crop)
        assertEquals(20, crop!!.left)
        assertEquals(0, crop.top)
        assertEquals(180, crop.right)
        assertEquals(90, crop.bottom)
        assertEquals(160, crop.width)
    }

    @Test
    fun `letterbox rows are cropped from top and bottom`() {
        val crop = HeroFrameVisualPolicy.detectCrop(160, 120) { _, y -> y < 15 || y >= 105 }

        assertNotNull(crop)
        assertEquals(0, crop!!.left)
        assertEquals(15, crop.top)
        assertEquals(160, crop.right)
        assertEquals(105, crop.bottom)
        assertEquals(90, crop.height)
    }

    @Test
    fun `four to three surface with letterbox yields sixteen to nine active area`() {
        val crop = HeroFrameVisualPolicy.detectCrop(160, 120) { _, y -> y < 15 || y >= 105 }

        assertEquals(16f / 9f, crop!!.width.toFloat() / crop.height, 0.02f)
    }

    @Test
    fun `all black frame is rejected instead of being trimmed into a strip`() {
        assertNull(HeroFrameVisualPolicy.detectCrop(100, 50) { _, _ -> true })
    }

    @Test
    fun `dark scene crop is capped at thirty percent per side`() {
        // 中心有亮主体，但两侧连续 40% 都偏黑；裁剪必须受 30% 上限约束。
        val crop = HeroFrameVisualPolicy.detectCrop(100, 50) { x, _ -> x < 40 || x >= 60 }

        assertNotNull(crop)
        assertTrue(crop!!.left <= (100 * HeroFrameVisualPolicy.MAX_CROP_FRACTION).toInt())
        assertTrue(100 - crop.right <= (100 * HeroFrameVisualPolicy.MAX_CROP_FRACTION).toInt())
        assertTrue(crop.width >= 100 * 0.4f)
    }

    @Test
    fun `invalid dimensions return null crop`() {
        assertNull(HeroFrameVisualPolicy.detectCrop(0, 50) { _, _ -> false })
        assertNull(HeroFrameVisualPolicy.detectCrop(50, -1) { _, _ -> false })
    }

    @Test
    fun `wide hero uses upper vertical anchor`() {
        val transform = HeroFrameVisualPolicy.centerCropTransform(
            viewWidth = 2780,
            viewHeight = 392,
            imageWidth = 640,
            imageHeight = 360,
        )

        assertNotNull(transform)
        val expectedScale = maxOf(2780f / 640f, 392f / 360f)
        assertEquals(expectedScale, transform!!.scale, 0.001f)
        assertEquals(0f, transform.dx, 0.001f)
        val expectedDy = (392f - 360f * expectedScale) * HeroFrameVisualPolicy.WIDE_VERTICAL_ANCHOR
        assertEquals(expectedDy, transform.dy, 0.001f)
        assertTrue(transform.dy < 0f)
    }

    @Test
    fun `tall hero keeps horizontal center crop`() {
        val transform = HeroFrameVisualPolicy.centerCropTransform(
            viewWidth = 400,
            viewHeight = 320,
            imageWidth = 640,
            imageHeight = 360,
        )

        assertNotNull(transform)
        val expectedScale = maxOf(400f / 640f, 320f / 360f)
        assertEquals(expectedScale, transform!!.scale, 0.001f)
        assertEquals(0f, transform.dy, 0.001f)
        assertTrue(transform.dx < 0f)
    }

    @Test
    fun `transform rejects zero dimensions`() {
        assertNull(HeroFrameVisualPolicy.centerCropTransform(0, 320, 640, 360))
        assertNull(HeroFrameVisualPolicy.centerCropTransform(400, 0, 640, 360))
        assertNull(HeroFrameVisualPolicy.centerCropTransform(400, 320, 0, 360))
        assertNull(HeroFrameVisualPolicy.centerCropTransform(400, 320, 640, 0))
    }

    @Test
    fun `vertical anchor is clamped to valid range`() {
        val transform = HeroFrameVisualPolicy.centerCropTransform(
            viewWidth = 2780,
            viewHeight = 392,
            imageWidth = 640,
            imageHeight = 360,
            verticalAnchor = 2f,
        )

        assertEquals(1f, (transform!!.dy / (392f - 360f * transform.scale)), 0.001f)
    }
}
