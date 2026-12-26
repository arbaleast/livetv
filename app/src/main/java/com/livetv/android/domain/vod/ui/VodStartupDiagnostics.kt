package com.livetv.android.domain.vod.ui

import java.util.Locale

/** 媒体轨道类型归一（纯 Kotlin，不依赖播放器框架）。 */
enum class VodMediaTrackKind {
    VIDEO,
    AUDIO,
    UNKNOWN,
}

/**
 * VOD 真实起播诊断事件流（强类型白名单，结构上禁止传入 URL / Token / Cookie / 请求头）。
 */
sealed interface VodStartupEvent {
    val generation: Long

    /** 是否开启一次新的起播尝试（保留历史行，仅解除首帧锁定与单次尝试去重）。 */
    val beginsNewAttempt: Boolean
        get() = false

    data class LookupStarted(
        override val generation: Long,
        val sites: List<String>,
    ) : VodStartupEvent

    data class SiteLookupCompleted(
        override val generation: Long,
        val siteLabel: String,
        val matched: Boolean,
        val elapsedMs: Long,
    ) : VodStartupEvent

    data class CandidateFound(
        override val generation: Long,
        val siteLabel: String,
        val sourceLabel: String,
        val elapsedMs: Long,
        val candidateCacheHit: Boolean,
    ) : VodStartupEvent

    data class FailoverTriggered(
        override val generation: Long,
        val reasonCode: String,
        val nextSourceLabel: String?,
    ) : VodStartupEvent {
        override val beginsNewAttempt: Boolean
            get() = true
    }

    data class DirectParseStarted(
        override val generation: Long,
        val episodeNumber: Int,
    ) : VodStartupEvent

    data class LineConnecting(
        override val generation: Long,
        val lineLabel: String,
    ) : VodStartupEvent

    data class RetryScheduled(
        override val generation: Long,
        val delayMs: Long,
        val attempt: Int,
    ) : VodStartupEvent {
        override val beginsNewAttempt: Boolean
            get() = true
    }

    data class MediaResolveCompleted(
        override val generation: Long,
        val elapsedMs: Long,
        val sessionCacheHit: Boolean,
    ) : VodStartupEvent

    data class HlsManifestLoaded(
        override val generation: Long,
        val loadDurationMs: Long,
    ) : VodStartupEvent

    data class MediaDataLoaded(
        override val generation: Long,
        val trackKind: VodMediaTrackKind,
        val bytesLoaded: Long,
        val loadDurationMs: Long,
    ) : VodStartupEvent

    data class DecoderInitialized(
        override val generation: Long,
        val decoderName: String,
        val initializationDurationMs: Long,
    ) : VodStartupEvent

    data class FirstFrameRendered(
        override val generation: Long,
    ) : VodStartupEvent
}

/** 起播诊断文案格式化器（纵深脱敏：拒绝任何 URL/Token 形态进入 UI）。 */
object VodStartupDiagnosticFormatter {

