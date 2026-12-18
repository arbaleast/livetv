package com.livetv.android.domain.stream

import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/**
 * 进程级 4K 轮播洗牌袋协调器（纯 Kotlin，零 `android.*`）。
 *
 * 只持有一个 [AtomicReference] 状态，所有推进走 CAS，保证原生解析器与 WebView 兜底
 * 在多线程解析 / 快速切台下看到同一袋序列，不会各自重排撞回刚失败的节目。
 *
 * [loadPool] 由 `data/cctv` 以 `Cctv4kVodPoolProvider` 注入，本协调器不感知资产文件与 JSON。
 */
class VodShuffleCoordinator(
    private val loadPool: () -> List<Cctv4kVodItem>,
    private val random: Random = Random.Default,
    private val avoidLast: Boolean = true,
) {
    private val state = AtomicReference(VodShuffleState(emptyList(), null))

    /** 当前状态快照，供守卫测试与诊断读取；不参与推进。 */
    fun snapshot(): VodShuffleState = state.get()

    /** 仅供测试与会话切换时重置到冷启动状态。 */
    fun reset() {
        state.set(VodShuffleState(emptyList(), null))
    }

    /**
     * 推进共享洗牌袋取下一期（CAS 循环）。
     *
     * [avoidLast] 为 null 时用构造默认值；原生解析与 WebView 兜底共用同一袋状态，
     * 仅跨轮首尾避重策略可按调用方覆盖，不影响袋内正常消耗。
     * 池为空返回 `null` 且状态不变；CAS 失败重读最新状态重试，避免并发丢失推进。
     */
    fun pickNext(avoidLast: Boolean? = null): Cctv4kVodItem? {
        val items = loadPool()
        if (items.isEmpty()) return null
        val effectiveAvoidLast = avoidLast ?: this.avoidLast
        while (true) {
            val current = state.get()
            val result = VodShuffleBag.pickNextWithBag(
                items = items,
                state = current,
                avoidLast = effectiveAvoidLast,
                random = random,
            )
            if (result.item == null) return null
            if (state.compareAndSet(current, result.state)) return result.item
        }
    }
}
