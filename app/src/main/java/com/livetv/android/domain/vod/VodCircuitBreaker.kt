package com.livetv.android.domain.vod

/**
 * 熔断层级。Catalog Site、Playback Provider 与签名会话分别计数，互不影响。
 */
enum class VodCircuitLayer {
    CATALOG_SITE,
    PLAYBACK_PROVIDER,
    SIGNED_SESSION,
}

/**
 * 纯内存分层熔断器。
 *
 * - 无网络、超时与取消在前置过滤中直接忽略，不增加失败计数；
 * - 打开后不按时间自动恢复，只有显式 [tryHalfOpenProbe] 放行的单次探测可以关闭；
 * - 探测失败保持/重新打开，探测成功才关闭；
 * - 预过滤失败或取消若落在半开探测上，释放探测占用而不递增失败计数；
 * - 状态只在当前进程内存中存在，不持久化。
 */
class VodCircuitBreaker(
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
) {
    init {
        require(failureThreshold > 0) { "failureThreshold must be positive" }
    }

    private data class FailureState(
        var consecutiveFailures: Int = 0,
        var open: Boolean = false,
        var probeInFlight: Boolean = false,
    )

    private val states = mutableMapOf<Pair<VodCircuitLayer, String>, FailureState>()

    /** 记录一次成功请求。只有被显式放行的半开探测成功才允许关闭已打开的熔断。 */
    @Synchronized
    fun recordSuccess(layer: VodCircuitLayer, key: String) {
        val state = states[layer to key] ?: return
        if (state.open) {
            // 打开态且没有半开探测时保持原状态与记录；探测成功才关闭并清理。
            if (state.probeInFlight) {
                states.remove(layer to key)
            }
            return
        }
        // closed 成功不再保留 consecutiveFailures = 0 的空条目，避免 SIGNED_SESSION key 累积。
        states.remove(layer to key)
    }

    /** 记录一次失败；前置过滤类型不会计入失败率，但若占用半开探测则先释放探测资格。 */
    @Synchronized
    fun recordFailure(layer: VodCircuitLayer, key: String, error: VodSiteError) {
        if (isPreFiltered(error)) {
            val state = states[layer to key] ?: return
            if (state.open && state.probeInFlight) {
                state.probeInFlight = false
            }
            return
        }
        val state = state(layer, key)
        if (state.open) {
            // 已打开时，失败保留打开状态；若是半开探测失败，也重新保持打开。
            state.probeInFlight = false
            return
        }
        state.consecutiveFailures += 1
        if (state.consecutiveFailures >= failureThreshold) {
            state.open = true
            state.probeInFlight = false
        }
    }

    /** 请求取消不计入失败率；若取消的是半开探测，释放探测标记以便下次重新申请。 */
    @Synchronized
    fun recordCancellation(layer: VodCircuitLayer, key: String) {
        releaseHalfOpenProbe(layer, key)
    }

    /**
     * 释放半开探测占用，不计入失败率，也不改变熔断打开状态。
     *
     * 调用方在 [tryHalfOpenProbe] 返回 `true` 后，应在 `finally` 或异常路径中调用本方法
     * （或 [recordCancellation]），避免探测中断后 `probeInFlight` 长期占用。
     */
    @Synchronized
    fun releaseHalfOpenProbe(layer: VodCircuitLayer, key: String) {
        val state = states[layer to key] ?: return
        if (state.open) state.probeInFlight = false
    }

    /** 显式申请一次半开探测；只有已打开且当前没有探测在途时放行。 */
    @Synchronized
    fun tryHalfOpenProbe(layer: VodCircuitLayer, key: String): Boolean {
        val state = states[layer to key] ?: return false
        if (!state.open || state.probeInFlight) return false
        state.probeInFlight = true
        return true
    }

    @Synchronized
    fun isOpen(layer: VodCircuitLayer, key: String): Boolean =
        states[layer to key]?.open ?: false

    /** 供界面/测试读取当前连续失败计数；无状态时为 0。 */
    @Synchronized
    fun consecutiveFailures(layer: VodCircuitLayer, key: String): Int =
        states[layer to key]?.consecutiveFailures ?: 0

    @Synchronized
    fun isHalfOpenProbeInFlight(layer: VodCircuitLayer, key: String): Boolean =
        states[layer to key]?.probeInFlight ?: false

    /** 供单测确认成功清理后不会残留无状态 key。 */
    @Synchronized
    internal fun trackedStateCount(): Int = states.size

    private fun state(layer: VodCircuitLayer, key: String): FailureState =
        states.getOrPut(layer to key) { FailureState() }

    private fun isPreFiltered(error: VodSiteError): Boolean =
        error is VodSiteError.NetworkUnavailable || error is VodSiteError.Timeout

    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 3
    }
}
