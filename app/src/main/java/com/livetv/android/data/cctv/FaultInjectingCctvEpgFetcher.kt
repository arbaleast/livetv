package com.livetv.android.data.cctv

import com.livetv.android.domain.perf.PerfFaultPlan

/**
 * CCTV EPG 抓取的故障注入装饰器（纯 Kotlin，零 Android 框架依赖）。
 *
 * 只在 Debug 包的 [faultPlan] 返回 [PerfFaultPlan.EMPTY_EPG] 时短路返回一份空 EPG
 * 响应体，用于验证「空 EPG」隐藏与兜底分支；其余计划与 Release 包（`NONE`）完全透传。
 *
 * main 侧只依赖领域接口 [PerfFaultPlan]，不 import `app/src/debug`。
 */
class FaultInjectingCctvEpgFetcher(
    private val delegate: CctvEpgFetcher,
    private val faultPlan: () -> PerfFaultPlan = { PerfFaultPlan.NONE },
) : CctvEpgFetcher {

    override fun fetch(url: String, headers: Map<String, String>): CctvEpgFetchResult =
        if (faultPlan() == PerfFaultPlan.EMPTY_EPG) {
            CctvEpgFetchResult.Success(EMPTY_EPG_JSON)
        } else {
            delegate.fetch(url, headers)
        }

    private companion object {
        /** 结构合法但无任何节目：顶层 code=0 且列表为空，触发上层「空 EPG」分支。 */
        const val EMPTY_EPG_JSON = "{\"code\":0,\"data\":{\"list\":[]}}"
    }
}
