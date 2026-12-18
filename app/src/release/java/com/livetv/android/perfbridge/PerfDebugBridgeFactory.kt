package com.livetv.android.perfbridge

import android.content.Context
import com.livetv.android.domain.perf.PerfDebugBridge
import com.livetv.android.domain.perf.PerfSnapshot

/**
 * Release 源集桥接工厂：返回纯 NoOp，无浮窗、无故障注入、无反射，Release 包零调试残留。
 */
object PerfDebugBridgeFactory {

    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context): PerfDebugBridge = NoOpPerfDebugBridge
}

private object NoOpPerfDebugBridge : PerfDebugBridge {
    override fun onPerfSnapshot(snapshot: PerfSnapshot) = Unit
}
