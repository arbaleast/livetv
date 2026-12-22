package com.livetv.android.util

import com.livetv.android.domain.epg.CctvEpgProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * [TvEpgGuidePolicy] 的纯 JVM 测试：进度钳制、卡片宽度钳制、焦点边界移动。
 */
class TvEpgGuidePolicyTest {

    private fun program(startEpoch: Long, endEpoch: Long) = CctvEpgProgram(
        "test", Instant.ofEpochSecond(startEpoch), Instant.ofEpochSecond(endEpoch),
    )

    @Test
    fun `progress is zero before start and one after end`() {
        val p = program(100, 200) // 100 秒
        assertEquals(0f, TvEpgGuidePolicy.progressOf(p, Instant.ofEpochSecond(99)))
        assertEquals(0f, TvEpgGuidePolicy.progressOf(p, Instant.ofEpochSecond(100)))
        assertEquals(1f, TvEpgGuidePolicy.progressOf(p, Instant.ofEpochSecond(300)))
    }

    @Test
    fun `progress is elapsed over total clamped to one`() {
        val p = program(100, 200)
        // 已播 25 秒 / 100 秒 = 0.25
        assertEquals(0.25f, TvEpgGuidePolicy.progressOf(p, Instant.ofEpochSecond(125)))
        // 已播 50 秒 = 0.5
        assertEquals(0.5f, TvEpgGuidePolicy.progressOf(p, Instant.ofEpochSecond(150)))
    }

    @Test
    fun `progress with non positive duration returns zero`() {
        assertEquals(0f, TvEpgGuidePolicy.progressOf(program(100, 100), Instant.ofEpochSecond(150)))
        assertEquals(0f, TvEpgGuidePolicy.progressOf(program(200, 100), Instant.ofEpochSecond(150)))
    }

    @Test
    fun `elapsed and remaining minutes are integer parts`() {
        val p = program(0, 7200) // 120 分钟
        val now = Instant.ofEpochSecond(4680) // 78 分钟
        assertEquals(78L, TvEpgGuidePolicy.elapsedMinutes(p, now))
        assertEquals(42L, TvEpgGuidePolicy.remainingMinutes(p, now))
    }

    @Test
    fun `card width scales by minutes and clamps to bounds`() {
        // 短节目：30 分钟 * 4.5 = 135 -> 钳到最小 160
        assertEquals(TvEpgGuidePolicy.MIN_CARD_WIDTH_DP, TvEpgGuidePolicy.cardWidthDp(30 * 60))
        // 中节目：60 分钟 * 4.5 = 270
        assertEquals(270, TvEpgGuidePolicy.cardWidthDp(60 * 60))
        // 长节目：180 分钟 * 4.5 = 810 -> 钳到最大 380
        assertEquals(TvEpgGuidePolicy.MAX_CARD_WIDTH_DP, TvEpgGuidePolicy.cardWidthDp(180 * 60))
        // 非正时长按最短
        assertEquals(TvEpgGuidePolicy.MIN_CARD_WIDTH_DP, TvEpgGuidePolicy.cardWidthDp(0))
    }

    @Test
    fun `move focus clamps to window bounds`() {
        assertEquals(0, TvEpgGuidePolicy.moveFocus(0, -1, 4))
        assertEquals(3, TvEpgGuidePolicy.moveFocus(3, 1, 4))
        assertEquals(2, TvEpgGuidePolicy.moveFocus(1, 1, 4))
        assertEquals(0, TvEpgGuidePolicy.moveFocus(1, -1, 4))
    }

    @Test
    fun `move focus with empty window returns minus one`() {
        assertEquals(-1, TvEpgGuidePolicy.moveFocus(0, 1, 0))
        assertEquals(-1, TvEpgGuidePolicy.moveFocus(0, 1, -2))
    }

    @Test
    fun `upcoming programs exclude current and preserve order`() {
        val programs = listOf(program(0, 100), program(100, 200), program(200, 300))
        val upcoming = TvEpgGuidePolicy.upcomingPrograms(programs)
        assertEquals(2, upcoming.size)
        assertEquals(Instant.ofEpochSecond(100), upcoming.first().startInstant)
        assertEquals(Instant.ofEpochSecond(200), upcoming.last().startInstant)
    }

    @Test
    fun `only current program yields empty upcoming and no focus`() {
        val programs = listOf(program(0, 100))
        assertTrue(TvEpgGuidePolicy.upcomingPrograms(programs).isEmpty())
        assertEquals(-1, TvEpgGuidePolicy.initialFocusIndex(programs))
    }

    @Test
    fun `upcoming programs start focus at first card`() {
        val programs = listOf(program(0, 100), program(100, 200))
        assertEquals(0, TvEpgGuidePolicy.initialFocusIndex(programs))
    }
}
