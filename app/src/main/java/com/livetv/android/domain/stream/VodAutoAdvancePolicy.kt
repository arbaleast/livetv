package com.livetv.android.domain.stream

/**
 * 点播续播判定结果（纯 Kotlin）。
 *
 * - [NOT_APPLICABLE]：会话非点播轮播（`autoAdvanceOnEnd = false`），调用方保持直播/静态源原逻辑；
 * - [ADVANCE]：判定为正常续播或短结束但未达保护上限，推进洗牌袋取下一期；
 * - [PROTECT]：连续短结束达到保护上限，停止推进并转既有 `handlePlaybackError` / `applyRetryPolicy`。
 */
enum class AutoAdvanceDecision {
    NOT_APPLICABLE,
    ADVANCE,
    PROTECT,
}

/**
 * 点播自动续播与连续短结束保护状态机（纯 Kotlin，零 `android.*` / `androidx.media3.*`）。
 *
 * 由 `PlayerManager` 在 `Player.STATE_ENDED` 回调里调用。有效播放时长以进入
 * `Player.STATE_READY` 起算；若尚未进入 `STATE_READY` 就 `STATE_ENDED`（畸形空流），按 `0ms`
 * 计入短结束计数。时长可由调用方显式传入 [evaluateEnd] 的 `playedDurationMs`，或由注入的 [clock]
 * 结合 [markReady] 记录的时间点计算，L1 纯 JVM 单测全程零 `sleep`。
 *
 * 切台 / 开启新频道会话调用 [reset] 清零计数，杜绝跨台串计数；正常播放时长超过阈值后也自动清零。
 * 阈值与保护上限由构造参数注入（编码阶段收敛到 `reference/parameters.md`）。
 */
class VodAutoAdvancePolicy(
    private val shortEndThresholdMs: Long = DEFAULT_SHORT_END_THRESHOLD_MS,
    private val protectionMaxCount: Int = DEFAULT_PROTECTION_MAX_COUNT,
    private val clock: Clock = MonotonicClock,
) {
    private var readySinceMs: Long? = null
    private var consecutiveShortEnds = 0

    /** 播放器进入 `STATE_READY` 时调用，记录有效播放起算点。 */
    fun markReady() {
        readySinceMs = clock.nowMs()
    }

    /**
     * `STATE_ENDED` 时判定下一步动作。
     *
     * @param autoAdvanceOnEnd 会话是否为点播轮播；`false` 时直接返回 [AutoAdvanceDecision.NOT_APPLICABLE]。
     * @param playedDurationMs 可选的已播有效时长；非空时优先采用（便于测试与调用方精确控制），
     * 为空时用 [clock] 与 [markReady] 记录点之差；从未进入 `STATE_READY` 按 `0ms` 计。
     */
    fun evaluateEnd(
        autoAdvanceOnEnd: Boolean,
        playedDurationMs: Long? = null,
    ): AutoAdvanceDecision {
        if (!autoAdvanceOnEnd) return AutoAdvanceDecision.NOT_APPLICABLE

        val effectiveMs = playedDurationMs
            ?: readySinceMs?.let { clock.nowMs() - it }
            ?: 0L
        // 每期结束后清除起算点，下一期 STATE_READY 会重新 markReady
        readySinceMs = null

        if (effectiveMs < shortEndThresholdMs) {
            consecutiveShortEnds++
            return if (consecutiveShortEnds >= protectionMaxCount) {
                AutoAdvanceDecision.PROTECT
            } else {
                AutoAdvanceDecision.ADVANCE
            }
        }

        // 正常播放时长：视为健康播放，清零连续短结束计数
        consecutiveShortEnds = 0
        return AutoAdvanceDecision.ADVANCE
    }

    /** 切台或开启新频道会话时清零全部计数，避免跨台串计数。 */
    fun reset() {
        readySinceMs = null
        consecutiveShortEnds = 0
    }

    /** 当前连续短结束计数，供诊断与测试断言读取。 */
    fun consecutiveShortEndCount(): Int = consecutiveShortEnds

    companion object {
        /** 短结束判定阈值：不足该时长的播放视为畸形空流（毫秒）。 */
        const val DEFAULT_SHORT_END_THRESHOLD_MS = 2_000L

        /** 连续短结束保护上限：达到该计数后停止推进并转降级（次）。 */
        const val DEFAULT_PROTECTION_MAX_COUNT = 3
    }
}
