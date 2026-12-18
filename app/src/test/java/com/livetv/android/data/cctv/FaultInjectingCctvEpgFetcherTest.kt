package com.livetv.android.data.cctv

import com.livetv.android.domain.perf.PerfFaultPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CCTV EPG 抓取故障注入装饰器单测：仅空 EPG 计划短路，其余透传，纯 JVM、无 Android 依赖。
 */
class FaultInjectingCctvEpgFetcherTest {

    private val delegate = object : CctvEpgFetcher {
        var calls = 0

        override fun fetch(url: String, headers: Map<String, String>): CctvEpgFetchResult {
            calls++
            return CctvEpgFetchResult.Success("\"real\"")
        }
    }

    private fun fetcher(plan: PerfFaultPlan): CctvEpgFetcher =
        FaultInjectingCctvEpgFetcher(delegate = delegate, faultPlan = { plan })

    @Test
    fun `empty epg plan returns empty list body without calling delegate`() {
        val result = fetcher(PerfFaultPlan.EMPTY_EPG).fetch("https://x", emptyMap())
        assertTrue(result is CctvEpgFetchResult.Success)
        assertTrue((result as CctvEpgFetchResult.Success).body.contains("\"list\":[]"))
        assertEquals(0, delegate.calls)
    }

    @Test
    fun `none and http plans pass through to delegate`() {
        listOf(
            PerfFaultPlan.NONE,
            PerfFaultPlan.HTTP_403,
            PerfFaultPlan.HTTP_429,
            PerfFaultPlan.TIMEOUT,
        ).forEach { plan ->
            delegate.calls = 0
            val result = fetcher(plan).fetch("https://x", emptyMap())
            assertEquals(CctvEpgFetchResult.Success("\"real\""), result)
            assertEquals(1, delegate.calls)
        }
    }
}
