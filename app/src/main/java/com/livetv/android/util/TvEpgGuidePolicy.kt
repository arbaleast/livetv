package com.livetv.android.util

import com.livetv.android.domain.epg.CctvEpgProgram
import java.time.Instant
import kotlin.math.roundToInt

/**
 * 电视端完整节目指南的纯策略（无 Android 依赖，可纯 JVM 单测）。
 *
 * `TvEpgGuidePolicy` 仅服务电视端；手机端完整竖向节目单由 `MobileEpgGuidePolicy` 管理，
 * 时钟刷新由 `MobilePlayerChromePolicy.EPG_CLOCK_INTERVAL_MS` 独立管理。
 * 两端的节目窗口口径互不复用：电视端快速预览保持 6 档，手机端按当日完整节目单截取。
 *
 * 承载三件可测的纯计算：当前节目进度、节目卡片按分钟换算的钳制宽度、焦点在连续窗口内的
 * 边界移动。视觉（半透明容器、渐变遮罩、位移）与动画由视图层负责，不在此对象里出现。
 */
object TvEpgGuidePolicy {

    /**
     * 电视端完整节目流快速预览的可见窗口档数。
     *
     * 仅电视端展开面板消费；手机端当日节目单由 `MobileEpgGuidePolicy` 按自然日独立截取，
     * 不复用此上限。
     */
    const val MAX_EPG_GUIDE_CARDS = 6

    /** 电视端节目流时钟刷新周期（毫秒）；手机端由 `MobilePlayerChromePolicy.EPG_CLOCK_INTERVAL_MS` 独立管理。 */
    const val EPG_GUIDE_CLOCK_INTERVAL_MS = 1_000L

    /** 卡片宽度换算：每播放分钟对应的 dp。 */
    const val CARD_DP_PER_MINUTE = 4.5f

    /** 卡片宽度钳制区间（dp）：短节目不至于太窄、长节目不撑破一屏。 */
    const val MIN_CARD_WIDTH_DP = 160
    const val MAX_CARD_WIDTH_DP = 380

    /** 展开面板显隐缓动时长（毫秒）。 */
    const val PANEL_ANIM_MS = 220L

    /**
     * 当前节目进度，取值 `[0f, 1f]`。
     *
     * 用绝对时刻之差计算，不看设备时区；节目时长非正或尚未开始时返回 0f，
     * 超过结束时刻钳制到 1f（直播超时不会把进度条画溢出）。
     */
    fun progressOf(program: CctvEpgProgram, now: Instant): Float {
        val total = program.durationSeconds
        if (total <= 0) return 0f
        val elapsed = now.epochSecond - program.startInstant.epochSecond
        if (elapsed <= 0) return 0f
        return (elapsed.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }

    /** 已播分钟的展示值（向下取整，钳制到 `[0, totalMinutes]`）。 */
    fun elapsedMinutes(program: CctvEpgProgram, now: Instant): Long {
        val total = program.durationSeconds.coerceAtLeast(0)
        val elapsed = now.epochSecond - program.startInstant.epochSecond
        return elapsed.coerceIn(0, total) / 60
    }

    /** 剩余分钟的展示值（向下取整）。 */
    fun remainingMinutes(program: CctvEpgProgram, now: Instant): Long =
        (program.durationSeconds - elapsedMinutes(program, now) * 60).coerceAtLeast(0) / 60

    /**
     * 节目卡片宽度（dp）：按 [durationSeconds] 的分钟数乘 [CARD_DP_PER_MINUTE]，四舍五入后
     * 钳制到 `[MIN_CARD_WIDTH_DP, MAX_CARD_WIDTH_DP]`；时长非正按最短宽度处理。
     */
    fun cardWidthDp(durationSeconds: Long): Int {
        if (durationSeconds <= 0) return MIN_CARD_WIDTH_DP
        val minutes = durationSeconds / 60f
        val raw = (minutes * CARD_DP_PER_MINUTE).roundToInt()
        return raw.coerceIn(MIN_CARD_WIDTH_DP, MAX_CARD_WIDTH_DP)
    }

    /**
     * 从完整窗口中切出横向卡片区展示的后续节目；当前档只留在头部与进度条，不重复成卡片。
     */
    fun upcomingPrograms(window: List<CctvEpgProgram>): List<CctvEpgProgram> = window.drop(1)

    /**
     * 展开态初始焦点：有后续节目时落在第一张后续卡片，只有当前档或空窗口时返回 -1（空态无焦点）。
     */
    fun initialFocusIndex(window: List<CctvEpgProgram>): Int =
        if (upcomingPrograms(window).isEmpty()) -1 else 0

    /**
     * 焦点在长度为 [size] 的节目窗口内移动，结果钳制到 `[0, size - 1]`。
     *
     * [size] 非正时返回 -1（表示无节目，调用方据此不移动焦点）。
     */
    fun moveFocus(current: Int, delta: Int, size: Int): Int {
        if (size <= 0) return -1
        return (current + delta).coerceIn(0, size - 1)
    }
}
