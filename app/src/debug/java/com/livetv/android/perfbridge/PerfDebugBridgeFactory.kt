package com.livetv.android.perfbridge

import android.app.Application
import android.content.Context
import com.livetv.android.domain.perf.PerfDebugBridge

/**
 * Debug 源集桥接工厂（中立包，供 `app/src/main` 合法装配）。
 *
 * 返回带 HUD / 故障注入 / 日志导出的真实实现；main / release 源码始终只依赖
 * 中立包与 [PerfDebugBridge] 接口，不反向 import debug 实现。
 */
object PerfDebugBridgeFactory {

    fun create(context: Context): PerfDebugBridge =
        DebugPerfBridge(context.applicationContext as Application)
}
