package com.livetv.android.ui.shared.playerloading

import com.livetv.android.domain.vod.ui.VodBufferDiagnosticAggregator
import com.livetv.android.domain.vod.ui.VodBufferLoadKind
import com.livetv.android.domain.vod.ui.VodDiagnosticLine
import com.livetv.android.domain.vod.ui.VodDiagnosticTone
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticBuffer
import com.livetv.android.domain.vod.ui.VodStartupEvent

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
 * 共享播放诊断日志控制层：
 * - 起播阶段驱动四行时间轴并在首帧后淡出；
 * - 首帧后的缓冲阶段驱动聚合器，按真实加载回调刷新最多三行；
 * - 明确持有当前模式，恢复就绪、提交新 Seek、离开页面与销毁时按统一顺序清理。
 */
class PlayerDiagnosticLogController(
    private val target: PlayerDiagnosticLogTarget,
    private val startupBuffer: VodStartupDiagnosticBuffer? = null,
    bufferMaxLines: Int = VodBufferDiagnosticAggregator.DEFAULT_MAX_LINES,
) {
    private enum class Mode {
        IDLE,
        STARTUP,
        BUFFERING,
    }

    private val aggregator = VodBufferDiagnosticAggregator(maxLines = bufferMaxLines)
    private var mode = Mode.IDLE
    private var firstFrameRendered = false
    private var lastRendered: List<VodDiagnosticLine> = emptyList()
    private var released = false

    /** 新播放会话：清空起播与缓冲状态，旧 generation 的事件随后会被过滤。 */
    fun onSessionReset(generation: Long) {
        if (released) return
        aggregator.clear()
        startupBuffer?.startSession(generation)
        firstFrameRendered = false
        mode = Mode.IDLE
        lastRendered = emptyList()
        target.clearDebugLogs()
    }

    /** 消费起播诊断事件；首帧事件会触发时间轴淡出。 */
    fun onStartupEvent(event: VodStartupEvent) {
        if (released) return
        if (event.beginsNewAttempt) {
            aggregator.clear()
            firstFrameRendered = false
            mode = Mode.IDLE
            lastRendered = emptyList()
            target.clearDebugLogs()
        }
        val buffer = startupBuffer
        if (buffer == null) {
            if (event is VodStartupEvent.FirstFrameRendered) firstFrameRendered = true
            return
        }
        if (event.generation != buffer.activeGeneration) return
        if (event.beginsNewAttempt) buffer.beginAttempt()
        if (!buffer.append(event)) return
        if (event is VodStartupEvent.FirstFrameRendered) firstFrameRendered = true
        mode = Mode.STARTUP
        val texts = buffer.lines()
        val lines = texts.mapIndexed { index, text ->
            val tone = if (
                event is VodStartupEvent.FirstFrameRendered &&
                index == texts.lastIndex
            ) {
                VodDiagnosticTone.SUCCESS
            } else {
                VodDiagnosticTone.NORMAL
            }
            VodDiagnosticLine(text, tone)
        }
        showIfChanged(lines)
        if (event is VodStartupEvent.FirstFrameRendered) target.fadeOutDebugLogs()
    }

    /** 某些宿主只通过播放器回调上报首帧；重复调用保持幂等。 */
    fun onFirstFrameRendered() {
        if (released) return
        firstFrameRendered = true
    }

    fun onPlaybackStateChanged(playbackState: PlayerDiagnosticPlaybackState) {
        if (released) return
        when (playbackState) {
            PlayerDiagnosticPlaybackState.BUFFERING -> {
                if (!firstFrameRendered || mode == Mode.BUFFERING) return
                aggregator.clear()
                lastRendered = emptyList()
                target.clearDebugLogs()
                mode = Mode.BUFFERING
            }

            PlayerDiagnosticPlaybackState.READY -> {
                if (mode != Mode.BUFFERING) return
                clearBuffer()
            }
        }
    }

    /** 新 Seek 提交：旧缓冲日志立即清空，后续加载回调重新聚合。 */
    fun onSeekCommitted() {
        if (released) return
        aggregator.clear()
        if (mode == Mode.BUFFERING) {
            lastRendered = emptyList()
            target.clearDebugLogs()
        }
    }

    fun onLoadStarted(kind: VodBufferLoadKind, loadTaskId: Long) {
        if (!acceptsLoadEvents()) return
        aggregator.onLoadStarted(kind, loadTaskId)
        renderBuffer()
    }

    fun onLoadCompleted(
        kind: VodBufferLoadKind,
        bytesLoaded: Long,
        loadDurationMs: Long,
        loadTaskId: Long,
    ) {
        if (!acceptsLoadEvents()) return
        aggregator.onLoadCompleted(kind, bytesLoaded, loadDurationMs, loadTaskId)
        renderBuffer()
    }

    fun onLoadCanceled(kind: VodBufferLoadKind, loadTaskId: Long) {
        if (!acceptsLoadEvents()) return
        aggregator.onLoadCanceled(kind, loadTaskId)
        renderBuffer()
    }

    fun onLoadError(
        kind: VodBufferLoadKind,
        loadDurationMs: Long,
        loadTaskId: Long,
    ) {
        if (!acceptsLoadEvents()) return
        aggregator.onLoadError(kind, loadDurationMs, loadTaskId)
        renderBuffer()
    }

    fun onDecoderInitialized(decoderName: String, initializationDurationMs: Long) {
        if (!acceptsLoadEvents()) return
        aggregator.onDecoderInitialized(decoderName, initializationDurationMs)
        renderBuffer()
    }

    /** 宿主停止或出现致命错误时立即清理日志，保留首帧状态供返回后继续使用。 */
    fun clearNow() {
        if (released) return
        aggregator.clear()
        lastRendered = emptyList()
        mode = Mode.IDLE
        target.clearDebugLogs()
    }

    /** 页面销毁时释放控制层；后续回调全部忽略。 */
    fun release() {
        if (released) return
        clearNow()
        released = true
    }

    private fun acceptsLoadEvents(): Boolean = !released && mode == Mode.BUFFERING

    private fun renderBuffer() {
        val lines = aggregator.lines()
        if (lines.isEmpty()) {
            if (lastRendered.isNotEmpty()) target.clearDebugLogs()
            lastRendered = emptyList()
            return
        }
        showIfChanged(lines)
    }

    private fun clearBuffer() {
        aggregator.clear()
        lastRendered = emptyList()
        target.clearDebugLogs()
        mode = Mode.IDLE
    }

    private fun showIfChanged(lines: List<VodDiagnosticLine>) {
        if (lines == lastRendered) return
        lastRendered = lines
        target.showDebugLogs(lines)
    }
}
