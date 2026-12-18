package com.livetv.android.webplayer

import android.os.SystemClock
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.perf.PerfEngine
import com.livetv.android.domain.perf.PerfSnapshot
import com.livetv.android.domain.perf.PlaybackPerfRecorder
import com.livetv.android.domain.perf.SelfHealEvent

/**
 * CCTV WebView 播放性能打点协作者。
 *
 * 下沉在 [CctvWebEngine] 内部，壳层 `CctvWebPlayerActivity` 零增行（守住 900 行硬上限）。
 * 世代号直接复用 `CctvWebSwitchGeneration`（页面加载的 [generation]），单调时钟统一传
 * [SystemClock.elapsedRealtime]，计时归集与字段编码全部交给纯 Kotlin 的 [PlaybackPerfRecorder]。
 *
 * WebView 没有独立选源阶段，页面地址即流地址，故解析起止落在同一加载事件内（t_resolve≈0）；
 * t_prepare 由「页面开始加载 → 真首帧」表达。切台打断由 [PlaybackPerfRecorder.startSession]
 * 的世代切换自动把上一会话记为 aborted，无需壳层额外回调。
 */
internal class CctvWebPerformanceMonitor(
    logSink: LogSink,
    onSnapshot: (PerfSnapshot) -> Unit = {},
) {
    private val recorder = PlaybackPerfRecorder(
        clockMs = { SystemClock.elapsedRealtime() },
        logSink = logSink,
        tag = LogTag.CCTV_WEB,
        onSnapshot = onSnapshot,
    )

    private var sessionGeneration: Long = -1L

    /** 页面开始加载：绑定世代与频道，记录解析起止（WebView 无独立选源，二者同一时刻）。 */
    fun onLoadStart(generation: Long, channelId: String, url: String?) {
        if (sessionGeneration == generation) return
        sessionGeneration = generation
        recorder.startSession(generation, PerfEngine.WEBVIEW, channelId)
        recorder.markResolveStart(generation)
        recorder.markStreamReady(generation, url)
    }

    /** 真首帧：logTtffIfNeeded 成功分支调用，关闭 prepare 与 ttff 窗口。 */
    fun onFirstFrame(generation: Long) {
        if (generation != sessionGeneration) return
        recorder.markFirstFrame(generation)
    }

    /** 主文档 HTTP 403/429 自愈事件。 */
    fun onHttpError(generation: Long, statusCode: Int) {
        if (generation != sessionGeneration) return
        when (statusCode) {
            403 -> recorder.addSelfHeal(generation, SelfHealEvent.HTTP_403)
            429 -> recorder.addSelfHeal(generation, SelfHealEvent.HTTP_429)
        }
    }

    /** 跨引擎降级到原生：记自愈事件并打断 WebView 会话。 */
    fun onEngineDowngrade() {
        val generation = sessionGeneration
        if (generation < 0L) return
        recorder.addSelfHeal(generation, SelfHealEvent.NATIVE_DOWNGRADE)
        recorder.abort(generation)
        sessionGeneration = -1L
    }

    /** 加载超时仍无首帧：打断会话，避免 ttff 挂起。 */
    fun onLoadTimeout(generation: Long) {
        if (generation != sessionGeneration) return
        recorder.abort(generation)
    }

    /** 不可变快照，供阶段二 Debug HUD 订阅；世代不匹配返回 null。 */
    fun snapshot(generation: Long): PerfSnapshot? = recorder.snapshot(generation)
}
