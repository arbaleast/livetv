package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [HomeAmbientScrollPolicy] 的纯 JVM 测试：防御入参、视差位移、淡出区间、因子钳制与 smoothstep 单调性。 */
class HomeAmbientScrollPolicyTest {

    private val hero = 1_000
    private val firstFold = 1_400

    @Test
    fun `zero scroll returns null`() {
        assertNull(HomeAmbientScrollPolicy.transform(0, hero, firstFold))
    }

    @Test
    fun `before hero height stays fully opaque at zero point three parallax`() {
        val low = HomeAmbientScrollPolicy.transform(100, hero, firstFold)!!
        assertEquals(-30, low.translationY)
        assertEquals(1f, low.alpha, 0f)

        val near = HomeAmbientScrollPolicy.transform(500, hero, firstFold)!!
        assertEquals(-150, near.translationY)
        assertEquals(1f, near.alpha, 0f)
    }

    @Test
    fun `mid fade range produces strictly partial alpha`() {
        val mid = HomeAmbientScrollPolicy.transform(1_200, hero, firstFold)!!
        assertEquals(-360, mid.translationY)
        assertTrue(mid.alpha > 0f)
        assertTrue(mid.alpha < 1f)
        assertEquals(0.5f, mid.alpha, 0.0001f)
    }

    @Test
    fun `at and beyond end alpha is zero`() {
        val atEnd = HomeAmbientScrollPolicy.transform(1_400, hero, firstFold)!!
        assertEquals(0f, atEnd.alpha, 0f)
        assertEquals(-420, atEnd.translationY)

        val beyond = HomeAmbientScrollPolicy.transform(2_000, hero, firstFold)!!
        assertEquals(0f, beyond.alpha, 0f)
        assertEquals(-600, beyond.translationY)
    }

    @Test
    fun `non positive scroll or dimensions return null`() {
        assertNull(HomeAmbientScrollPolicy.transform(-1, hero, firstFold))
        assertNull(HomeAmbientScrollPolicy.transform(500, 0, firstFold))
        assertNull(HomeAmbientScrollPolicy.transform(500, -1, firstFold))
        assertNull(HomeAmbientScrollPolicy.transform(500, hero, 0))
        assertNull(HomeAmbientScrollPolicy.transform(500, hero, -1))
    }

    @Test
    fun `parallax factor is clamped and illegal values fall back to default`() {
        // 低于下限但为正：钳到 0.25；高于上限：钳到 0.35
        assertEquals(
            -250,
            HomeAmbientScrollPolicy.transform(1_000, hero, firstFold, 0.1f)!!.translationY,
        )
        assertEquals(
            -350,
            HomeAmbientScrollPolicy.transform(1_000, hero, firstFold, 0.5f)!!.translationY,
        )
        // 默认、非正、NaN、无穷：回退 0.30
        assertEquals(-300, HomeAmbientScrollPolicy.transform(1_000, hero, firstFold)!!.translationY)
        assertEquals(-300, HomeAmbientScrollPolicy.transform(1_000, hero, firstFold, 0f)!!.translationY)
        assertEquals(-300, HomeAmbientScrollPolicy.transform(1_000, hero, firstFold, -0.4f)!!.translationY)
        assertEquals(
            -300,
            HomeAmbientScrollPolicy.transform(1_000, hero, firstFold, Float.NaN)!!.translationY,
        )
        assertEquals(
            -300,
            HomeAmbientScrollPolicy.transform(
                1_000, hero, firstFold, Float.POSITIVE_INFINITY,
            )!!.translationY,
        )
    }

    @Test
    fun `end threshold never drops below hero height`() {
        // firstFold 小于 hero 时 endPx 取 hero，抵达 hero 即全透明
        assertEquals(0f, HomeAmbientScrollPolicy.transform(1_000, 1_000, 600)!!.alpha, 0f)
        assertEquals(1f, HomeAmbientScrollPolicy.transform(500, 1_000, 600)!!.alpha, 0f)
    }

    @Test
    fun `smoothstep alpha decreases strictly across fade range`() {
        var previous = Float.POSITIVE_INFINITY
        for (scrollY in hero..1_400 step 50) {
            val alpha = HomeAmbientScrollPolicy.transform(scrollY, hero, firstFold)!!.alpha
            assertTrue("alpha must strictly decrease at scrollY=$scrollY", alpha < previous)
            previous = alpha
        }
        assertEquals(0f, previous, 0f)
    }

    @Test
    fun `ambient height fraction returns clamped pixel bounds`() {
        assertEquals(750 to 850, HomeAmbientScrollPolicy.ambientHeightFraction(1_000))
        assertEquals(600 to 900, HomeAmbientScrollPolicy.ambientHeightFraction(1_000, 0.9f, 0.6f))
        assertEquals(0 to 0, HomeAmbientScrollPolicy.ambientHeightFraction(0))
        assertEquals(0 to 0, HomeAmbientScrollPolicy.ambientHeightFraction(-10))
    }
}
