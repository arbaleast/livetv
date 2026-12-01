package com.livetv.android.logging

import android.util.Log
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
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
) : LogSink {

    val enabledTags: MutableSet<LogTag> = CopyOnWriteArraySet(initialEnabledTags)

    override fun d(tag: LogTag, msg: () -> String) {
        if (tag in enabledTags) {
            Log.d(tag.tag, msg())
        }
    }

    override fun i(tag: LogTag, msg: () -> String) {
        if (tag in enabledTags) {
            Log.i(tag.tag, msg())
        }
    }

    override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) {
        if (tag in enabledTags) {
            if (throwable != null) {
                Log.w(tag.tag, msg(), throwable)
            } else {
                Log.w(tag.tag, msg())
            }
        }
    }

    override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) {
        if (tag in enabledTags) {
            if (throwable != null) {
                Log.e(tag.tag, msg(), throwable)
            } else {
                Log.e(tag.tag, msg())
            }
        }
    }
}
