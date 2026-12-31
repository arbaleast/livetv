package com.livetv.android.util

import com.livetv.android.domain.epg.CctvEpgProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

/**
 * [CctvEpgPresentation] 的纯 JVM 测试：状态判定、当前/下一档、进度换算、
 * 角标降级与分段标尺对位（刻度严格对齐卡片左边界）。
 */
class CctvEpgPresentationTest {

    private fun program(id: String, start: Long, end: Long) = CctvEpgProgram(
        id, Instant.ofEpochSecond(start), Instant.ofEpochSecond(end),
    )

    @Test
    fun `stale generation or pending request resolves loading`() {
        val p = listOf(program("cctv1", 0, 7200))
        val now = Instant.ofEpochSecond(1200)
        assertEquals(EpgDataState.Loading, CctvEpgPresentation.resolveState(p, now, false, true))
        assertEquals(EpgDataState.Loading, CctvEpgPresentation.resolveState(p, now, true, false))
    }

    @Test
    fun `stale guide binding is dropped without overwriting current channel data or state`() {
        val now = Instant.ofEpochSecond(1200)
        val bPrograms = listOf(program("cctv2", 0, 7200))
        val aPrograms = listOf(program("cctv1", 0, 7200))
        val current = EpgGuideBinding(
            programs = bPrograms,
            channelName = "CCTV-2",
            epgId = "cctv2",
            dataState = EpgDataState.Ready,
        )
        val updated = CctvEpgPresentation.applyGuideBinding(
            current = current,
            programs = aPrograms,
            channelName = "CCTV-1",
            epgId = "cctv1",
            generationCurrent = false,
            requestComplete = true,
            now = now,
        )
        assertEquals(current, updated)
        assertEquals(EpgDataState.Ready, updated.dataState)
        assertEquals("cctv2", updated.epgId)
        assertEquals(bPrograms, updated.programs)
    }

    @Test
    fun `current generation guide binding updates data and can reach ready`() {
        val now = Instant.ofEpochSecond(1200)
        val programs = listOf(program("cctv2", 0, 7200))
        val updated = CctvEpgPresentation.applyGuideBinding(
            current = EpgGuideBinding(emptyList(), "", "", EpgDataState.NoSource),
            programs = programs,
            channelName = "CCTV-2",
            epgId = "cctv2",
            generationCurrent = true,
            requestComplete = true,
            now = now,
        )
        assertEquals(EpgDataState.Ready, updated.dataState)
        assertEquals("cctv2", updated.epgId)
        assertEquals(programs, updated.programs)
    }

    @Test
    fun `empty programs resolve no source and overnight gap resolves gap`() {
        val now = Instant.ofEpochSecond(1200)
        assertEquals(
            EpgDataState.NoSource,
            CctvEpgPresentation.resolveState(emptyList(), now, true, true),
        )
        // 有节目但当前时刻落在所有档之外（凌晨跨夜空档）。
        val overnight = listOf(program("cctv1", 8 * 3600L, 10 * 3600L))
        assertEquals(
            EpgDataState.OvernightGap,
            CctvEpgPresentation.resolveState(overnight, now, true, true),
        )
    }

    @Test
    fun `active program resolves ready`() {
        val p = listOf(program("cctv1", 0, 7200))
        assertEquals(
            EpgDataState.Ready,
            CctvEpgPresentation.resolveState(p, Instant.ofEpochSecond(1200), true, true),
        )
    }

    @Test
    fun `current and next come from shared window in order`() {
        val first = program("cctv1", 0, 1800)
        val second = program("cctv1", 1800, 3600)
        val third = program("cctv1", 3600, 5400)
        val result = CctvEpgPresentation.currentAndNext(
            listOf(first, second, third), Instant.ofEpochSecond(600),
        )
        assertEquals(first, result.current)
        assertEquals(second, result.next)
    }

    @Test
    fun `current with no following program yields null next`() {
        val only = program("cctv1", 0, 1800)
        val result = CctvEpgPresentation.currentAndNext(listOf(only), Instant.ofEpochSecond(600))
        assertEquals(only, result.current)
        assertNull(result.next)
    }

    @Test
    fun `progress reuses tv guide authority for ratio and minutes`() {
        val p = program("cctv1", 0, 7200) // 120 分钟
        val info = CctvEpgPresentation.progress(p, Instant.ofEpochSecond(4680)) // 78 分钟
        assertEquals(0.65f, info.ratio, 0.0001f)
        assertEquals(78L, info.elapsedMinutes)
        assertEquals(42L, info.remainingMinutes)
    }

    @Test
    fun `channel badge pads number and lowers suffix`() {
        val cctv1 = CctvEpgPresentation.channelBadge("cctv1")
        assertEquals("01", cctv1?.number)
        assertNull(cctv1?.suffix)

        val cctv4k = CctvEpgPresentation.channelBadge("cctv4k")
        assertEquals("04", cctv4k?.number)
        assertEquals("k", cctv4k?.suffix)

        val cctv13 = CctvEpgPresentation.channelBadge("cctv13")
        assertEquals("13", cctv13?.number)
    }

    @Test
    fun `channel without digits degrades to null badge`() {
        assertNull(CctvEpgPresentation.channelBadge("cctveurope"))
    }

    @Test
    fun `segmented ruler offsets align every tick to card left edge`() {
        // 5 分钟与 120 分钟两档，卡片宽度不同，刻度依次落在每张卡片左边界。
        val offsets = CctvEpgPresentation.segmentedRulerOffsets(
            listOf(160, 380, 200), spacingPx = 8,
        )
        assertEquals(listOf(0, 168, 556), offsets)
    }

    @Test
    fun `segmented ruler with single card starts at zero`() {
        assertEquals(listOf(0), CctvEpgPresentation.segmentedRulerOffsets(listOf(240), 8))
    }

    @Test
    fun `pointer offset stays inside its own card clamped to ends`() {
        val p = program("cctv1", 0, 7200)
        assertEquals(0, CctvEpgPresentation.pointerOffsetInCard(p, Instant.ofEpochSecond(0), 380))
        assertEquals(190, CctvEpgPresentation.pointerOffsetInCard(p, Instant.ofEpochSecond(3600), 380))
        assertEquals(380, CctvEpgPresentation.pointerOffsetInCard(p, Instant.ofEpochSecond(99999), 380))
        assertEquals(0, CctvEpgPresentation.pointerOffsetInCard(p, Instant.ofEpochSecond(3600), 0))
    }
}
