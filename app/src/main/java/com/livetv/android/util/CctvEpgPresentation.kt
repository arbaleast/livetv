package com.livetv.android.util

import com.livetv.android.domain.epg.CctvEpgProgram
import com.livetv.android.domain.epg.CctvEpgSchedule
import java.time.Instant

/**
 * EPG 面板数据呈现状态：与世代 / 缓存无关，只描述「当前该显示什么」。
 *
 * 由 [CctvEpgPresentation.resolveState] 唯一判定，外框控制器据此决定面板是否渲染，
 * 避免「能力开关 showEpgGuide=true」被误当成「当前频道一定有 EPG 数据」。
 */
enum class EpgDataState {
    /** 世代过期或请求未回：加载中，面板保持 GONE 但不留空框。 */
    Loading,
    /** 无 EPG 数据源：MGTV 频道、cctv4k、请求失败或未命中。 */
    NoSource,
    /** 有数据但当前落在凌晨跨夜空档。 */
    OvernightGap,
    /** 有当前档，可渲染。 */
    Ready,
}

/** 当前档进度换算结果（比例 + 已播 / 剩余整数分钟）。 */
data class EpgProgressInfo(
    val ratio: Float,
    val elapsedMinutes: Long,
    val remainingMinutes: Long,
)

/** 当前档与下一档映射结果；无下一档时 [next] 为 null。 */
data class EpgCurrentNext(
    val current: CctvEpgProgram?,
    val next: CctvEpgProgram?,
)

/**
 * CCTV 手机端 EPG 纯展示组装器（零 Android 依赖，可纯 JVM 单测）。
 *
 * 把时间比较、进度换算、角标派生、分段标尺偏移、状态判定收口到这里；
 * 外框控制器只负责把纯结果绑定到视图与手势，不在其中写时间比较与几何换算。
 */
object CctvEpgPresentation {

    /** 状态判定：世代过期或未回包优先判加载中；无数据判无源；空窗口判跨夜空档。 */
    fun resolveState(
        programs: List<CctvEpgProgram>,
        now: Instant,
        generationCurrent: Boolean,
        requestComplete: Boolean,
    ): EpgDataState = when {
        !generationCurrent || !requestComplete -> EpgDataState.Loading
        programs.isEmpty() -> EpgDataState.NoSource
        CctvEpgSchedule.windowFromNow(
            programs, now, TvEpgGuidePolicy.MAX_EPG_GUIDE_CARDS,
        ).isEmpty() -> EpgDataState.OvernightGap
        else -> EpgDataState.Ready
    }

    /** 取当前档与下一档；窗口来自共享权威，档数沿用电视端单一数值。 */
    fun currentAndNext(
        programs: List<CctvEpgProgram>,
        now: Instant,
    ): EpgCurrentNext {
        val window = CctvEpgSchedule.windowFromNow(
            programs, now, TvEpgGuidePolicy.MAX_EPG_GUIDE_CARDS,
        )
        return EpgCurrentNext(window.firstOrNull(), window.getOrNull(1))
    }

    /** 进度比例与已播 / 剩余分钟，全部复用电视端权威口径。 */
    fun progress(program: CctvEpgProgram, now: Instant): EpgProgressInfo = EpgProgressInfo(
        ratio = TvEpgGuidePolicy.progressOf(program, now),
        elapsedMinutes = TvEpgGuidePolicy.elapsedMinutes(program, now),
        remainingMinutes = TvEpgGuidePolicy.remainingMinutes(program, now),
    )

    /** 频道号角标派生：无数字段返回 null，控制器据此隐藏角标只显示频道名。 */
    fun channelBadge(epgId: String): EpgChannelBadge? = MobileEpgGuidePolicy.channelBadge(epgId)

    /**
     * 分段标尺偏移：每个刻度严格对齐对应卡片左边界。
     * 第 i 档偏移 = 前 i 档宽度之和 + i 个间距；返回顺序与卡片顺序一致。
     */
    fun segmentedRulerOffsets(cardWidthsPx: List<Int>, spacingPx: Int): List<Int> {
        val gap = spacingPx.coerceAtLeast(0)
        var cursor = 0
        return cardWidthsPx.map { width ->
            val offset = cursor
            cursor += width + gap
            offset
        }
    }

    /** 当前时刻指针在当前档卡片内部的像素偏移，越界钳到卡片两端，不跨卡片。 */
    fun pointerOffsetInCard(
        program: CctvEpgProgram,
        now: Instant,
        cardWidthPx: Int,
    ): Int {
        if (cardWidthPx <= 0) return 0
        return (TvEpgGuidePolicy.progressOf(program, now) * cardWidthPx)
            .toInt()
            .coerceIn(0, cardWidthPx)
    }
}
