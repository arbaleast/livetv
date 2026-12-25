package com.livetv.android.domain.vod.ui

/**
 * 首帧后拖动进度条缓冲时的真实加载诊断类别（纯 Kotlin，不依赖播放器框架）。
 */
enum class VodSeekLoadKind {
    MANIFEST,
    VIDEO,
    AUDIO,
    MEDIA,
    OTHER,
}

/**
 * 首帧后缓冲的滚动诊断缓冲：
 * - 仅消费 Media3 真实加载回调的脱敏字段（任务 ID、耗时、字节数、清洗后的解码器名）；
 * - 按 loadTaskId 将「请求中」原地更新为「响应完成 / 请求失败」，避免出现重复占位行；
 * - 滚动最多 4 行，与起播诊断共用容量和文案格式口径；
 * - 恢复就绪或新会话/新尝试时清空，不跨缓冲会话残留。
 */
class VodSeekDiagnosticBuffer(
    private val maxLines: Int = VodStartupDiagnosticBuffer.DEFAULT_MAX_LINES,
) {
    private data class Entry(val loadTaskId: Long?, val line: String)

    private val buffer = ArrayDeque<Entry>(maxLines.coerceAtLeast(1))

    fun onLoadStarted(
        kind: VodSeekLoadKind,
        loadTaskId: Long = -1L,
    ): String? = append(loadTaskId, VodStartupDiagnosticFormatter.formatSeekLoadStarted(kind))

    fun onLoadCompleted(
        kind: VodSeekLoadKind,
        bytesLoaded: Long,
        loadDurationMs: Long,
        loadTaskId: Long = -1L,
    ): String? = append(
        loadTaskId,
        VodStartupDiagnosticFormatter.formatSeekLoadCompleted(kind, bytesLoaded, loadDurationMs),
    )

    fun onLoadError(
        kind: VodSeekLoadKind,
        loadDurationMs: Long,
        loadTaskId: Long = -1L,
    ): String? = append(loadTaskId, VodStartupDiagnosticFormatter.formatSeekLoadError(kind, loadDurationMs))

    fun onDecoderInitialized(decoderName: String, initializationDurationMs: Long): String =
        append(
            loadTaskId = null,
            line = VodStartupDiagnosticFormatter.format(
                VodStartupEvent.DecoderInitialized(0L, decoderName, initializationDurationMs),
            ),
        )!!

    fun clear() {
        buffer.clear()
    }

    fun lines(): List<String> = buffer.map { it.line }

    /**
     * 同一 loadTaskId 的完成/失败原地替换「请求中」行；无匹配时作为新行追加并滚动淘汰最旧行。
     */
    private fun append(loadTaskId: Long?, line: String?): String? {
        if (line == null) return null
        if (loadTaskId != null && loadTaskId >= 0L) {
            val index = buffer.indexOfFirst { it.loadTaskId == loadTaskId }
            if (index >= 0) {
                val updated = Entry(loadTaskId = loadTaskId, line = line)
                buffer[index] = updated
                return line
            }
        }
        if (buffer.size >= maxLines.coerceAtLeast(1)) {
            buffer.removeFirst()
        }
        buffer.addLast(Entry(loadTaskId = loadTaskId?.takeIf { it >= 0L }, line = line))
        return line
    }
}
