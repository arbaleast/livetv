package com.livetv.android.ui.shared.playerloading

/**
 * 加载态防闪烁控制器（纯 Kotlin）。
 *
 * - [PlayerLoadingState.INITIAL_LOAD]、[PlayerLoadingState.CHANNEL_SWITCH]、
 *   [PlayerLoadingState.RECONNECTING] 与 `immediate = true` 的请求立即展示；
 * - [PlayerLoadingState.BUFFERING] 及 `backgroundLit = true` 的播中缓冲延迟
 *   [bufferingDelayMs] 确认未恢复后再展示；
 * - 一旦展示至少保留 [minVisibleMs]，避免进度条拖动与瞬时网络抖动引发动画闪烁；
 * - 生成序号确保过期的延迟任务不会改写新状态。
 */
class PlayerLoadingDebounceController(
    private val scheduler: PlayerLoadingScheduler,
    private val onRender: (PlayerLoadingRequest?) -> Unit,
    private val bufferingDelayMs: Long = DEFAULT_BUFFERING_DELAY_MS,
    private val minVisibleMs: Long = DEFAULT_MIN_VISIBLE_MS,
) {
    companion object {
        const val DEFAULT_BUFFERING_DELAY_MS: Long = 250L
        const val DEFAULT_MIN_VISIBLE_MS: Long = 300L
    }

    private var generation = 0L
    private var pendingShow: PlayerLoadingCancelToken? = null
    private var pendingHide: PlayerLoadingCancelToken? = null
    private var visible = false
    private var visibleSinceMs = 0L
    private var lastRequest: PlayerLoadingRequest? = null

    val isVisible: Boolean
        get() = visible

    val currentRequest: PlayerLoadingRequest?
        get() = if (visible) lastRequest else null

    /** 提交新场景；[PlayerLoadingState.IDLE] 走最短展示窗口后隐藏。 */
    fun request(request: PlayerLoadingRequest) {
        val token = ++generation
        cancelPendingShow()
        cancelPendingHide()
        if (request.scene == PlayerLoadingState.IDLE) {
            scheduleHide(token)
            return
        }
        lastRequest = request
        val needsConfirmation = !request.immediate &&
            (request.scene == PlayerLoadingState.BUFFERING || request.backgroundLit)
        if (!visible && needsConfirmation) {
            pendingShow = scheduler.postDelayed(bufferingDelayMs) {
                pendingShow = null
                showNow(request, token)
            }
            return
        }
        showNow(request, token)
    }

    /** 请求结束加载态，遵守最短展示窗口。 */
    fun clear() {
        scheduleHide(++generation)
    }

    /** 立即撤销所有延迟任务并卸载画面，供 `onStop` / `onDestroy` 调用。 */
    fun cancel() {
        generation++
        cancelPendingShow()
        cancelPendingHide()
        visible = false
        lastRequest = null
        onRender(null)
    }

    private fun showNow(request: PlayerLoadingRequest, token: Long) {
        if (token != generation) return
        if (!visible) {
            visible = true
            visibleSinceMs = scheduler.nowMs()
        }
        lastRequest = request
        onRender(request)
    }

    private fun scheduleHide(token: Long) {
        cancelPendingShow()
        if (!visible) {
            lastRequest = null
            return
        }
        val remaining = minVisibleMs - (scheduler.nowMs() - visibleSinceMs)
        if (remaining <= 0L) {
            hideNow()
            return
        }
        cancelPendingHide()
        pendingHide = scheduler.postDelayed(remaining) {
            pendingHide = null
            if (token == generation) hideNow()
        }
    }

    private fun hideNow() {
        if (!visible) return
        visible = false
        lastRequest = null
        onRender(null)
    }

    private fun cancelPendingShow() {
        pendingShow?.cancel()
        pendingShow = null
    }

    private fun cancelPendingHide() {
        pendingHide?.cancel()
        pendingHide = null
    }
}
