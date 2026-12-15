package com.livetv.android.domain.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

/**
 * [CctvEpgSchedule] 与 [CctvEpgTime] 的纯 JVM 测试。
 *
 * 覆盖跨零点对位、边界时刻（23:59 / 00:01）、境外设备时区无关、
 * 夏令时与系统时区变更不影响节目归属，以及请求日期 d 的北京时间归属。
 */
class CctvEpgScheduleTest {

    private fun program(title: String, startEpoch: Long, endEpoch: Long) =
        CctvEpgProgram(title, Instant.ofEpochSecond(startEpoch), Instant.ofEpochSecond(endEpoch))

    private fun utc(y: Int, mo: Int, d: Int, h: Int, mi: Int): Instant =
        java.time.LocalDateTime.of(y, mo, d, h, mi).toInstant(ZoneOffset.UTC)

    @Test
    fun `empty programs resolve to Empty`() {
        assertTrue(CctvEpgSchedule.resolveNow(emptyList(), Instant.EPOCH) is CctvEpgResolution.Empty)
    }

    @Test
    fun `gap between programs resolves to Gap`() {
        val programs = listOf(program("A", 100, 200), program("B", 300, 400))
        assertTrue(CctvEpgSchedule.resolveNow(programs, Instant.ofEpochSecond(250)) is CctvEpgResolution.Gap)
    }

    @Test
    fun `picks program covering now with start inclusive end exclusive`() {
        val programs = listOf(program("A", 100, 200), program("B", 200, 300))
        val at200 = CctvEpgSchedule.resolveNow(programs, Instant.ofEpochSecond(200))
        assertTrue(at200 is CctvEpgResolution.Playing)
        assertEquals("B", (at200 as CctvEpgResolution.Playing).program.title)

        val at199 = CctvEpgSchedule.resolveNow(programs, Instant.ofEpochSecond(199))
        assertEquals("A", (at199 as CctvEpgResolution.Playing).program.title)
    }

    @Test
    fun `next program is the immediate following one`() {
        val programs = listOf(
            program("A", 100, 200),
            program("B", 200, 300),
            program("C", 300, 400),
        )
        val result = CctvEpgSchedule.resolveNow(programs, Instant.ofEpochSecond(150)) as CctvEpgResolution.Playing
        assertEquals("A", result.program.title)
        assertEquals("B", result.next?.title)
        assertEquals(100L, result.program.durationSeconds)
    }

    @Test
    fun `last playing program has null next`() {
        val programs = listOf(program("A", 100, 200), program("B", 200, 300))
        val result = CctvEpgSchedule.resolveNow(programs, Instant.ofEpochSecond(250)) as CctvEpgResolution.Playing
        assertEquals("B", result.program.title)
        assertEquals(null, result.next)
    }

    @Test
    fun `resolution is independent of device default timezone`() {
        val programs = listOf(program("跨零点", 100, 300))
        val now = Instant.ofEpochSecond(200)

        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        val ny = CctvEpgSchedule.resolveNow(programs, now)
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Tokyo"))
        val tokyo = CctvEpgSchedule.resolveNow(programs, now)
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))

        assertTrue(ny is CctvEpgResolution.Playing)
        assertEquals((ny as CctvEpgResolution.Playing).program, (tokyo as CctvEpgResolution.Playing).program)
    }

    @Test
    fun `dateD follows Beijing time at 23_59 and 00_01 beijing`() {
        // 北京时间 2026-12-14 23:59 = UTC 15:59 -> d=20261214
        val beforeMidnight = utc(2026, 12, 14, 15, 59)
        assertEquals("20261214", CctvEpgTime.dateD(beforeMidnight))
        // 北京时间 2026-12-15 00:01 = UTC 16:01 -> d=20261215
        val afterMidnight = utc(2026, 12, 14, 16, 1)
        assertEquals("20261215", CctvEpgTime.dateD(afterMidnight))
    }

    @Test
    fun `dateD stays beijing based regardless of device timezone`() {
        val now = utc(2026, 12, 14, 16, 1) // 北京次日 00:01
        val original = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Los_Angeles"))
        val result = CctvEpgTime.dateD(now)
        java.util.TimeZone.setDefault(original)
        assertEquals("20261215", result)
    }

    @Test
    fun `formatClock uses beijing wall clock`() {
        // UTC 16:01 -> 北京 00:01
        assertEquals("00:01", CctvEpgTime.formatClock(utc(2026, 12, 14, 16, 1)))
    }

    @Test
    fun `windowFromNow starts at playing program and takes consecutive ones`() {
        val programs = listOf(
            program("A", 100, 200),
            program("B", 200, 300),
            program("C", 300, 400),
            program("D", 400, 500),
        )
        // 从 B（正在播）起截取 3 档
        val window = CctvEpgSchedule.windowFromNow(programs, Instant.ofEpochSecond(250), 3)
        assertEquals(listOf("B", "C", "D"), window.map { it.title })
    }

    @Test
    fun `windowFromNow stops at list end when fewer than maxCount`() {
        val programs = listOf(program("A", 100, 200), program("B", 200, 300))
        val window = CctvEpgSchedule.windowFromNow(programs, Instant.ofEpochSecond(150), 10)
        assertEquals(listOf("A", "B"), window.map { it.title })
    }

    @Test
    fun `windowFromNow returns empty on gap so ui hides whole block`() {
        val programs = listOf(program("A", 100, 200), program("B", 300, 400))
        // 250 落在跨夜空档，绝不把下一档 B 提升为当前
        assertTrue(CctvEpgSchedule.windowFromNow(programs, Instant.ofEpochSecond(250), 5).isEmpty())
    }

    @Test
    fun `windowFromNow returns empty on empty list or non positive count`() {
        val programs = listOf(program("A", 100, 200))
        assertTrue(CctvEpgSchedule.windowFromNow(emptyList(), Instant.ofEpochSecond(150), 5).isEmpty())
        assertTrue(CctvEpgSchedule.windowFromNow(programs, Instant.ofEpochSecond(150), 0).isEmpty())
        assertTrue(CctvEpgSchedule.windowFromNow(programs, Instant.ofEpochSecond(150), -1).isEmpty())
    }

    @Test
    fun `windowFromNow shares sorting with resolveNow on unsorted input`() {
        val programs = listOf(program("C", 300, 400), program("A", 100, 200), program("B", 200, 300))
        val resolved = CctvEpgSchedule.resolveNow(programs, Instant.ofEpochSecond(250)) as CctvEpgResolution.Playing
        val window = CctvEpgSchedule.windowFromNow(programs, Instant.ofEpochSecond(250), 2)
        assertEquals(resolved.program.title, window.first().title)
        assertEquals(resolved.next?.title, window[1].title)
    }
}
