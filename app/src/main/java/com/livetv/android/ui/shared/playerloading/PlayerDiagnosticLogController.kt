package com.livetv.android.ui.shared.playerloading

import com.livetv.android.domain.vod.ui.VodBufferDiagnosticAggregator
import com.livetv.android.domain.vod.ui.VodBufferLoadKind
import com.livetv.android.domain.vod.ui.VodDiagnosticLine
import com.livetv.android.domain.vod.ui.VodDiagnosticTone
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticBuffer
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticFormatter
import com.livetv.android.domain.vod.ui.VodStartupEvent
import com.livetv.android.domain.vod.ui.VodTransferSpeedMeter

/** 只读诊断日志出口，由 UniversalPlayerLoadingOverlay 实现。 */
interface PlayerDiagnosticLogTarget {
    fun showDebugLogs(lines: List<VodDiagnosticLine>)
    fun fadeOutDebugLogs()
    fun clearDebugLogs()
}

/** 播放器播放态中与诊断日志生命周期相关的子集。 */
enum class PlayerDiagnosticPlaybackState {
    BUFFERING,
    READY,
}

/**
 * 共享点播过程状态控制层（v2）：
 * - 入口严格按 `(generation, attemptId)` 校验归属，旧世代/旧线路迟到事件直接丢弃；
 * - 换线/重试（`beginsNewAttempt`）绝不清屏、绝不清空历史，仅推进 `attemptId` 并使用温和普通色调；
 * - 取消跨事件 350ms 覆盖，保留 `LookupStarted` 80ms 缓存命中防闪期；
 * - 同轮内 `CandidateFound` + `LineConnecting` 原地合并为单行（每轮最多 2 行：来源/连接 + 加载画面）；
 * - `onSeekStarted()` 带 600ms 有效期自动复位，防命中本地缓冲后悬挂；
 * - 支持与中央 `primaryText` 防复读：短时缓冲左下角保持安静，停滞 >= 3500ms 才追加慢网提示；
 * - 首帧 / 终态失败 / `release()` 立即取消全部定时器，0ms 退场阻塞。
 */