    fun format(event: VodStartupEvent): String = when (event) {
        is VodStartupEvent.LookupStarted ->
            "正在并发检索播放源 (${event.sites.size.coerceAtLeast(1)} 站)"

        is VodStartupEvent.SiteLookupCompleted -> {
            val label = sanitizeLabel(event.siteLabel, fallback = "来源")
            val state = if (event.matched) "已匹配" else "无匹配"
            "$label：$state (${event.elapsedMs.coerceAtLeast(0L)}ms)"
        }

        is VodStartupEvent.CandidateFound -> {
            val source = sanitizeLabel(event.sourceLabel, fallback = "自动线路")
            val suffix = if (event.candidateCacheHit) " · 候选缓存" else ""
            "已找到候选：$source (${event.elapsedMs.coerceAtLeast(0L)}ms)$suffix"
        }

        is VodStartupEvent.DirectParseStarted ->
            "正在解析第 ${event.episodeNumber.coerceAtLeast(1)} 集"

        is VodStartupEvent.LineConnecting -> {
            val line = sanitizeLabel(event.lineLabel, fallback = "自动线路")
            "正在连接线路：$line"
        }

        is VodStartupEvent.FailoverTriggered -> {
            val code = sanitizeLabel(event.reasonCode, fallback = "RETRY")
            val next = event.nextSourceLabel?.let { sanitizeLabel(it, fallback = "") }
                ?.takeIf { it.isNotEmpty() }
            if (next != null) "切换备用源 ($code) → $next" else "切换备用源 ($code)"
        }

        is VodStartupEvent.RetryScheduled ->
            "服务端暂时异常，${event.delayMs.coerceAtLeast(0L)}ms 后重试 " +
                "(第 ${event.attempt.coerceAtLeast(1)} 次)"

        is VodStartupEvent.MediaResolveCompleted -> {
            val suffix = if (event.sessionCacheHit) " · 解析缓存命中" else ""
            "媒体地址解析成功 (${event.elapsedMs.coerceAtLeast(0L)}ms)$suffix"
        }

        is VodStartupEvent.HlsManifestLoaded ->
            "HLS 清单响应完成 (${event.loadDurationMs.coerceAtLeast(0L)}ms)"

        is VodStartupEvent.MediaDataLoaded -> {
            val prefix = when (event.trackKind) {
                VodMediaTrackKind.VIDEO -> "首个视频媒体数据加载完成"
                VodMediaTrackKind.AUDIO -> "首个音频媒体数据加载完成"
                VodMediaTrackKind.UNKNOWN -> "首个媒体数据加载完成"
            }
            val size = formatBytes(event.bytesLoaded)
            "$prefix ($size, ${event.loadDurationMs.coerceAtLeast(0L)}ms)"
        }

        is VodStartupEvent.DecoderInitialized -> {
            val decoder = sanitizeLabel(event.decoderName, fallback = "media3")
            "解码器就绪：$decoder (${event.initializationDurationMs.coerceAtLeast(0L)}ms)"
        }

        is VodStartupEvent.FirstFrameRendered -> "首帧渲染完成"
    }

    /** 首帧后缓冲的活跃请求按类型聚合，只输出计数。 */
    fun formatBufferActive(counts: Map<VodBufferLoadKind, Int>): String {
        val order = listOf(
            VodBufferLoadKind.MANIFEST,
            VodBufferLoadKind.VIDEO,
            VodBufferLoadKind.AUDIO,
            VodBufferLoadKind.MEDIA,
            VodBufferLoadKind.OTHER,
        )
        val parts = order.mapNotNull { kind ->
            val count = counts[kind] ?: 0
            if (count <= 0) null else "${bufferKindShortLabel(kind)} $count"
        }
        return "请求中：${parts.joinToString(" · ")}"
    }

    /** 首帧后缓冲的最近完成文案，只输出真实字节数与耗时。 */
    fun formatBufferCompleted(
        kind: VodBufferLoadKind,
        bytesLoaded: Long,
        loadDurationMs: Long,
    ): String {
        val duration = loadDurationMs.coerceAtLeast(0L)
        val size = formatBytes(bytesLoaded)
        return when (kind) {
            VodBufferLoadKind.MANIFEST -> "最近完成：HLS 清单 (${duration}ms)"
            VodBufferLoadKind.VIDEO -> "最近完成：视频分片 ($size, ${duration}ms)"
            VodBufferLoadKind.AUDIO -> "最近完成：音频分片 ($size, ${duration}ms)"
            VodBufferLoadKind.MEDIA -> "最近完成：媒体数据 ($size, ${duration}ms)"
            VodBufferLoadKind.OTHER -> "最近完成：其他请求 ($size, ${duration}ms)"
        }
    }

    /** 首帧后缓冲的最近失败文案，不输出错误堆栈或请求地址。 */
    fun formatBufferError(kind: VodBufferLoadKind, loadDurationMs: Long): String =
        "最近失败：${bufferKindFullLabel(kind)} (${loadDurationMs.coerceAtLeast(0L)}ms)"

