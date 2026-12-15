package com.livetv.android.domain.epg

import java.time.Instant

/**
 * 节目对位结果（纯领域模型）。
 *
 * [now] 落在某条节目区间时用 [Playing]，并给出下一条作为「接下来播」；
 * 落在跨夜空档等间隙时用 [Gap]，无节目数据用 [Empty]，两者都让界面整块隐藏。
 */
sealed interface CctvEpgResolution {
    data class Playing(
        val program: CctvEpgProgram,
        val next: CctvEpgProgram?,
    ) : CctvEpgResolution

    /** 有节目列表但当前时刻不在任何区间（跨夜空档）。 */
    data object Gap : CctvEpgResolution

    /** 无节目数据（业务空 / 未命中）。 */
    data object Empty : CctvEpgResolution
}

/**
 * 按绝对时刻对节目列表定位（纯函数）。
 *
 * 时间戳是 Unix 秒级的绝对时刻，不携带时区；本对象完全按 [Instant] 比较，
 * 与设备时区无关。固定 `Asia/Shanghai` 只在请求日期与展示格式化时使用，绝不参与此处比较。
 */
object CctvEpgSchedule {

    /**
     * 排序并定位覆盖 [now] 的节目下标，供 [resolveNow] 与 [windowFromNow] 共用同一套
     * 排序与跨夜空档判定，避免界面侧再写一遍时间比较。
     *
     * 返回 `列表 to 下标`；下标为 -1 表示跨夜空档或空列表。
     */
    private fun orderedWithPlayingIndex(
        programs: List<CctvEpgProgram>,
        now: Instant,
    ): Pair<List<CctvEpgProgram>, Int> {
        val ordered = programs.sortedBy { it.startInstant }
        val index = ordered.indexOfFirst { now >= it.startInstant && now < it.endInstant }
        return ordered to index
    }

    /**
     * 定位覆盖 [now] 的节目。
     *
     * - 列表按 [CctvEpgProgram.startInstant] 升序排序后查找；
     * - 命中区间 `[startInstant, endInstant)` 的那条为正在播，其后紧邻的一条为接下来播；
     * - 排序后若 [now] 落在两条之间（含跨夜空档）返回 [CctvEpgResolution.Gap]；
     * - 空列表返回 [CctvEpgResolution.Empty]。
     *
     * 解析层已丢弃时间字段缺失或起止倒置的条目，因此这里不再做防御性校验。
     */
    fun resolveNow(programs: List<CctvEpgProgram>, now: Instant): CctvEpgResolution {
        val (ordered, playingIndex) = orderedWithPlayingIndex(programs, now)
        if (ordered.isEmpty()) return CctvEpgResolution.Empty
        if (playingIndex < 0) return CctvEpgResolution.Gap
        val next = ordered.getOrNull(playingIndex + 1)
        return CctvEpgResolution.Playing(program = ordered[playingIndex], next = next)
    }

    /**
     * 取「从当前节目起的连续节目窗口」（纯函数，供展开态节目流消费）。
     *
     * 与 [resolveNow] 共用 [orderedWithPlayingIndex]：命中正在播节目时，从该条起按
     * 开始时刻升序截取至多 [maxCount] 条（含当前与后续）；跨夜空档或空列表返回空窗口，
     * 界面据此整块隐藏，绝不把下一档提升为当前节目。
     *
     * [maxCount] 小于 1 时返回空窗口。
     */
    fun windowFromNow(
        programs: List<CctvEpgProgram>,
        now: Instant,
        maxCount: Int,
    ): List<CctvEpgProgram> {
        if (maxCount <= 0) return emptyList()
        val (ordered, playingIndex) = orderedWithPlayingIndex(programs, now)
        if (playingIndex < 0) return emptyList()
        return ordered.drop(playingIndex).take(maxCount)
    }
}
