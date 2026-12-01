package com.livetv.android.domain.logging

/**
 * 分模块结构化日志端口（纯 Kotlin，零 Android 框架依赖）。
 *
 * 使用 `msg: () -> String` 延迟求值，在关闭对应模块或 Release 空实现时避免无谓字符串拼接。
 */
interface LogSink {
    fun d(tag: LogTag, msg: () -> String)
    fun i(tag: LogTag, msg: () -> String)
    fun w(tag: LogTag, throwable: Throwable? = null, msg: () -> String)
    fun e(tag: LogTag, throwable: Throwable? = null, msg: () -> String)
}

/**
 * 默认空实现：供纯 Kotlin 模块可选构造参数兜底及 Release 无感降级使用。
 */
object NoOpLogSink : LogSink {
    override fun d(tag: LogTag, msg: () -> String) = Unit
    override fun i(tag: LogTag, msg: () -> String) = Unit
    override fun w(tag: LogTag, throwable: Throwable?, msg: () -> String) = Unit
    override fun e(tag: LogTag, throwable: Throwable?, msg: () -> String) = Unit
}
