package com.livetv.android.domain.perf

/**
 * 播放性能领域模型（纯 Kotlin，零 Android 框架依赖）。
 *
 * 指标口径见 docs/content/docs/design/playback-perf-debug.md：
 * 双引擎共用一套世代号与分段定义，所有耗时均为单调时钟非负毫秒。
 */

/** 播放引擎标识，对应结构化日志的 `engine` 字段。 */
enum class PerfEngine(val value: String) {
    NATIVE("native"),
    WEBVIEW("webview"),
}

/** 会话状态，对应结构化日志的 `status` 字段。 */
enum class SessionStatus {
    ACTIVE,
    COMPLETE,
    ABORTED,
}

/**
 * 自愈事件类型。key 直接作为日志中的符号名，只写类型不写自由文本，天然不携带凭据。
 */
enum class SelfHealEvent(val key: String) {
    HTTP_403("http403"),
    HTTP_429("http429"),
    REDIRECT_302("redirect302"),
    NATIVE_DOWNGRADE("nativeDowngrade"),
    AD_MUTE("adMute"),
    AD_MUTE_OVERRIDE("adMuteOverride"),
}

/** 不可变指标模型。所有耗时字段由纯函数计算，保证非负。 */
data class PerfMetrics(
    val ttffTotalMs: Long = 0L,
    val tResolveMs: Long = 0L,
    val tPrepareMs: Long = 0L,
    val rebufferCount: Int = 0,
    val rebufferMs: Long = 0L,
    val droppedFrames: Int = 0,
    val selfHealEvents: Map<String, Int> = emptyMap(),
)

/** 不可变会话快照：Debug HUD 与结构化日志的唯一数据来源。 */
data class PerfSnapshot(
    val sessionId: Int,
    val traceId: Long,
    val engine: PerfEngine,
    val channelId: String,
    val status: SessionStatus,
    val metrics: PerfMetrics,
    val firstFrameMs: Long? = null,
)

/**
 * 故障注入计划（纯 Kotlin 数据，零 Android 依赖）。
 *
 * Debug 侧菜单设置后由 main 侧在网络入口查询，仅当前会话有效，进程重启即回到 [NONE]。
 * 符号名直接作为结构化日志的 `event` 值，不携带任何自由文本。
 */
enum class PerfFaultPlan(val key: String) {
    NONE("none"),
    HTTP_403("http403"),
    HTTP_429("http429"),
    TIMEOUT("timeout"),
    EMPTY_EPG("emptyEpg"),
}
