package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodPreparationToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Fix 3 回归单测：验证 PinnedManifestPrefetchClient 满足全部 5 条安全与资源硬约束。 */
class PinnedManifestPrefetcherTest {

    @Test
    fun `rejects non-https and private or loopback urls without opening connection`() {
        val openCount = AtomicInteger(0)
        val client = PinnedManifestPrefetchClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                openCount.incrementAndGet()
                error("should not open")
            },
        )
        val token = VodPreparationToken()

        assertNull(client.prefetch("http://cdn.example.com/live.m3u8", token))
        assertNull(client.prefetch("https://127.0.0.1/live.m3u8", token))
        assertNull(client.prefetch("https://192.168.1.10/live.m3u8", token))
        assertEquals(0, openCount.get())
    }

    @Test
    fun `strips site headers when redirecting across allowedHeaderHosts`() {
        val recordedRequests = ArrayList<String>()
        val client = PinnedManifestPrefetchClient(
            opener = PinnedControlConnectionOpener { host, _, _ ->
                val out = ByteArrayOutputStream()
                val rawResponse = if (host == "origin.example.com") {
                    "HTTP/1.1 302 Found\r\nLocation: https://cdn.other.com/play.m3u8\r\nContent-Length: 0\r\n\r\n"
                } else {
                    val body = "#EXTM3U\n#EXTINF:4.0,\nseg0.ts\n"
                    "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl; charset=utf-8\r\nContent-Length: ${body.length}\r\n\r\n$body"
                }
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = ByteArrayInputStream(rawResponse.toByteArray(Charsets.UTF_8)),
                        output = out,
                        close = { recordedRequests += out.toString(Charsets.UTF_8.name()) },
                    ),
                )
            },
        )
        val result = client.prefetch(
            url = "https://origin.example.com/index.m3u8",
            token = VodPreparationToken(),
            headers = mapOf("Referer" to "https://origin.example.com/", "X-Secret" to "top-secret"),
            allowedHeaderHosts = setOf("origin.example.com"),
        )

        assertNotNull(result)
        assertEquals("https://cdn.other.com/play.m3u8", result!!.second)
        assertEquals(2, recordedRequests.size)
        assertTrue(recordedRequests[0].contains("X-Secret: top-secret"))
        assertFalse("跨主机重定向必须剥离敏感头", recordedRequests[1].contains("top-secret"))
        assertFalse("跨主机重定向必须剥离 Referer", recordedRequests[1].contains("Referer:"))
    }

    @Test
    fun `enforces maxManifestBytes ceiling`() {
        val oversizedBody = "A".repeat(1024)
        val rawResponse = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${oversizedBody.length}\r\n\r\n$oversizedBody"
        val client = PinnedManifestPrefetchClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = ByteArrayInputStream(rawResponse.toByteArray(Charsets.UTF_8)),
                        output = ByteArrayOutputStream(),
                    ),
                )
            },
            maxManifestBytes = 256,
        )
        assertNull(client.prefetch("https://cdn.example.com/big.m3u8", VodPreparationToken()))
    }

    @Test
    fun `cancelling token closes underlying pinned connection`() {
        val opened = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val releaseRead = CountDownLatch(1)
        val blockingInput = object : InputStream() {
            override fun read(): Int {
                releaseRead.await(5, TimeUnit.SECONDS)
                return -1
            }
        }
        val client = PinnedManifestPrefetchClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                opened.countDown()
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = blockingInput,
                        output = ByteArrayOutputStream(),
                        close = {
                            closed.set(true)
                            releaseRead.countDown()
                        },
                    ),
                )
            },
        )
        val token = VodPreparationToken()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<Pair<String, String>?> {
                client.prefetch("https://cdn.example.com/slow.m3u8", token)
            }
            assertTrue(opened.await(2, TimeUnit.SECONDS))
            token.cancel()
            assertNull(future.get(3, TimeUnit.SECONDS))
            assertTrue("取消令牌必须主动关闭底层连接", closed.get())
        } finally {
            releaseRead.countDown()
            executor.shutdownNow()
        }
    }
}
