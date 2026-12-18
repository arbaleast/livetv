package com.livetv.android.domain.perf

/**
 * Debug 能力桥接端口（纯 Kotlin，零 Android 框架依赖）。
 *
 * `app/src/main` 只依赖本接口与 [PerfSnapshot]；真实 HUD / 故障注入只存在于
 * `app/src/debug`，Release 与阶段一的 Debug 均用 NoOp 实现。接口方法都带默认空实现，
 * 使 NoOp 侧无需样板代码，且阶段二扩展方法时旧实现自动兼容。
 */
interface PerfDebugBridge {

    /** 会话快照推进：Debug 阶段二据此刷新 HUD；NoOp 为空实现。 */
    fun onPerfSnapshot(snapshot: PerfSnapshot) = Unit

    /** 实时性能浮窗开关：Debug 侧可切换，冷启动默认关闭且不持久化。 */
    fun isHudEnabled(): Boolean = false

    /** 切换实时性能浮窗。 */
    fun setHudEnabled(enabled: Boolean) = Unit

    /** 请求下一次切台强制走 WebView 兜底，单次生效。 */
    fun requestForceWebView() = Unit

    /** 消费一次「强制 WebView」请求，返回 true 表示本次切台应走兜底。 */
    fun consumeForceWebView(): Boolean = false

    /** 当前故障注入计划；默认无注入。 */
    fun faultPlan(): PerfFaultPlan = PerfFaultPlan.NONE

    /** 设置当前故障注入计划，仅当前会话有效。 */
    fun setFaultPlan(plan: PerfFaultPlan) = Unit

    /** 最近若干条结构化日志，供 Debug 侧显式导出；默认空。 */
    fun recentLogLines(): List<String> = emptyList()
}

/**
 * 无操作桥接：main 侧采集器与 Release 包的默认实现。
 *
 * 所有能力均为接口默认空实现，保持 Release 包零调试残留。
 */
object NoOpPerfDebugBridge : PerfDebugBridge
