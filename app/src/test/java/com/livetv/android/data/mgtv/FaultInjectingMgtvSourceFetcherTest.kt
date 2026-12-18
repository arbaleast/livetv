package com.livetv.android.data.mgtv

import com.livetv.android.domain.perf.PerfFaultPlan
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * MGTV 取流故障注入装饰器单测：四种计划各自短路/透传，纯 JVM、无 Android 依赖。
 */
class FaultInjectingMgtvSourceFetcherTest {

    private val delegate = object : MgtvSourceFetcher {
        var calls = 0

        override fun fetchSourceJson(
            cameraId: String,
            preferredDefinition: String?,
            npuk: String?,
        ): MgtvSourceFetchResult {
            calls++
            return MgtvSourceFetchResult.RawJson("\"ok\"")
        }
    }

    private fun fetcher(plan: PerfFaultPlan): MgtvSourceFetcher =
        FaultInjectingMgtvSourceFetcher(delegate = delegate, faultPlan = { plan })

    @Test
    fun `http403 plan returns injected forbidden without calling delegate`() {
        val result = fetcher(PerfFaultPlan.HTTP_403).fetchSourceJson("1", null, null)
        assertEquals(MgtvSourceFetchResult.HttpError(403, "injected"), result)
        assertEquals(0, delegate.calls)
    }

    @Test
    fun `http429 plan returns injected rate limit without calling delegate`() {
        val result = fetcher(PerfFaultPlan.HTTP_429).fetchSourceJson("1", null, null)
        assertEquals(MgtvSourceFetchResult.HttpError(429, "injected"), result)
        assertEquals(0, delegate.calls)
    }

    @Test
    fun `timeout plan returns injected network error without calling delegate`() {
        val result = fetcher(PerfFaultPlan.TIMEOUT).fetchSourceJson("1", null, null)
        assertEquals(MgtvSourceFetchResult.NetworkError("injected timeout"), result)
        assertEquals(0, delegate.calls)
    }

    @Test
    fun `none and empty epg plans pass through to delegate`() {
        listOf(PerfFaultPlan.NONE, PerfFaultPlan.EMPTY_EPG).forEach { plan ->
            delegate.calls = 0
            val result = fetcher(plan).fetchSourceJson("1", null, null)
            assertEquals(MgtvSourceFetchResult.RawJson("\"ok\""), result)
            assertEquals(1, delegate.calls)
        }
    }
}
