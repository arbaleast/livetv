package com.livetv.android.data.vod

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag

internal fun readJisuzhuijuFixture(name: String): String =
    JisuzhuijuTestSupport::class.java.classLoader!!
        .getResourceAsStream("vod/jisuzhuiju/$name")!!
        .bufferedReader(Charsets.UTF_8)
        .use { it.readText() }

internal object JisuzhuijuTestSupport

internal class JisuzhuijuRecordingLogSink : LogSink {
    val lines = mutableListOf<String>()

    override fun d(tag: LogTag, msg: () -> String) {
        lines += msg()
    }

    override fun i(tag: LogTag, msg: () -> String) {
        lines += msg()
    }

    override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) {
        lines += msg()
    }

    override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) {
        lines += msg()
    }
}
