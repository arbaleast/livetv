package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** xingfan 控制面迁入 PinnedHttp1ControlClient 后的统一网络语义回归。 */
class XingfanPinnedHttpFetcherTest {

    private fun fetcher(server: FakePinnedServer): XingfanPinnedHttpFetcher =
        XingfanPinnedHttpFetcher(
            client = PinnedHttp1ControlClient(server, clockMs = { 0L }),
        )

    @Test
    fun `same-host redirect and gzip response are decoded through pinned client`() {
        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(
                statusLine = "302 Found",
                headers = listOf("Location" to "/dianshiju/index-2.html"),
            ),
        )
        server.enqueueRaw(
            httpBytes(
                headers = listOf(
                    "Content-Encoding" to "gzip",
                    "Content-Type" to "text/html; charset=utf-8",
                ),
                body = gzip("目录页"),
            ),
        )

        val result = fetcher(server).get("https://www.xingfan.cc/dianshiju/")

        assertEquals(200, result.status)
        assertEquals("目录页", result.body)
        assertEquals(2, server.openCalls)
        assertEquals(
            listOf("www.xingfan.cc" to 443, "www.xingfan.cc" to 443),
            server.hosts,
        )
        assertEquals(2, server.closes)
    }

    @Test
    fun `gbk body uses response charset instead of assuming utf8`() {
        val server = FakePinnedServer()
        val gbk = Charset.forName("GBK")
        server.enqueueRaw(
            httpBytes(
                headers = listOf("Content-Type" to "text/html; charset=gbk"),
                body = "中文目录".toByteArray(gbk),
            ),
        )

        val result = fetcher(server).get("https://www.xingfan.cc/dianshiju/")

        assertEquals("中文目录", result.body)
    }

    @Test
    fun `deflate response is accepted through unified control client`() {
        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(
                headers = listOf("Content-Encoding" to "deflate"),
                body = deflate("压缩目录"),
            ),
        )

        val result = fetcher(server).get("https://www.xingfan.cc/dianshiju/")

        assertEquals(200, result.status)
        assertEquals("压缩目录", result.body)
    }

    @Test
    fun `off-list host redirect is rejected without a second connection`() {
        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(
                statusLine = "302 Found",
                headers = listOf("Location" to "https://evil.example.test/steal"),
            ),
        )

        assertThrows(XingfanControlRejectedException::class.java) {
            fetcher(server).get("https://www.xingfan.cc/dianshiju/")
        }
        assertEquals(1, server.openCalls)
        assertEquals(1, server.closes)
    }

    @Test
    fun `404 is returned as failure without transient GET retry`() {
        val server = FakePinnedServer()
        server.enqueueRaw(
            httpBytes(statusLine = "404 Not Found", body = ByteArray(0)),
        )
        val client = PinnedHttp1ControlClient(
            opener = server,
            clockMs = { 0L },
            maxTransientRetries = 1,
        )

        val result = XingfanPinnedHttpFetcher(client).get(
            "https://www.xingfan.cc/xijupian/gongfu2026/1-1.html",
        )

        assertEquals(404, result.status)
        assertEquals("", result.body)
        assertEquals(1, server.openCalls)
    }

    @Test
    fun `timeout rotates to a fresh attempt once and succeeds`() {
        val server = FakePinnedServer()
        server.enqueueError(VodSiteError.Timeout(VodRequestStage.PLAYBACK_PAGE))
        server.enqueueRaw(
            httpBytes(
                headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                body = "ok".toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val client = PinnedHttp1ControlClient(
            opener = server,
            clockMs = { 0L },
            maxTransientRetries = 1,
        )

        val result = XingfanPinnedHttpFetcher(client).get(
            "https://www.xingfan.cc/xijupian/gongfu2026/1-1.html",
        )

        assertEquals(200, result.status)
        assertEquals("ok", result.body)
        assertEquals(2, server.openCalls)
    }
}
