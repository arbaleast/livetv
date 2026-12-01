package com.livetv.android.logging

import android.util.Log
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag

/**
 * Release 源集日志工厂：`d`/`i` 为纯空实现，仅 `w`/`e` 转发至 `android.util.Log`。
 * 调用方必须保证传入内容已经过 `LogSanitizer` 脱敏。
 */
object AppLogSinkFactory {

    fun create(): LogSink = ReleaseLogSink
}

private object ReleaseLogSink : LogSink {

    override fun d(tag: LogTag, msg: () -> String) = Unit

    override fun i(tag: LogTag, msg: () -> String) = Unit

    override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) {
        if (throwable != null) {
            Log.w(tag.tag, msg(), throwable)
        } else {
            Log.w(tag.tag, msg())
        }
    }

    override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) {
        if (throwable != null) {
            Log.e(tag.tag, msg(), throwable)
        } else {
            Log.e(tag.tag, msg())
        }
    }
}
