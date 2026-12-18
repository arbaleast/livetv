package com.livetv.android.perfbridge

import android.app.Activity
import android.app.Application
import android.os.Bundle
import com.livetv.android.domain.perf.PerfDebugBridge
import com.livetv.android.domain.perf.PerfFaultPlan
import com.livetv.android.domain.perf.PerfSnapshot
import com.livetv.android.logging.AppLogSinkFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Debug 源集真实桥接实现：把 HUD、强制 WebView、故障注入与日志导出集中在一处。
 *
 * - 所有状态均为进程内原子变量，冷启动默认关闭且不持久化，避免调试态带入下一轮；
 * - 通过 [Application.ActivityLifecycleCallbacks] 在前台 Activity 上挂/摘 HUD，main 侧零感知；
 * - 强制 WebView 与故障计划由 main 侧在网络/切台入口消费，单次生效。
 *
 * 仅存在于 `app/src/debug`，Release 包由同接口的 NoOp 实现替代。
 */
internal class DebugPerfBridge(
    application: Application,
) : PerfDebugBridge {

    private val hud = PerfDebugHud()
    private val hudEnabled = AtomicBoolean(false)
    private val forceWebView = AtomicBoolean(false)
    private val faultPlan = AtomicReference(PerfFaultPlan.NONE)

    init {
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

            override fun onActivityStarted(activity: Activity) = Unit

            override fun onActivityResumed(activity: Activity) {
                hud.attach(activity, hudEnabled.get())
            }

            override fun onActivityPaused(activity: Activity) {
                hud.detach()
            }

            override fun onActivityStopped(activity: Activity) = Unit

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

            override fun onActivityDestroyed(activity: Activity) {
                hud.detach()
            }
        })
    }

    override fun onPerfSnapshot(snapshot: PerfSnapshot) {
        if (hudEnabled.get()) hud.update(snapshot)
    }

    override fun isHudEnabled(): Boolean = hudEnabled.get()

    override fun setHudEnabled(enabled: Boolean) {
        hudEnabled.set(enabled)
        if (enabled) {
            hud.show()
        } else {
            hud.hide()
        }
    }

    override fun requestForceWebView() {
        forceWebView.set(true)
    }

    override fun consumeForceWebView(): Boolean = forceWebView.getAndSet(false)

    override fun faultPlan(): PerfFaultPlan = faultPlan.get()

    override fun setFaultPlan(plan: PerfFaultPlan) {
        faultPlan.set(plan)
    }

    override fun recentLogLines(): List<String> = AppLogSinkFactory.logcatSink.recentLogLines()
}
