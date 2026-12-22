package com.livetv.android.util

import com.livetv.android.domain.epg.CctvEpgProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * [MobileEpgGuidePolicy] 的纯 JVM 测试：可见档数、卡片宽度分配、面板高度上限、
 * 时钟运行条件、跨档判定与窗口截断。
 */
class MobileEpgGuidePolicyTest {

    private fun program(title: String, startEpoch: Long, endEpoch: Long) = CctvEpgProgram(
        title, Instant.ofEpochSecond(startEpoch), Instant.ofEpochSecond(endEpoch),
    )

    @Test
    fun `visible cards differ by orientation`() {
        assertEquals(MobileEpgGuidePolicy.LANDSCAPE_VISIBLE_CARDS, MobileEpgGuidePolicy.visibleCards(true))
        assertEquals(MobileEpgGuidePolicy.PORTRAIT_VISIBLE_CARDS, MobileEpgGuidePolicy.visibleCards(false))
    }

    @Test
    fun `card width evenly divides leftover space`() {
        // 视口 400，左右内边距各 12，横屏 3 档两两间距 8：
        // 可用 = 400 - 24 - 16 = 360，每档 120。
        assertEquals(
            120,
            MobileEpgGuidePolicy.cardWidthPx(
                viewportWidthPx = 400,
                visibleCards = 3,
                spacingPx = 8,
                horizontalPaddingPx = 12,
            ),
        )
    }

    @Test
    fun `card width is zero for invalid viewport or card count`() {
        assertEquals(0, MobileEpgGuidePolicy.cardWidthPx(0, 3, 8, 12))
        assertEquals(0, MobileEpgGuidePolicy.cardWidthPx(400, 0, 8, 12))
        assertEquals(0, MobileEpgGuidePolicy.cardWidthPx(-100, 3, 8, 12))
    }

    @Test
    fun `card width never goes below one pixel when space is insufficient`() {
        // 内边距和间距已超过视口，仍保底 1px，不产生负宽卡片。
        assertEquals(
            1,
            MobileEpgGuidePolicy.cardWidthPx(
                viewportWidthPx = 40,
                visibleCards = 3,
                spacingPx = 100,
                horizontalPaddingPx = 100,
            ),
        )
    }

    @Test
    fun `panel max height is ratio of viewport floored`() {
        assertEquals(
            (1000 * MobileEpgGuidePolicy.PANEL_MAX_HEIGHT_RATIO).toInt(),
            MobileEpgGuidePolicy.panelMaxHeightPx(1000),
        )
        assertEquals(0, MobileEpgGuidePolicy.panelMaxHeightPx(0))
    }

    @Test
    fun `clock runs only when expanded foreground and not in pip`() {
        assertTrue(MobileEpgGuidePolicy.shouldRunClock(true, true, false))
        assertFalse(MobileEpgGuidePolicy.shouldRunClock(false, true, false))
        assertFalse(MobileEpgGuidePolicy.shouldRunClock(true, false, false))
        assertFalse(MobileEpgGuidePolicy.shouldRunClock(true, true, true))
    }

    @Test
    fun `current program changed uses title and start time`() {
        val p1 = program("同标题", 100, 200)
        val p1SameTitleDifferentStart = program("同标题", 300, 400)
        assertFalse(MobileEpgGuidePolicy.currentProgramChanged(p1, p1))
        // 标题相同但开始时刻不同，必须判为跨档。
        assertTrue(MobileEpgGuidePolicy.currentProgramChanged(p1, p1SameTitleDifferentStart))
        assertTrue(MobileEpgGuidePolicy.currentProgramChanged(null, p1))
        assertTrue(MobileEpgGuidePolicy.currentProgramChanged(p1, null))
        assertFalse(MobileEpgGuidePolicy.currentProgramChanged(null, null))
    }

    @Test
    fun `window from now keeps all same day programs beyond tv card limit`() {
        val programs = (0..10).map { i ->
            program("档$i", (i * 100).toLong(), (i * 100 + 100).toLong())
        }
        val window = MobileEpgGuidePolicy.windowFromNow(programs, Instant.ofEpochSecond(0))
        assertEquals(programs.size, window.size)
        assertEquals("档0", window.first().title)
    }