class PlayerDiagnosticLogController(
    private val target: PlayerDiagnosticLogTarget,
    private val startupBuffer: VodStartupDiagnosticBuffer? = null,
    bufferMaxLines: Int = VodBufferDiagnosticAggregator.DEFAULT_MAX_LINES,
    private val scheduler: PlayerLoadingScheduler? = null,
    @Suppress("UNUSED_PARAMETER")
    private val clockMs: () -> Long = { scheduler?.nowMs() ?: 0L },
    private val lookupGraceMs: Long = DEFAULT_LOOKUP_GRACE_MS,
    private val seekExpiryMs: Long = DEFAULT_SEEK_EXPIRY_MS,
    private val slowNetworkThresholdMs: Long = DEFAULT_SLOW_NETWORK_THRESHOLD_MS,
    private val bufferRefreshIntervalMs: Long = DEFAULT_BUFFER_REFRESH_INTERVAL_MS,
    private val bufferTimeoutMs: Long = DEFAULT_BUFFER_TIMEOUT_MS,
    private val speedBytesPerSecProvider: () -> Long = { 0L },
) {
    companion object {
        const val DEFAULT_LOOKUP_GRACE_MS: Long = 80L
        const val DEFAULT_SEEK_EXPIRY_MS: Long = 600L
        const val DEFAULT_SLOW_NETWORK_THRESHOLD_MS: Long = 3_500L
        const val DEFAULT_BUFFER_REFRESH_INTERVAL_MS: Long = 500L
        const val DEFAULT_BUFFER_TIMEOUT_MS: Long = 4_000L
        private const val LOW_SPEED_STALL_BYTES_PER_SEC: Long = 8 * 1_024L
        const val USER_BUFFER_NO_RESPONSE_TEXT: String = "线路无响应，可右上角换一条"
        const val USER_BUFFER_SLOW_GUIDE_TEXT: String = "缓冲较慢，可右上角换一条"
        private const val MAX_VISIBLE_LINES: Int = 4
    }

    private enum class Mode {
        IDLE,
        STARTUP,
        BUFFERING,
        FAILED,
    }

    private val maxLines = bufferMaxLines.coerceIn(1, MAX_VISIBLE_LINES)
    private var mode = Mode.IDLE
    private var firstFrameRendered = false
    private var activeGeneration: Long = 0L
    private var activeAttemptId: Int = 0
    private var mediaPrepareShownForAttempt: Boolean = false
    private var candidateRowIndexForAttempt: Int = -1
    private var candidateSourceLabelForAttempt: String? = null
    private var isSeeking: Boolean = false
    private var seekTargetPositionMs: Long? = null
    private var bufferingLoadErrorSeen: Boolean = false
    private var bufferingTimedOut: Boolean = false
    private val visibleLines = ArrayList<VodDiagnosticLine>(MAX_VISIBLE_LINES)
    private var lastRendered: List<VodDiagnosticLine> = emptyList()
    private var lookupGraceTask: PlayerLoadingCancelToken? = null
    private var seekExpiryTask: PlayerLoadingCancelToken? = null
    private var bufferRefreshTask: PlayerLoadingCancelToken? = null
    private var slowNetworkTask: PlayerLoadingCancelToken? = null
    private var slowNetworkShownThisRound: Boolean = false
    private var released = false

    /** 新播放会话：清空起播与缓冲状态，旧 generation 的事件随后会被过滤。 */
    fun onSessionReset(generation: Long) {
        if (released) return
        activeGeneration = generation
        activeAttemptId = 0
        resetAttemptTracking()
        isSeeking = false
        startupBuffer?.startSession(generation)
        cancelTimers()
        firstFrameRendered = false
        slowNetworkShownThisRound = false
        mode = Mode.IDLE
        visibleLines.clear()
        lastRendered = emptyList()
        target.clearDebugLogs()
    }

    /** 消费起播事件；入口先校验 `(generation, attemptId)`，过期事件直接丢弃。 */
    fun onStartupEvent(event: VodStartupEvent) {
        if (released || mode == Mode.FAILED) return
        val buffer = startupBuffer
        if (buffer != null) {
            if (event.generation != buffer.activeGeneration) return
        } else if (activeGeneration != 0L && event.generation != activeGeneration) {
            return
        }
        if (event.attemptId < activeAttemptId) return

        if (event is VodStartupEvent.FirstFrameRendered) {
            handleFirstFrameReached()
            return
        }

        if (event.beginsNewAttempt) {
            firstFrameRendered = false
            activeAttemptId = maxOf(activeAttemptId, event.attemptId)
            resetAttemptTracking()
            slowNetworkShownThisRound = false
            if (buffer != null) {
                if (event.beginsNewAttempt) buffer.beginAttempt()
            }
            mode = Mode.STARTUP
            val text = VodStartupDiagnosticFormatter.formatUserStatus(event) ?: return
            appendLine(
                VodDiagnosticLine(text, VodDiagnosticTone.NORMAL),
                slowText = VodStartupDiagnosticFormatter.USER_SLOW_STARTUP_TEXT,
            )
            return
        }

        if (firstFrameRendered) return

        if (event.attemptId > activeAttemptId) {
            activeAttemptId = event.attemptId
            resetAttemptTracking()
        }

        if (event is VodStartupEvent.MediaPrepareStarted) {
            if (mediaPrepareShownForAttempt) return
            mediaPrepareShownForAttempt = true
        }

        val text = VodStartupDiagnosticFormatter.formatUserStatus(event) ?: return
        mode = Mode.STARTUP

        // LookupStarted 享 80ms 缓存命中防闪期：80ms 内命中缓存直接取消检索行；超 80ms 正常上屏。
        if (event is VodStartupEvent.LookupStarted) {
            val sched = scheduler
            if (sched != null && lookupGraceMs > 0L && visibleLines.isEmpty()) {
                lookupGraceTask?.cancel()
                lookupGraceTask = sched.postDelayed(lookupGraceMs) {
                    lookupGraceTask = null
                    if (!released && !firstFrameRendered && mode == Mode.STARTUP && visibleLines.isEmpty()) {
                        appendLine(
                            VodDiagnosticLine(text, VodDiagnosticTone.NORMAL),
                            slowText = VodStartupDiagnosticFormatter.USER_SLOW_STARTUP_TEXT,
                        )
                    }
                }
                return
            }
            appendLine(
                VodDiagnosticLine(text, VodDiagnosticTone.NORMAL),
                slowText = VodStartupDiagnosticFormatter.USER_SLOW_STARTUP_TEXT,
            )
            return
        }

        // 同轮内 CandidateFound + LineConnecting 原地合并为单行，保持每轮最多 2 行。
        if (event is VodStartupEvent.CandidateFound) {
            candidateSourceLabelForAttempt = event.sourceLabel
            appendLine(
                VodDiagnosticLine(text, VodDiagnosticTone.NORMAL),
                slowText = VodStartupDiagnosticFormatter.USER_SLOW_STARTUP_TEXT,
            )
            candidateRowIndexForAttempt = visibleLines.lastIndex
            return
        }

        if (event is VodStartupEvent.LineConnecting && candidateRowIndexForAttempt in visibleLines.indices) {
            val merged = VodStartupDiagnosticFormatter.formatMergedConnecting(
                sourceLabel = candidateSourceLabelForAttempt,
                lineLabel = event.lineLabel,
            )
            replaceLineAt(
                index = candidateRowIndexForAttempt,
                line = VodDiagnosticLine(merged, VodDiagnosticTone.NORMAL),
                slowText = VodStartupDiagnosticFormatter.USER_SLOW_STARTUP_TEXT,
            )
            return
        }

        appendLine(
            VodDiagnosticLine(text, VodDiagnosticTone.NORMAL),
            slowText = VodStartupDiagnosticFormatter.USER_SLOW_STARTUP_TEXT,
        )
    }

    /** 某些宿主只通过播放器回调上报首帧；与 FirstFrameRendered 严格幂等。 */
    fun onFirstFrameRendered() {
        if (released || mode == Mode.FAILED) return
        handleFirstFrameReached()
    }

    fun onPlaybackStateChanged(playbackState: PlayerDiagnosticPlaybackState) {
        if (released || mode == Mode.FAILED) return
        when (playbackState) {
            PlayerDiagnosticPlaybackState.BUFFERING -> {
                if (!firstFrameRendered || mode == Mode.BUFFERING) return
                enterBufferingMode()
            }

            PlayerDiagnosticPlaybackState.READY -> {
                clearSeekPending()
                if (mode != Mode.BUFFERING) return
                clearBuffer()
            }
        }
    }

    /** 用户触发 Seek：置 `isSeeking = true`、记录目标位置并设 600ms 有效期，防止命中本地缓冲后悬挂。 */
    fun onSeekStarted(targetPositionMs: Long? = null) {
        if (released || mode == Mode.FAILED) return
        isSeeking = true
        seekTargetPositionMs = targetPositionMs
        seekExpiryTask?.cancel()
        seekExpiryTask = scheduler?.postDelayed(seekExpiryMs) {
            seekExpiryTask = null
            if (mode != Mode.BUFFERING) {
                isSeeking = false
                seekTargetPositionMs = null
            }
        }
        if (mode == Mode.BUFFERING) {
            enterBufferingMode()
        }
    }

    /** 兼容既有调用方：等价于 [onSeekStarted]。 */
    fun onSeekCommitted(targetPositionMs: Long? = null) {
        onSeekStarted(targetPositionMs)
    }

    /** 终态失败（全部片源耗尽或播放器致命错误）：立即取消全部定时器并停止接收迟到回调。 */
    fun onPlaybackFailed() {
        if (released) return
        cancelTimers()
        isSeeking = false
        visibleLines.clear()
        lastRendered = emptyList()
        slowNetworkShownThisRound = false
        mode = Mode.FAILED
        target.clearDebugLogs()
    }

    @Suppress("UNUSED_PARAMETER")
    fun onLoadStarted(kind: VodBufferLoadKind, loadTaskId: Long) {
        // 静默过滤单次 HLS 分片请求计数。
    }

    @Suppress("UNUSED_PARAMETER")
    fun onLoadCompleted(
        kind: VodBufferLoadKind,
        bytesLoaded: Long,
        loadDurationMs: Long,
        loadTaskId: Long,
    ) {
        // 静默过滤单次分片字节数与耗时，绝不取消 3500ms 慢网定时器。
    }

    @Suppress("UNUSED_PARAMETER")
    fun onLoadCanceled(kind: VodBufferLoadKind, loadTaskId: Long) {
        // 静默过滤。
    }

    @Suppress("UNUSED_PARAMETER")
    fun onLoadError(
        kind: VodBufferLoadKind,
        loadDurationMs: Long,
        loadTaskId: Long,
    ) {
        if (!acceptsLoadEvents()) return
        bufferingLoadErrorSeen = true
        if (!bufferingTimedOut) {
            renderSingleBufferingLine(VodStartupDiagnosticFormatter.USER_BUFFER_ERROR_TEXT)
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun onDecoderInitialized(decoderName: String, initializationDurationMs: Long) {
        // 静默过滤解码器型号，仅保留在信息 HUD / logcat。
    }

    /** 宿主停止或出现致命错误时立即清理日志，保留首帧状态供返回后继续使用。 */
    fun clearNow() {
        if (released) return
        cancelTimers()
        visibleLines.clear()
        lastRendered = emptyList()
        slowNetworkShownThisRound = false
        isSeeking = false
        mode = Mode.IDLE
        target.clearDebugLogs()
    }

    /** 页面销毁时释放控制层；立即取消全部定时器并忽略后续一切迟到回调。 */
    fun release() {
        if (released) return
        clearNow()
        released = true
    }

    internal fun isSeekingActiveForTest(): Boolean = isSeeking

    private fun resetAttemptTracking() {
        mediaPrepareShownForAttempt = false
        candidateRowIndexForAttempt = -1
        candidateSourceLabelForAttempt = null
    }

    private fun clearSeekPending() {
        isSeeking = false
        seekTargetPositionMs = null
        seekExpiryTask?.cancel()
        seekExpiryTask = null
    }

    private fun handleFirstFrameReached() {
        cancelTimers()
        clearSeekPending()
        if (firstFrameRendered) return
        firstFrameRendered = true
        if (visibleLines.isNotEmpty()) {
            target.fadeOutDebugLogs()
        }
    }

    private fun enterBufferingMode() {
        lookupGraceTask?.cancel()
        lookupGraceTask = null
        bufferRefreshTask?.cancel()
        bufferRefreshTask = null
        slowNetworkTask?.cancel()
        slowNetworkTask = null
        seekExpiryTask?.cancel()
        seekExpiryTask = null
        visibleLines.clear()
        lastRendered = emptyList()
        slowNetworkShownThisRound = false
        bufferingLoadErrorSeen = false
        bufferingTimedOut = false
        mode = Mode.BUFFERING
        val initialText = VodTransferSpeedMeter.formatBufferingLine(
            isSeeking = isSeeking,
            targetPositionMs = seekTargetPositionMs,
            speedBytesPerSec = speedBytesPerSecProvider(),
        )
        renderSingleBufferingLine(initialText)
        scheduleBufferingRefresh()
        scheduleBufferingTimeout()
    }

    private fun renderSingleBufferingLine(text: String) {
        val line = VodDiagnosticLine(text, VodDiagnosticTone.NORMAL)
        if (visibleLines.size == 1 && visibleLines[0] == line) return
        visibleLines.clear()
        visibleLines.add(line)
        showIfChanged(visibleLines.toList())
    }

    private fun scheduleBufferingRefresh() {
        bufferRefreshTask?.cancel()
        bufferRefreshTask = null
        val sched = scheduler ?: return
        if (bufferRefreshIntervalMs <= 0L) return
        bufferRefreshTask = sched.postDelayed(bufferRefreshIntervalMs) {
            bufferRefreshTask = null
            if (released || mode != Mode.BUFFERING || bufferingTimedOut) return@postDelayed
            val liveText = VodTransferSpeedMeter.formatBufferingLine(
                isSeeking = isSeeking,
                targetPositionMs = seekTargetPositionMs,
                speedBytesPerSec = speedBytesPerSecProvider(),
            )
            renderSingleBufferingLine(liveText)
            scheduleBufferingRefresh()
        }
    }

    private fun scheduleBufferingTimeout() {
        slowNetworkTask?.cancel()
        slowNetworkTask = null
        val sched = scheduler ?: return
        if (bufferTimeoutMs <= 0L) return
        slowNetworkTask = sched.postDelayed(bufferTimeoutMs) {
            slowNetworkTask = null
            if (released || mode != Mode.BUFFERING) return@postDelayed
            bufferingTimedOut = true
            bufferRefreshTask?.cancel()
            bufferRefreshTask = null
            val speed = speedBytesPerSecProvider()
            val guideText = if (speed < LOW_SPEED_STALL_BYTES_PER_SEC || bufferingLoadErrorSeen) {
                USER_BUFFER_NO_RESPONSE_TEXT
            } else {
                USER_BUFFER_SLOW_GUIDE_TEXT
            }
            renderSingleBufferingLine(guideText)
        }
    }

    private fun acceptsLoadEvents(): Boolean = !released && mode == Mode.BUFFERING

    private fun appendLine(line: VodDiagnosticLine, slowText: String?) {
        lookupGraceTask?.cancel()
        lookupGraceTask = null
        if (visibleLines.lastOrNull()?.text == line.text) return
        val limit = if (mode == Mode.BUFFERING) maxLines else MAX_VISIBLE_LINES
        visibleLines.add(line)
        while (visibleLines.size > limit) {
            visibleLines.removeAt(0)
            if (candidateRowIndexForAttempt >= 0) candidateRowIndexForAttempt -= 1
        }
        showIfChanged(visibleLines.toList())
        if (slowText != null && line.text != slowText) {
            scheduleSlowNetworkFallback(slowText)
        }
    }

    private fun replaceLineAt(index: Int, line: VodDiagnosticLine, slowText: String?) {
        lookupGraceTask?.cancel()
        lookupGraceTask = null
        if (index !in visibleLines.indices) {
            appendLine(line, slowText)
            return
        }
        if (visibleLines[index].text == line.text) return
        visibleLines[index] = line
        showIfChanged(visibleLines.toList())
        if (slowText != null && line.text != slowText) {
            scheduleSlowNetworkFallback(slowText)
        }
    }

    private fun scheduleSlowNetworkFallback(slowText: String) {
        slowNetworkTask?.cancel()
        slowNetworkTask = null
        if (slowNetworkShownThisRound || slowNetworkThresholdMs <= 0L) return
        val sched = scheduler ?: return
        slowNetworkTask = sched.postDelayed(slowNetworkThresholdMs) {
            slowNetworkTask = null
            if (released || mode == Mode.IDLE || mode == Mode.FAILED || slowNetworkShownThisRound) return@postDelayed
            if (mode == Mode.STARTUP && firstFrameRendered) return@postDelayed
            slowNetworkShownThisRound = true
            appendLine(
                VodDiagnosticLine(slowText, VodDiagnosticTone.NORMAL),
                slowText = null,
            )
        }
    }

    private fun cancelTimers() {
        lookupGraceTask?.cancel()
        lookupGraceTask = null
        seekExpiryTask?.cancel()
        seekExpiryTask = null
        bufferRefreshTask?.cancel()
        bufferRefreshTask = null
        slowNetworkTask?.cancel()
        slowNetworkTask = null
    }

    private fun clearBuffer() {
        cancelTimers()
        visibleLines.clear()
        lastRendered = emptyList()
        slowNetworkShownThisRound = false
        mode = Mode.IDLE
        target.clearDebugLogs()
    }

    private fun showIfChanged(lines: List<VodDiagnosticLine>) {
        if (lines == lastRendered) return
        lastRendered = lines
        target.showDebugLogs(lines)
    }
}
