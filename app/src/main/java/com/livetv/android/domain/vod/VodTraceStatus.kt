package com.livetv.android.domain.vod

/** 播放诊断时间线的展示语义，避免把生命周期标记误报成失败或淘汰。 */
enum class VodTraceEventTone {
    OK,
    DROPPED,
    TIMEOUT_RETRY,
    FAILED,
    NOTE,
}

private val neutralReasons = setOf(
    "metadata_entry",
    "metadata_cache_hit",
    "metadata_ok",
    "direct_entry",
    "host_stopped",
    "session_released",
    "user_cancelled",
    "cancelled",
    "quality_skip",
    "partial_unmapped",
    "skip_line",
)

private val retryReasons = setOf(
    "signed_url_refetch",
    "rate_limited_cooldown",
    "retry_backoff",
)

private val successReasons = setOf(
    "lookup_ok",
    "winner",
    "prepared",
    "first_frame",
    "quality_written",
)

private val failedReasons = setOf(
    "metadata_failed",
    "playback_fatal",
    "playback_error",
)

private val exactReasons = neutralReasons + retryReasons + successReasons + failedReasons

fun classifyVodTraceEvent(event: VodTraceEvent): VodTraceEventTone {
    val rawReason = event.droppedReason?.trim()?.lowercase().orEmpty()
    val reason = if (rawReason.endsWith("_cache_hit") && rawReason !in exactReasons) {
        rawReason.removeSuffix("_cache_hit")
    } else {
        rawReason
    }
    val error = event.errorClass?.trim()?.lowercase().orEmpty()
    if (error == "ok" || reason in successReasons) return VodTraceEventTone.OK
    if (error == "timeout" || (event.attempt ?: 1) > 1 || reason in retryReasons) {
        return VodTraceEventTone.TIMEOUT_RETRY
    }
    if (reason in neutralReasons) return VodTraceEventTone.NOTE
    if (reason in failedReasons) return VodTraceEventTone.FAILED
    if (error.isNotEmpty() && error != "none") return VodTraceEventTone.FAILED
    if (reason.isNotEmpty()) return VodTraceEventTone.DROPPED
    return VodTraceEventTone.NOTE
}

/** 仅淘汰/失败使用 `dropped=`；生命周期、重试与成功里程碑使用 `event=`。 */
fun vodTraceReasonFieldName(event: VodTraceEvent): String =
    when (classifyVodTraceEvent(event)) {
        VodTraceEventTone.DROPPED,
        VodTraceEventTone.FAILED,
        -> "dropped"

        VodTraceEventTone.OK,
        VodTraceEventTone.TIMEOUT_RETRY,
        VodTraceEventTone.NOTE,
        -> "event"
    }
