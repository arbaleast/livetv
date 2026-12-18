package com.livetv.android.data.mgtv

import com.livetv.android.domain.perf.PerfFaultPlan

/**
 * MGTV 取流的故障注入装饰器（纯 Kotlin，零 Android 框架依赖）。
 *
 * 只在 Debug 包的 [faultPlan] 返回非 [PerfFaultPlan.NONE] 时短路返回伪造失败，
 * 用于验证 `MgtvStreamResolver` 的 403 / 429 / 超时自愈分支；Release 包桥接恒为
 * `NONE`，本装饰器完全透传，零行为变化。
 *
 * main 侧只依赖领域接口 [PerfFaultPlan]，不 import `app/src/debug`。
 */
class FaultInjectingMgtvSourceFetcher(
    private val delegate: MgtvSourceFetcher,
    private val faultPlan: () -> PerfFaultPlan = { PerfFaultPlan.NONE },
) : MgtvSourceFetcher {

    override fun fetchSourceJson(
        cameraId: String,
        preferredDefinition: String?,
        npuk: String?,
    ): MgtvSourceFetchResult = when (faultPlan()) {
        PerfFaultPlan.HTTP_403 -> MgtvSourceFetchResult.HttpError(403, "injected")
        PerfFaultPlan.HTTP_429 -> MgtvSourceFetchResult.HttpError(429, "injected")
        PerfFaultPlan.TIMEOUT -> MgtvSourceFetchResult.NetworkError("injected timeout")
        PerfFaultPlan.NONE, PerfFaultPlan.EMPTY_EPG -> delegate.fetchSourceJson(
            cameraId,
            preferredDefinition,
            npuk,
        )
    }
}
