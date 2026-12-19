package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [HeroAmbientBlurPolicy] 的纯 JVM 测试：纯色不变、棋盘方差衰减、尺寸与参数钳制。 */
class HeroAmbientBlurPolicyTest {

    @Test
    fun `solid color frame stays byte identical`() {
        val color = 0xFF336699.toInt()
        val frame = HeroAmbientBlurPolicy.ambientBlur(64, 48, { _, _ -> color })

        assertNotNull(frame)
        assertEquals(44, maxOf(frame!!.width, frame.height))
        assertEquals(33, minOf(frame.width, frame.height))
        assertTrue(frame.pixels.all { it == color })
    }

    @Test
    fun `high frequency checkerboard variance collapses after blur`() {
        val width = 176
        val height = 132
        val checker = { x: Int, y: Int ->
            if (((x + y) and 1) == 0) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        val inputPixels = IntArray(width * height) { i -> checker(i % width, i / width) }
        val inputVariance = lumaVariance(inputPixels)

        val frame = HeroAmbientBlurPolicy.ambientBlur(width, height, checker)
        assertNotNull(frame)
        val outputVariance = lumaVariance(frame!!.pixels)

        assertTrue(inputVariance > 10_000f)
        assertTrue(outputVariance < inputVariance * 0.05f)
        assertTrue(outputVariance < 1f)
    }

    @Test
    fun `alpha is averaged and preserved`() {
        val color = 0x80336699.toInt()
        val frame = HeroAmbientBlurPolicy.ambientBlur(40, 40, { _, _ -> color })

        assertNotNull(frame)
        assertTrue(frame!!.pixels.all { (it ushr 24) == 0x80 })
    }

    @Test
    fun `zero and negative dimensions return null`() {
        assertNull(HeroAmbientBlurPolicy.ambientBlur(0, 48, { _, _ -> 0 }))
        assertNull(HeroAmbientBlurPolicy.ambientBlur(64, 0, { _, _ -> 0 }))
        assertNull(HeroAmbientBlurPolicy.ambientBlur(-1, 48, { _, _ -> 0 }))
        assertNull(HeroAmbientBlurPolicy.ambientBlur(64, -2, { _, _ -> 0 }))
    }

    @Test
    fun `different longest edges keep aspect ratio and cap the long edge`() {
        val pixel = { x: Int, y: Int -> 0xFF000000.toInt() or (x shl 16) or (y shl 8) }
        val frame44 = HeroAmbientBlurPolicy.ambientBlur(200, 100, pixel, longestEdge = 44)
        val frame16 = HeroAmbientBlurPolicy.ambientBlur(200, 100, pixel, longestEdge = 16)

        assertNotNull(frame44)
        assertNotNull(frame16)
        assertEquals(44, maxOf(frame44!!.width, frame44.height))
        assertEquals(16, maxOf(frame16!!.width, frame16.height))
        assertEquals(2f, frame44.width.toFloat() / frame44.height.toFloat(), 0.05f)
        assertTrue(frame16.width <= frame44.width)
    }

    @Test
    fun `extreme parameters are clamped to safe bounds`() {
        val pixel = { x: Int, y: Int ->
            val v = (x * 17 + y * 31) and 0xFF
            0xFF000000.toInt() or (v shl 16) or (v shl 8) or v
        }
        val extreme = HeroAmbientBlurPolicy.ambientBlur(
            width = 400,
            height = 200,
            getPixel = pixel,
            longestEdge = 0,
            rounds = -5,
            radius = -3,
        )
        val baseline = HeroAmbientBlurPolicy.ambientBlur(
            width = 400,
            height = 200,
            getPixel = pixel,
            longestEdge = HeroAmbientBlurPolicy.MIN_LONGEST_EDGE,
            rounds = HeroAmbientBlurPolicy.MIN_BLUR_ROUNDS,
            radius = HeroAmbientBlurPolicy.MIN_BLUR_RADIUS,
        )

        assertNotNull(extreme)
        assertNotNull(baseline)
        assertEquals(
            HeroAmbientBlurPolicy.MIN_LONGEST_EDGE,
            maxOf(extreme!!.width, extreme.height),
        )
        assertTrue(extreme.pixels.contentEquals(baseline!!.pixels))
    }

    @Test
    fun `huge radius and rounds stay bounded and fast`() {
        val frame = HeroAmbientBlurPolicy.ambientBlur(
            width = 400,
            height = 200,
            getPixel = { x, y -> ((x + y) * 7) shl 16 },
            longestEdge = 32,
            rounds = Int.MAX_VALUE,
            radius = Int.MAX_VALUE,
        )

        assertNotNull(frame)
        assertEquals(32, maxOf(frame!!.width, frame.height))
        assertEquals(frame.width * frame.height, frame.pixels.size)
    }

    private fun lumaVariance(pixels: IntArray): Float {
        if (pixels.isEmpty()) return 0f
        val lumas = FloatArray(pixels.size) { i ->
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            (r * 299 + g * 587 + b * 114) / 1000f
        }
        val mean = lumas.sum() / lumas.size
        return (lumas.sumOf { (it - mean) * (it - mean).toDouble() } / lumas.size).toFloat()
    }
}
