package com.livetv.android.domain.vod.ui

/**
 * 点播播放器的前后台播放门控（纯 Kotlin，可 JVM 单测）。
 *
 * 宿主退后台后：
 * - `isForeground() == false`，[com.livetv.android.player.PlayerManager] 的门控入口据此拦截
 *   迟到的 `applyVodDecision` → `prepareVod()` 与新的 `playVod()`，阻止后台静默起播；
 * - 记录可恢复播放会话的采样位置与 playWhenReady；
 * - 若后台期间产生新的线路决策，只登记待执行 prepare，不在后台建 MediaSource。
 *
 * 回到前台时一次性取走恢复计划与待执行 prepare，由 PlayerManager 按既定入口恢复。
 */
class VodBackgroundPlaybackGate {

    data class ResumePlan(
        val positionMs: Long,
        val playWhenReady: Boolean,
    )

    data class DeferredPrepare(
        val url: String,
        val startPositionMs: Long?,
        val isRetry: Boolean,
    )

    data class StartResult(
        val deferredPrepare: DeferredPrepare?,
        val resumePlan: ResumePlan?,
    )

    @Volatile
    private var foreground: Boolean = true

    private var resumePlan: ResumePlan? = null
    private var deferredPrepare: DeferredPrepare? = null

    fun isForeground(): Boolean = foreground

    /**
     * 宿主退后台。重复调用幂等；返回 false 表示此前已处于后台门控。
     *
     * @param hasVodSession 是否存在可原地恢复的点播会话；false 时仅拦后台起播、不登记恢复计划
     */
    @Synchronized
    fun onHostStopped(
        positionMs: Long?,
        playWhenReady: Boolean,
        hasVodSession: Boolean,
    ): Boolean {
        if (!foreground) return false
        foreground = false
        resumePlan = if (hasVodSession) {
            ResumePlan(
                positionMs = (positionMs ?: 0L).coerceAtLeast(0L),
                playWhenReady = playWhenReady,
            )
        } else {
            null
        }
        return true
    }

    /** 后台门控期间产生的 prepare 决策：只登记，不在后台执行。 */
    @Synchronized
    fun deferPrepare(
        url: String,
        startPositionMs: Long?,
        isRetry: Boolean,
    ) {
        deferredPrepare = DeferredPrepare(url, startPositionMs, isRetry)
    }

    /**
     * 宿主回到前台。非后台态返回 null（不重复恢复）；返回时清空已消费的恢复计划与待执行 prepare。
     */
    @Synchronized
    fun onHostStarted(): StartResult? {
        if (foreground) return null
        foreground = true
        val result = StartResult(
            deferredPrepare = deferredPrepare,
            resumePlan = resumePlan,
        )
        deferredPrepare = null
        resumePlan = null
        return result
    }

    /** 页面销毁/播放器 release 时复位，避免残留后台状态污染下一次实例。 */
    @Synchronized
    fun reset() {
        foreground = true
        resumePlan = null
        deferredPrepare = null
    }
}