    /** 首帧后缓冲的最新解码器文案，结构上拒绝 URL 形态。 */
    fun formatBufferDecoder(decoderName: String, initializationDurationMs: Long): String {
        val decoder = sanitizeLabel(decoderName, fallback = "media3")
        return "解码器就绪：$decoder (${initializationDurationMs.coerceAtLeast(0L)}ms)"
    }

    private fun bufferKindShortLabel(kind: VodBufferLoadKind): String = when (kind) {
        VodBufferLoadKind.MANIFEST -> "清单"
        VodBufferLoadKind.VIDEO -> "视频"
        VodBufferLoadKind.AUDIO -> "音频"
        VodBufferLoadKind.MEDIA -> "媒体"
        VodBufferLoadKind.OTHER -> "其他"
    }

    private fun bufferKindFullLabel(kind: VodBufferLoadKind): String = when (kind) {
        VodBufferLoadKind.MANIFEST -> "HLS 清单"
        VodBufferLoadKind.VIDEO -> "视频分片"
        VodBufferLoadKind.AUDIO -> "音频分片"
        VodBufferLoadKind.MEDIA -> "媒体数据"
        VodBufferLoadKind.OTHER -> "其他请求"
    }

    internal fun sanitizeLabel(raw: String, fallback: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return fallback
        val lower = trimmed.lowercase(Locale.US)
        if (lower.contains("://") ||
            lower.contains('?') ||
            lower.contains('&') ||
            lower.contains("token=") ||
            lower.contains("cookie") ||
            lower.contains("authorization")
        ) {
            return fallback
        }
        return trimmed.take(40)
    }

    internal fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.2fMB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.0fKB", safe / 1024.0)
            else -> "${safe}B"
        }
    }
}

/**
 * 4 行滚动起播诊断缓冲：
 * - 严格按 generation 过滤，旧世代事件直接丢弃；
 * - 新播放请求调用 [startSession] 时清空；
 * - 同请求内的切源与重解析不清空历史记录，保留前序失败原因；
 * - 收到 [VodStartupEvent.FirstFrameRendered] 后锁定不再追加后续启动日志。
 */
class VodStartupDiagnosticBuffer(
    private val maxLines: Int = DEFAULT_MAX_LINES,
) {
    private val buffer = ArrayDeque<String>(maxLines.coerceAtLeast(1))

    var activeGeneration: Long = 0L
        private set

    var firstFrameLocked: Boolean = false
        private set

    private var manifestRecorded: Boolean = false
    private var mediaResolveRecordedForAttempt: Boolean = false

    fun startSession(newGeneration: Long) {
        activeGeneration = newGeneration
        firstFrameLocked = false
        resetAttemptDedupe()
        buffer.clear()
    }

    /** 首帧后的显式重试/换线：保留历史行，仅解除首帧锁定并重置单次尝试去重。 */
    fun beginAttempt() {
        firstFrameLocked = false
        resetAttemptDedupe()
    }

    fun append(event: VodStartupEvent): Boolean {
        if (event.generation != activeGeneration || firstFrameLocked) return false
        if (event.beginsNewAttempt) resetAttemptDedupe()
        if (event is VodStartupEvent.MediaResolveCompleted) {
            if (mediaResolveRecordedForAttempt) return false
            mediaResolveRecordedForAttempt = true
        }
        if (event is VodStartupEvent.HlsManifestLoaded) {
            if (manifestRecorded) return false
            manifestRecorded = true
        }
        val line = VodStartupDiagnosticFormatter.format(event)
        if (buffer.size >= maxLines.coerceAtLeast(1)) {
            buffer.removeFirst()
        }
        buffer.addLast(line)
        if (event is VodStartupEvent.FirstFrameRendered) {
            firstFrameLocked = true
        }
        return true
    }

    private fun resetAttemptDedupe() {
        manifestRecorded = false
        mediaResolveRecordedForAttempt = false
    }

    fun lines(): List<String> = buffer.toList()

    fun renderText(): String = buffer.joinToString("\n")

    companion object {
        const val DEFAULT_MAX_LINES: Int = 4
    }
}