    @Test
    fun `window from now marks empty when current program is absent`() {
        val programs = listOf(program("早间档", 0, 100))
        val window = MobileEpgGuidePolicy.windowFromNow(programs, Instant.ofEpochSecond(0))
        assertFalse(window.isEmpty())
        val lateWindow = MobileEpgGuidePolicy.windowFromNow(programs, Instant.ofEpochSecond(100))
        assertTrue(lateWindow.isEmpty())
    }

    @Test
    fun `window from now truncates at shanghai day boundary`() {
        val dayStart = Instant.parse("2026-12-21T16:00:00Z")
        val programs = listOf(
            program("当前档", dayStart.plusSeconds(22 * 3600 + 30 * 60).epochSecond, dayStart.plusSeconds(23 * 3600).epochSecond),
            program("当日末档", dayStart.plusSeconds(23 * 3600).epochSecond, dayStart.plusSeconds(24 * 3600).epochSecond),
            program("次日档", dayStart.plusSeconds(24 * 3600).epochSecond, dayStart.plusSeconds(25 * 3600).epochSecond),
        )
        val now = dayStart.plusSeconds(22 * 3600 + 45 * 60)
        val window = MobileEpgGuidePolicy.windowFromNow(programs, now)
        assertEquals(listOf("当前档", "当日末档"), window.map { it.title })
    }

    @Test
    fun `window from now applies defensive daily cap`() {
        val programs = (0 until 70).map { i ->
            program("档$i", (i * 60).toLong(), (i * 60 + 60).toLong())
        }
        val window = MobileEpgGuidePolicy.windowFromNow(programs, Instant.ofEpochSecond(0))
        assertEquals(MobileEpgGuidePolicy.MAX_DAILY_PROGRAMS, window.size)
    }

    @Test
    fun `window from now is empty in overnight gap`() {
        val programs = listOf(program("早间档", 0, 100))
        val window = MobileEpgGuidePolicy.windowFromNow(programs, Instant.ofEpochSecond(500))
        assertTrue(window.isEmpty())
    }

    @Test
    fun `duration based card width scales with seconds and clamps to bounds`() {
        // 基准 120px / 1800s（30 分钟）；60 分钟档按线性放大到 240px，10 分钟档缩到 40px。
        assertEquals(
            240,
            MobileEpgGuidePolicy.cardWidthForDurationPx(3600L, 120, 1800L, 40, 380),
        )
        assertEquals(
            40,
            MobileEpgGuidePolicy.cardWidthForDurationPx(600L, 120, 1800L, 40, 380),
        )
        // 120 分钟赛事被最大宽度兜住，不霸屏；5 分钟短档被最小宽度兜住可读。
        assertEquals(
            380,
            MobileEpgGuidePolicy.cardWidthForDurationPx(7200L, 120, 1800L, 40, 380),
        )
        assertEquals(
            40,
            MobileEpgGuidePolicy.cardWidthForDurationPx(300L, 120, 1800L, 40, 380),
        )
    }

    @Test
    fun `duration based card width returns base clamped for invalid input`() {
        assertEquals(
            120,
            MobileEpgGuidePolicy.cardWidthForDurationPx(0L, 120, 1800L, 40, 380),
        )
        assertEquals(
            120,
            MobileEpgGuidePolicy.cardWidthForDurationPx(600L, 120, 0L, 40, 380),
        )
        // maxWidth 小于 minWidth 时以 minWidth 为准。
        assertEquals(
            40,
            MobileEpgGuidePolicy.cardWidthForDurationPx(600L, 120, 1800L, 40, 10),
        )
    }

    @Test
    fun `combined height caps panel below viewport budget`() {
        // 视口 1000：组合区上限 480，面板自身上限 350。
        assertEquals(480, MobileEpgGuidePolicy.combinedMaxHeightPx(1000))
        assertEquals(350, MobileEpgGuidePolicy.panelMaxHeightPx(1000))
        // 底栏 150 时组合区余量 330 < 面板自身 350，取较小值 330。
        assertEquals(330, MobileEpgGuidePolicy.panelHeightWithinCombined(1000, 150))
        // 底栏 100 时余量 380 > 面板自身 350，取面板自身 350。
        assertEquals(350, MobileEpgGuidePolicy.panelHeightWithinCombined(1000, 100))
        // 底栏占满组合区返回 0，调用方据此不画面板。
        assertEquals(0, MobileEpgGuidePolicy.panelHeightWithinCombined(1000, 480))
    }

