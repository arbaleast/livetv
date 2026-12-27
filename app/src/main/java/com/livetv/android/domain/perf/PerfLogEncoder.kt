package com.livetv.android.domain.perf

import com.livetv.android.domain.logging.LogSanitizer

/**
 * 结构化日志编码器：单行空格分隔 `key=value`，与 design/playback-perf-debug.md 的字段协议一致。
 *
 * 所有 `url` 经 [LogSanitizer.sanitizeUrl]、`headers` 经 [LogSanitizer.sanitizeHeaders] 脱敏；
 * `channel` 与自愈事件只写符号名，不写自由文本。天然不携带凭据、查询串或完整原始 URL。
 */
object PerfLogEncoder {

    fun encode(
        category: String,
        event: String,
        snapshot: PerfSnapshot,
        url: String? = null,
        headers: Map<String, String> = emptyMap(),
        tsMs: Long = 0L,
    ): String {
        val m = snapshot.metrics
        val parts = mutableListOf<String>()
        parts += sanitizeToken(category)
        parts += "engine=${snapshot.engine.value}"
        parts += "trace_id=${snapshot.traceId}"
        parts += "event=${sanitizeToken(event)}"
        parts += "channel=${sanitizeChannel(snapshot.channelId)}"
        parts += "ts_ms=$tsMs"
        parts += "ttff_total_ms=${m.ttffTotalMs}"
        parts += "t_resolve_ms=${m.tResolveMs}"
        parts += "t_prepare_ms=${m.tPrepareMs}"
        parts += "rebuffer_count=${m.rebufferCount}"
        parts += "rebuffer_ms=${m.rebufferMs}"
        parts += "dropped_frames=${m.droppedFrames}"
        if (m.selfHealEvents.isNotEmpty()) {
            val joined = m.selfHealEvents.entries
                .sortedBy { it.key }
                .joinToString(",") { "${sanitizeToken(it.key)}:${it.value}" }
            parts += "self_heal_events=$joined"
        }
        if (snapshot.status != SessionStatus.ACTIVE) {
            parts += "status=${snapshot.status.name.lowercase()}"
        }
        parts += "url=${LogSanitizer.sanitizeMediaUrl(url)}"
        parts += LogSanitizer.sanitizeHeaders(headers)
        return parts.joinToString(" ")
    }

    /** 事件/自愈类型只允许符号字符，杜绝注入带 `=` 的凭据片段。 */
    private fun sanitizeToken(value: String): String =
        value.take(48).map { if (it.isLetterOrDigit() || it == '_' || it == '-') it else '_' }.joinToString("")

    /** 频道只写 id 白名单字符。 */
    private fun sanitizeChannel(id: String): String =
        id.take(64).map { if (it.isLetterOrDigit() || it == ':' || it == '_' || it == '-') it else '_' }.joinToString("")
}
