package com.livetv.android.domain.perf

/**
 * 指标纯函数计算器：确定性、无副作用，供 JVM 单测直接验证口径。
 */
object PerfCalculator {

    /**
     * 单调时钟差值。时钟回拨或异常倒挂（toMs < fromMs）一律钳制为 0，严禁负耗时。
     */
    fun nonNegativeDelta(fromMs: Long, toMs: Long): Long =
        if (toMs >= fromMs) toMs - fromMs else 0L

    /**
     * 二次缓冲归集结果。
     */
    data class RebufferResult(val count: Int, val totalMs: Long)

    /**
     * 归集起播后的二次缓冲，剔除两类不计入的缓冲：
     * - 首帧到达前的缓冲视为首次起播缓冲，不计；
     * - [BufferingEvent.userInitiated] 为 true 的缓冲视为用户主动暂停，不计；
     * 其余起播后缓冲按 [PerfCalculator.nonNegativeDelta] 累加时长。
     */
    fun rebuffer(events: List<BufferingEvent>): RebufferResult {
        var started = false
        var openStart: Long? = null
        var counted = false
        var count = 0
        var totalMs = 0L
        for (event in events) {
            when (event.kind) {
                BufferingEvent.Kind.FIRST_FRAME -> {
                    started = true
                    // 首帧到达：关闭任何未结窗口。首帧前开启的窗口即首次起播缓冲，丢弃不计。
                    openStart = null
                    counted = false
                }

                BufferingEvent.Kind.BUFFERING_START -> {
                    openStart = event.tsMs
                    counted = started && !event.userInitiated
                }

                BufferingEvent.Kind.PLAYING -> {
                    val start = openStart
                    if (start != null) {
                        if (counted) {
                            count += 1
                            totalMs += nonNegativeDelta(start, event.tsMs)
                        }
                        openStart = null
                        counted = false
                    }
                }
            }
        }
        return RebufferResult(count, totalMs)
    }
}

/** 缓冲状态转换事件（纯数据，供 [PerfCalculator.rebuffer] 归集）。 */
data class BufferingEvent(
    val kind: Kind,
    val tsMs: Long,
    val userInitiated: Boolean = false,
) {
    enum class Kind { BUFFERING_START, PLAYING, FIRST_FRAME }
}
