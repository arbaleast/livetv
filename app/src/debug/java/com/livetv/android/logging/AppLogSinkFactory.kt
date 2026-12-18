package com.livetv.android.logging

import android.util.Log
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Debug 源集日志工厂：提供支持按 [LogTag] 动态裁剪的 [LogcatLogSink]。
 */
object AppLogSinkFactory {

    val logcatSink: LogcatLogSink = LogcatLogSink()

    fun create(): LogSink = logcatSink
}

/**
 * Debug 专用 Logcat 输出实现：默认开启全部 [LogTag]，可通过 [enabledTags] 运行期动态裁剪。
 */
class LogcatLogSink(
    initialEnabledTags: Set<LogTag> = LogTag.entries.toSet(),
    private val maxRecentLines: Int = 200,
) : LogSink {

    val enabledTags: MutableSet<LogTag> = CopyOnWriteArraySet(initialEnabledTags)

    /** 最近若干条已输出日志行的环形缓冲，仅存内存，供 Debug 侧显式导出。 */
    private val recentLines = ArrayDeque<String>()

    /** 返回最近日志行（旧→新），上限 [maxRecentLines]，不落盘。 */
    @Synchronized
    fun recentLogLines(): List<String> = recentLines.toList()

    /** 求值一次消息并写入环形缓冲，返回同一行供 Logcat 输出。 */
    private fun record(msg: () -> String): String {
        val line = msg()
        if (maxRecentLines > 0) {
            while (recentLines.size >= maxRecentLines) recentLines.removeFirst()
            recentLines.addLast(line)
        }
        return line
    }

    override fun d(tag: LogTag, msg: () -> String) {
        if (tag in enabledTags) {
            Log.d(tag.tag, record(msg))
        }
    }

    override fun i(tag: LogTag, msg: () -> String) {
        if (tag in enabledTags) {
            Log.i(tag.tag, record(msg))
        }
    }

    override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) {
        if (tag in enabledTags) {
            if (throwable != null) {
                Log.w(tag.tag, record(msg), throwable)
            } else {
                Log.w(tag.tag, record(msg))
            }
        }
    }

    override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) {
        if (tag in enabledTags) {
            if (throwable != null) {
                Log.e(tag.tag, record(msg), throwable)
            } else {
                Log.e(tag.tag, record(msg))
            }
        }
    }
}