    @Test
    fun `channel badge derives number and suffix from epg id`() {
        val c1 = MobileEpgGuidePolicy.channelBadge("cctv1")
        assertEquals("01", c1?.number)
        assertEquals(null, c1?.suffix)
        val c5plus = MobileEpgGuidePolicy.channelBadge("cctv5plus")
        assertEquals("05", c5plus?.number)
        assertEquals("plus", c5plus?.suffix)
        val c4k = MobileEpgGuidePolicy.channelBadge("cctv4k")
        assertEquals("04", c4k?.number)
        assertEquals("k", c4k?.suffix)
        assertEquals(null, MobileEpgGuidePolicy.channelBadge("custom"))
    }

    @Test
    fun `panel layout keeps both info rows when budget is ample`() {
        // 预算 500，必留 200 + 标尺 50 + 两行 40 = 290，余 210 >= 下限 100，两行都留。
        val plan = MobileEpgGuidePolicy.allocatePanelHeight(
            budgetPx = 500, infoFixedPx = 200, timeRangePx = 20,
            progressTextPx = 20, rulerPx = 50, minCardPx = 100,
        )
        assertTrue(plan.showTimeRange)
        assertTrue(plan.showProgressText)
        assertEquals(210, plan.cardHeightPx)
    }

    @Test
    fun `panel layout drops progress text first then time range`() {
        // 预算 360：都留余 70 < 100；隐藏文案余 90 < 100；隐藏时段余 90 < 100；都隐藏余 110。
        val plan = MobileEpgGuidePolicy.allocatePanelHeight(
            budgetPx = 360, infoFixedPx = 200, timeRangePx = 20,
            progressTextPx = 20, rulerPx = 50, minCardPx = 100,
        )
        assertFalse(plan.showTimeRange)
        assertFalse(plan.showProgressText)
        assertEquals(110, plan.cardHeightPx)

        // 预算 375：room=125。两行都留余 85 < 100 不够；只隐藏进度文案余 105 >= 100 才够，
        // 于是保留时段、隐藏文案，卡片拿到 105。预算 390 时两行都留恰好余 100 会走第一档，
        // 因此用 375 才能稳定落在「只隐藏进度文案」这一档。
        val keepRange = MobileEpgGuidePolicy.allocatePanelHeight(
            budgetPx = 375, infoFixedPx = 200, timeRangePx = 20,
            progressTextPx = 20, rulerPx = 50, minCardPx = 100,
        )
        assertTrue(keepRange.showTimeRange)
        assertFalse(keepRange.showProgressText)
        assertEquals(105, keepRange.cardHeightPx)
    }

    @Test
    fun `panel layout never produces negative or zero card height`() {
        // 预算极小，连必留区都放不下，卡片拿到下限且两行都隐藏。
        val plan = MobileEpgGuidePolicy.allocatePanelHeight(
            budgetPx = 100, infoFixedPx = 200, timeRangePx = 20,
            progressTextPx = 20, rulerPx = 50, minCardPx = 100,
        )
        assertFalse(plan.showTimeRange)
        assertFalse(plan.showProgressText)
        assertEquals(100, plan.cardHeightPx)
    }

    @Test
    fun `panel layout drops time range only when dropping progress text is insufficient`() {
        // 预算 375：room=125。隐藏文案余 95 < 100 不够，隐藏时段余 105 >= 100 才够，
        // 因此退到第二级精简——去时段行、保留进度文案，卡片拿到 105。
        val plan = MobileEpgGuidePolicy.allocatePanelHeight(
            budgetPx = 375, infoFixedPx = 200, timeRangePx = 20,
            progressTextPx = 30, rulerPx = 50, minCardPx = 100,
        )
        assertFalse(plan.showTimeRange)
        assertTrue(plan.showProgressText)
        assertEquals(105, plan.cardHeightPx)
    }
}
