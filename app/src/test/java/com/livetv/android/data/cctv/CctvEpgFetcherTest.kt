package com.livetv.android.data.cctv

import com.livetv.android.data.mgtv.TinyHttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [HttpCctvEpgFetcher] 与 [CctvEpgHttpClient] 的纯 JVM 测试（本地回环服务，100% 离线）。
 *
 * 覆盖五态映射：Success / HttpError / NetworkError / Timeout / ResponseTooLarge，
 * 以及 header 注入、超限归类独立、禁止明文非回环协议。
 */
class CctvEpgFetcherTest {

    private val servers = mutableListOf<TinyHttpServer>()

    @After
    fun tearDown() {
        servers.forEach { it.close() }
        servers.clear()
    }

    private fun startServer(handler: () -> Pair<Int, String>): TinyHttpServer {
        val server = TinyHttpServer { handler() }
        servers += server
        return server
    }

    @Test
    fun `maps http 200 to Success preserving body and headers`() {
        val server = startServer { 200 to """{"data":{}}""" }

        val result = HttpCctvEpgFetcher().fetch(
            url = "${server.baseUrl}/epg",
            headers = mapOf("Referer" to "https://tv.cctv.com/live/cctv1/"),
        )

        assertTrue("expected Success but was $result", result is CctvEpgFetchResult.Success)
        assertEquals("""{"data":{}}""", (result as CctvEpgFetchResult.Success).body)
        assertEquals("https://tv.cctv.com/live/cctv1/", server.lastHeaders["referer"])
    }

    @Test
    fun `maps http 4xx and 5xx to HttpError`() {
        val server = startServer { 403 to "forbidden" }
        val result = HttpCctvEpgFetcher().fetch("${server.baseUrl}/epg", headers = emptyMap())
        assertTrue(result is CctvEpgFetchResult.HttpError)
        assertEquals(403, (result as CctvEpgFetchResult.HttpError).code)

        val server500 = startServer { 500 to "boom" }
        val result500 = HttpCctvEpgFetcher().fetch("${server500.baseUrl}/epg", headers = emptyMap())
        assertTrue(result500 is CctvEpgFetchResult.HttpError)
    }

    @Test
    fun `maps oversized body to ResponseTooLarge not NetworkError`() {
        val huge = "x".repeat(1024 * 1024 + 16)
        val server = startServer { 200 to huge }

        // 显式调低上限，避免分配超大字符串拖慢测试
        val client = CctvEpgHttpClient(maxResponseBytes = 1024)
        val result = HttpCctvEpgFetcher(client).fetch("${server.baseUrl}/epg", headers = emptyMap())

        assertEquals(CctvEpgFetchResult.ResponseTooLarge, result)
    }

    @Test
    fun `rejects non loopback plain http as NetworkError`() {
        val result = HttpCctvEpgFetcher().fetch("http://example.com/epg", headers = emptyMap())
        assertTrue(result is CctvEpgFetchResult.NetworkError)
    }

    @Test
    fun `invalid url is NetworkError without throwing`() {
        val result = HttpCctvEpgFetcher().fetch("not a url", headers = emptyMap())
        assertTrue(result is CctvEpgFetchResult.NetworkError)
    }

    @Test
    fun `maps timeout to Timeout independently`() {
        // 读取超时设为极小值，服务故意 sleep 后再响应，触发 SocketTimeoutException
        val server = startServer {
            Thread.sleep(500)
            200 to "{}"
        }
        val client = CctvEpgHttpClient(connectTimeoutMs = 200, readTimeoutMs = 100)
        val result = HttpCctvEpgFetcher(client).fetch("${server.baseUrl}/epg", headers = emptyMap())

        assertEquals(CctvEpgFetchResult.Timeout, result)
    }
}
