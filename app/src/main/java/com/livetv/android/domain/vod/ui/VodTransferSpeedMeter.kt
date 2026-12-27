package com.livetv.android.domain.vod.ui

import java.util.Locale

/**
 * 轻量实时网速采集器（纯 Kotlin，无 Android 依赖，固定环形槽零分配）。
 *
 * 仅挂载在点播上游 HTTP `DataSource` 的 `TransferListener.onBytesTransferred` 上，
 * 不统计 `SimpleCache` 本地磁盘读取字节。
 */
class VodTransferSpeedMeter(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val timestamps = LongArray(RING_CAPACITY)
    private val byteCounts = IntArray(RING_CAPACITY)
    private var writeIndex: Int = 0
    private var count: Int = 0

    @Synchronized
    fun onBytesTransferred(bytes: Int) {
        if (bytes <= 0) return
        val now = clockMs()
        timestamps[writeIndex] = now
        byteCounts[writeIndex] = bytes
        writeIndex = (writeIndex + 1) % RING_CAPACITY
        if (count < RING_CAPACITY) count += 1
    }

    @Synchronized
    fun bytesPerSecond(): Long {
        if (count == 0 || windowMs <= 0L) return 0L
        val now = clockMs()
        val cutoff = now - windowMs
        var totalBytes = 0L
        var oldestInWindow = now
        for (i in 0 until count) {
            val idx = (writeIndex - 1 - i + RING_CAPACITY) % RING_CAPACITY
            val ts = timestamps[idx]
            if (ts < cutoff) break
            totalBytes += byteCounts[idx]
            if (ts < oldestInWindow) oldestInWindow = ts
        }
        if (totalBytes <= 0L) return 0L
        val spanMs = (now - oldestInWindow).coerceIn(MIN_SPAN_MS, windowMs)
        return (totalBytes * 1_000L) / spanMs
    }

    @Synchronized
    fun reset() {
        writeIndex = 0
        count = 0
    }

    companion object {
        const val DEFAULT_WINDOW_MS: Long = 1_500L
        private const val MIN_SPAN_MS: Long = 250L
        private const val RING_CAPACITY: Int = 64

        fun formatSpeed(bytesPerSec: Long): String {
            val safe = bytesPerSec.coerceAtLeast(0L)
            return when {
                safe == 0L -> "0 B/s"
                safe < 1_024L -> "$safe B/s"
                safe < 1_024L * 1_024L -> "${safe / 1_024L} KB/s"
                else -> String.format(Locale.US, "%.1f MB/s", safe / (1_024.0 * 1_024.0))
            }
        }

        fun formatSeekTarget(positionMs: Long): String {
            val totalSec = (positionMs.coerceAtLeast(0L)) / 1_000L
            val hours = totalSec / 3_600L
            val minutes = (totalSec % 3_600L) / 60L
            val seconds = totalSec % 60L
            return if (hours > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.US, "%02d:%02d", minutes, seconds)
            }
        }

        fun formatBufferingLine(
            isSeeking: Boolean,
            targetPositionMs: Long?,
            speedBytesPerSec: Long,
        ): String {
            if (isSeeking && targetPositionMs != null && targetPositionMs >= 0L) {
                val timeStr = formatSeekTarget(targetPositionMs)
                val isLong = targetPositionMs >= 3_600_000L
                return if (speedBytesPerSec > 0L) {
                    val speedStr = formatSpeed(speedBytesPerSec)
                    if (isLong) {
                        "跳转 $timeStr · ${speedStr.replace(" ", "")}"
                    } else {
                        "正在跳转 $timeStr · $speedStr"
                    }
                } else {
                    "正在跳转 $timeStr…"
                }
            }
            if (isSeeking) {
                return if (speedBytesPerSec > 0L) {
                    "正在定位 · ${formatSpeed(speedBytesPerSec)}"
                } else {
                    VodStartupDiagnosticFormatter.USER_SEEK_BUFFERING_TEXT
                }
            }
            return if (speedBytesPerSec > 0L) {
                "正在缓冲 · ${formatSpeed(speedBytesPerSec)}"
            } else {
                VodStartupDiagnosticFormatter.USER_BUFFERING_TEXT
            }
        }
    }
}
