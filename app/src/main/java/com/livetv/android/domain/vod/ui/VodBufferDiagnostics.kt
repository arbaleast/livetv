package com.livetv.android.domain.vod.ui

import java.util.EnumMap

/** 首帧后缓冲诊断的请求类型。 */
enum class VodBufferLoadKind {
    MANIFEST,
    VIDEO,
    AUDIO,
    MEDIA,
    OTHER,
}

/**
 * 首帧后缓冲的滚动诊断聚合器（纯 Kotlin，不依赖播放器框架）。
 *
 * 不再按每个 Media3 加载回调追加一行，而是输出固定结构：
 * - 请求中：按类型汇总活跃请求数；
 * - 最近完成：只保留最新一条真实加载完成信息；
 * - 最近失败或最新解码器：错误优先，否则显示解码器就绪。
 *
 * 同一 loadTaskId 的完成、失败与取消会先从活跃集合扣除；取消不生成完成行。
 * 活跃任务表有上限，异常或缺失完成回调不会导致状态无限增长。
 */
class VodBufferDiagnosticAggregator(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxTrackedTasks: Int = DEFAULT_MAX_TRACKED_TASKS,
) {
    private val activeTasks = LinkedHashMap<Long, VodBufferLoadKind>()
    private val activeCounts = EnumMap<VodBufferLoadKind, Int>(VodBufferLoadKind::class.java)
    private var lastCompleted: VodDiagnosticLine? = null
    private var lastError: VodDiagnosticLine? = null
    private var lastDecoder: VodDiagnosticLine? = null

    fun onLoadStarted(kind: VodBufferLoadKind, loadTaskId: Long = -1L) {
        if (loadTaskId >= 0L) {
            if (activeTasks.containsKey(loadTaskId)) return
            val limit = maxTrackedTasks.coerceAtLeast(1)
            if (activeTasks.size >= limit) {
                val oldest = activeTasks.entries.iterator().next()
                activeTasks.remove(oldest.key)
                decrement(oldest.value)
            }
            activeTasks[loadTaskId] = kind
        }
        increment(kind)
    }

    fun onLoadCompleted(
        kind: VodBufferLoadKind,
        bytesLoaded: Long,
        loadDurationMs: Long,
        loadTaskId: Long = -1L,
    ) {
        removeActive(kind, loadTaskId)
        lastCompleted = VodDiagnosticLine(
            text = VodStartupDiagnosticFormatter.formatBufferCompleted(
                kind = kind,
                bytesLoaded = bytesLoaded,
                loadDurationMs = loadDurationMs,
            ),
            tone = VodDiagnosticTone.SUCCESS,
        )
    }

    fun onLoadCanceled(kind: VodBufferLoadKind, loadTaskId: Long = -1L) {
        removeActive(kind, loadTaskId)
    }

    fun onLoadError(
        kind: VodBufferLoadKind,
        loadDurationMs: Long,
        loadTaskId: Long = -1L,
    ) {
        removeActive(kind, loadTaskId)
        lastError = VodDiagnosticLine(
            text = VodStartupDiagnosticFormatter.formatBufferError(kind, loadDurationMs),
            tone = VodDiagnosticTone.ERROR,
        )
    }

    fun onDecoderInitialized(decoderName: String, initializationDurationMs: Long) {
        lastDecoder = VodDiagnosticLine(
            text = VodStartupDiagnosticFormatter.formatBufferDecoder(
                decoderName = decoderName,
                initializationDurationMs = initializationDurationMs,
            ),
            tone = VodDiagnosticTone.SUCCESS,
        )
    }

    fun clear() {
        activeTasks.clear()
        activeCounts.clear()
        lastCompleted = null
        lastError = null
        lastDecoder = null
    }

    fun lines(): List<VodDiagnosticLine> {
        val limit = maxLines.coerceAtLeast(0)
        if (limit == 0) return emptyList()
        val out = ArrayList<VodDiagnosticLine>(limit)
        if (activeCounts.isNotEmpty()) {
            out += VodDiagnosticLine(
                text = VodStartupDiagnosticFormatter.formatBufferActive(activeCounts),
                tone = VodDiagnosticTone.NORMAL,
            )
        }
        if (out.size < limit) lastCompleted?.let(out::add)
        if (out.size < limit) (lastError ?: lastDecoder)?.let(out::add)
        return out.take(limit)
    }

    private fun removeActive(kind: VodBufferLoadKind, loadTaskId: Long) {
        if (loadTaskId >= 0L) {
            val tracked = activeTasks.remove(loadTaskId)
            if (tracked != null) {
                decrement(tracked)
            }
            return
        }
        decrement(kind)
    }

    private fun increment(kind: VodBufferLoadKind) {
        activeCounts[kind] = (activeCounts[kind] ?: 0) + 1
    }

    private fun decrement(kind: VodBufferLoadKind) {
        val current = activeCounts[kind] ?: return
        if (current <= 1) {
            activeCounts.remove(kind)
        } else {
            activeCounts[kind] = current - 1
        }
    }

    companion object {
        const val DEFAULT_MAX_LINES: Int = 3
        const val DEFAULT_MAX_TRACKED_TASKS: Int = 16
    }
}
