package com.livetv.android.data.update

/**
 * 下载速率的滑动窗口估算器（纯 Kotlin）。
 *
 * 以最近 [windowMs] 内的字节增量除以对应时间跨度计算速率；每 [updateIntervalMs]
 * 最多重算一次，样本跨度不足 [minSpanMs] 时沿用上一次有效值。
 */
class AppUpdateSpeedEstimator(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val minSpanMs: Long = DEFAULT_MIN_SPAN_MS,
    private val updateIntervalMs: Long = DEFAULT_UPDATE_INTERVAL_MS,
) {

    private data class Sample(
        val elapsedMs: Long,
        val downloadedBytes: Long,
    )

    private val samples = ArrayList<Sample>()
    private var lastReportedSpeedBytesPerSec: Long = 0L
    private var lastReportAtMs: Long? = null

    fun reset() {
        samples.clear()
        lastReportedSpeedBytesPerSec = 0L
        lastReportAtMs = null
    }

    fun onProgress(downloadedBytes: Long, elapsedMs: Long): Long {
        if (samples.isNotEmpty() && elapsedMs < samples.last().elapsedMs) {
            return lastReportedSpeedBytesPerSec
        }
        if (samples.isNotEmpty() && elapsedMs == samples.last().elapsedMs) {
            samples.removeAt(samples.lastIndex)
        }
        samples.add(Sample(elapsedMs, downloadedBytes.coerceAtLeast(0L)))
        while (samples.size > 1 && samples[1].elapsedMs <= elapsedMs - windowMs) {
            samples.removeAt(0)
        }

        val lastReport = lastReportAtMs
        if (lastReport == null || elapsedMs - lastReport >= updateIntervalMs) {
            val first = samples.first()
            val newest = samples.last()
            val span = newest.elapsedMs - first.elapsedMs
            lastReportedSpeedBytesPerSec = when {
                span <= 0L || span < minSpanMs -> {
                    if (lastReport == null) 0L else lastReportedSpeedBytesPerSec
                }
                else -> {
                    val deltaBytes = (newest.downloadedBytes - first.downloadedBytes).coerceAtLeast(0L)
                    deltaBytes * 1000L / span
                }
            }
            lastReportAtMs = elapsedMs
        }
        return lastReportedSpeedBytesPerSec
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 2_000L
        const val DEFAULT_MIN_SPAN_MS = 500L
        const val DEFAULT_UPDATE_INTERVAL_MS = 500L
    }
}
