package com.livetv.android.util

/**
 * TV 端连按上下键切台的**防抖 + 待切频道推演**纯策略（无 Android 依赖，可纯 JVM 单测）。
 *
 * 遥控器连按 `DPAD_UP` / `DPAD_DOWN` 时不能每按一次就真正起播一路流：每次起播都要重建
 * 会话与解码器，连按会堆积一串即将被丢弃的请求。正确顺序是：
 * 1. 按键即刻在本地把目标下标向前推进一格（纯计算，不打网络）；
 * 2. 每次按键重置 [DEBOUNCE_MS] 计时器；
 * 3. 停顿满 [DEBOUNCE_MS] 后才把最终目标交给调用方真正切台。
 *
 * 同时负责"跳不过去的频道"：CCTV 在 TV 端由
 * [TvChannelRoutePolicy] 判为不可路由，推演时要按 [isPlayable] 跳过。
 */
object TvZapDebouncePolicy {

    /** 连按停止到真正切台之间的等待窗口（毫秒）。 */
    const val DEBOUNCE_MS = 300L

    /**
     * 从 [anchorIndex] 出发按 [direction] 推演一格，返回落在 `0 until size` 内的原始下标（环绕）。
     *
     * [anchorIndex] 不在有效区间（未定位到当前频道）时：向下取 `0`、向上取末位。
     *
     * @return 目标下标；`size <= 0` 或 `direction == 0` 时返回 `null`
     */
    fun stepIndex(anchorIndex: Int, direction: Int, size: Int): Int {
        if (size <= 0) return -1
        val step = if (direction >= 0) 1 else -1
        val base = if (anchorIndex in 0 until size) {
            anchorIndex
        } else {
            if (step > 0) -1 else size
        }
        return ((base + step) % size + size) % size
    }

    /**
     * 从 [anchorIndex] 出发按 [direction] 连续步进，返回第一个 [isPlayable] 为真的下标。
     *
     * 最多遍历一整圈（`size` 次）；一圈内都不可播放时返回 `null`，由调用方给出兜底提示。
     */
    fun resolveTargetIndex(
        anchorIndex: Int,
        direction: Int,
        size: Int,
        isPlayable: (Int) -> Boolean,
    ): Int? {
        if (size <= 0 || direction == 0) return null
        var index = anchorIndex
        repeat(size) {
            val next = stepIndex(index, direction, size)
            if (next < 0) return null
            if (isPlayable(next)) return next
            index = next
        }
        return null
    }

    /**
     * 距离上一次按键已等待 [elapsedMs] 时，是否已经越过防抖窗口。
     */
    fun shouldCommit(elapsedMs: Long): Boolean = elapsedMs >= DEBOUNCE_MS

    /**
     * 距离防抖窗口结束还剩多少毫秒（用于 `Handler.postDelayed`），已超时返回 `0`。
     */
    fun remainingDelay(elapsedMs: Long): Long =
        (DEBOUNCE_MS - elapsedMs).coerceIn(0L, DEBOUNCE_MS)
}
