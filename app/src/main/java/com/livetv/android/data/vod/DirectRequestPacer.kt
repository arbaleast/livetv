package com.livetv.android.data.vod

import kotlin.random.Random

/**
 * 直连豆瓣全局请求节流器。
 *
 * 目标是把并发调用拉平为严格递增的时间槽，避免住宅 IP 在短时间内收到突发请求。
 * 锁内只计算并推进 `nextAllowedAtMs`（不睡眠），随后在锁外按计算出的等待时长睡眠，
 * 使其他线程能够立即排队计算自己的时间槽。时间槽间隔为
 * `BASE_INTERVAL_MS * jitterFactor`，抖动因子被夹在 `[0.8, 1.2]`，即 1600..2400 ms。
 *
 * 通过注入 `nowMs` / `jitterFactor` / `sleepMs`，单测可以做到零真实睡眠且完全确定。
 */
open class DirectRequestPacer(
    private val baseIntervalMs: Long = BASE_INTERVAL_MS,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val jitterFactor: () -> Double = { Random.nextDouble(MIN_JITTER, MAX_JITTER) },
    private val sleepMs: (Long) -> Unit = ::defaultSleep,
) {
    private val lock = Any()
    private var nextAllowedAtMs: Long = Long.MIN_VALUE

    /** 获取一个发送时间槽：必要时阻塞到该槽位放行。 */
    open fun acquire() {
        val waitMs = synchronized(lock) {
            val now = nowMs()
            val slotAtMs = if (nextAllowedAtMs <= now) now else nextAllowedAtMs
            nextAllowedAtMs = saturatingAdd(slotAtMs, jitteredIntervalMs())
            slotAtMs - now
        }
        if (waitMs > 0) sleepMs(waitMs)
    }

    private fun jitteredIntervalMs(): Long {
        val factor = jitterFactor().let { value ->
            if (value.isNaN() || value.isInfinite()) 1.0 else value
        }.coerceIn(MIN_JITTER, MAX_JITTER)
        val base = baseIntervalMs.coerceAtLeast(1L)
        return (base * factor).toLong().coerceAtLeast(1L)
    }

    private fun saturatingAdd(a: Long, b: Long): Long {
        val sum = a + b
        return if (b > 0 && sum < a) Long.MAX_VALUE else sum
    }

    companion object {
        const val BASE_INTERVAL_MS: Long = 2_000L
        const val MIN_JITTER: Double = 0.8
        const val MAX_JITTER: Double = 1.2

        private fun defaultSleep(ms: Long) {
            try {
                Thread.sleep(ms)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}
