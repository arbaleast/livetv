package com.livetv.android.vod

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.livetv.android.media.ScopedHeaderDataSourceFactory
import com.livetv.android.media.VodNonRedirectingHttpDataSourceFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource

/**
 * 仪器化集成层：数据源逐跳安全（矩阵 #15）、重定向跳数超限（矩阵 #3）、
 * 非 2xx 状态码与 Range 协议的真实运行时复核。
 *
 * 全程本机回环 + 单连接自签 TLS，不接任何真实站点；不修改任何全局 TLS 默认值。
 */
@RunWith(AndroidJUnit4::class)
@UnstableApi
class VodLoopbackDataSourceInstrumentedTest {

    private lateinit var tlsServer: VodLoopbackServer
    private lateinit var plainServer: VodLoopbackServer
    private lateinit var clientConfigurator: (java.net.HttpURLConnection) -> Unit
    private val body = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".toByteArray(Charsets.US_ASCII)

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().context
        ctx.assets.open("vod-test-loopback.p12").use { VodLoopbackTls.init(it) }
        clientConfigurator = VodLoopbackTls.createClientConfigurator()
        tlsServer = VodLoopbackServer(useTls = true, tlsFactory = VodLoopbackTls.createServerSocketFactory())
        tlsServer.start()
        plainServer = VodLoopbackServer(useTls = false)
        plainServer.start()
    }

    @After
    fun tearDown() {
        tlsServer.close()
        plainServer.close()
    }

    private fun factory(
        headers: Map<String, String> = emptyMap(),
        allowedHosts: Set<String> = setOf("127.0.0.1", "localhost"),
        safetyCheck: (String) -> Boolean = VodLoopbackTls.loopbackUrlSafetyCheck(),
    ): ScopedHeaderDataSourceFactory {
        val delegate = VodNonRedirectingHttpDataSourceFactory(
            connectTimeoutMs = 10_000,
            readTimeoutMs = 10_000,
        ).apply { connectionConfigurator = clientConfigurator }
        return ScopedHeaderDataSourceFactory(
            delegate = delegate,
            headers = headers,
            allowedHostSuffixes = allowedHosts,
            requireHttps = true,
            urlSafetyCheck = safetyCheck,
        )
    }

    private fun spec(url: String, headers: Map<String, String> = emptyMap()) =
        DataSpec.Builder().setUri(android.net.Uri.parse(url)).setHttpRequestHeaders(headers).build()

    private fun openAndRead(factory: ScopedHeaderDataSourceFactory, url: String, headers: Map<String, String> = emptyMap()): String {
        val ds = factory.createDataSource()
        val length = ds.open(spec(url, headers))
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (true) {
            val n = ds.read(buf, 0, buf.size)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        ds.close()
        assertTrue("readLength >= 0", length >= 0L || length == androidx.media3.common.C.LENGTH_UNSET.toLong())
        return String(out.toByteArray(), Charsets.US_ASCII)
    }

    // ---------------- 矩阵 #15：逐跳安全 ----------------

    @Test
    fun matrix15_plaintextHttpFirstHopRejectedWithoutRequest() {
        tlsServer.route("/media", VodLoopbackServer.Response.ok(body))
        val ds = factory().createDataSource()
        val thrown = try {
            ds.open(spec(plainServer.url("/media")))
            null
        } catch (e: IOException) {
            e
        }
        assertNotNull("明文首跳必须被 requireHttps 拒绝", thrown)
        assertTrue(thrown!!.message!!.contains("must be HTTPS"))
        assertEquals("未发出任何真实请求", 0, plainServer.requestCount("/media"))
    }

    @Test
    fun matrix15_httpsToPlaintextRedirectRejected() {
        val plainUrl = plainServer.url("/landing")
        plainServer.route("/landing", VodLoopbackServer.Response.ok(body))
        tlsServer.route("/redirect", VodLoopbackServer.Response.redirect(plainUrl))
        val ds = factory().createDataSource()
        val thrown = try {
            ds.open(spec(tlsServer.url("/redirect")))
            null
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            e
        }
        assertNotNull("HTTPS->明文 HTTP 跳转必须被拒", thrown)
        assertEquals(302, thrown!!.responseCode)
        assertEquals("明文目标未被请求", 0, plainServer.requestCount("/landing"))
    }

    @Test
    fun matrix15_httpsSameHostRedirectFollowedWithHeadersPreserved() {
        tlsServer.route("/start", VodLoopbackServer.Response.redirect(tlsServer.url("/final")))
        tlsServer.route("/final", VodLoopbackServer.Response.ok(body))
        val text = openAndRead(factory(headers = mapOf("X-Vod-Token" to "s3cret")), tlsServer.url("/start"))
        assertEquals(String(body, Charsets.US_ASCII), text)
        assertEquals(1, tlsServer.requestCount("/start"))
        assertEquals(1, tlsServer.requestCount("/final"))
        // 两跳都在白名单主机内，专用请求头必须保留
        val finalReq = tlsServer.requests().first { it.path == "/final" }
        assertEquals("s3cret", finalReq.headers["x-vod-token"])
    }

    @Test
    fun matrix15_crossHostRedirectClearsOldHeaders() {
        // 127.0.0.1 -> localhost 跨主机；allowedHostSuffixes 仅含 127.0.0.1
        val localhostUrl = tlsServer.url("/media").replace("127.0.0.1", "localhost")
        tlsServer.route("/hop", VodLoopbackServer.Response.redirect(localhostUrl))
        tlsServer.route("/media", VodLoopbackServer.Response.ok(body))
        val text = openAndRead(
            factory(headers = mapOf("X-Vod-Token" to "s3cret"), allowedHosts = setOf("127.0.0.1")),
            tlsServer.url("/hop"),
        )
        assertEquals(String(body, Charsets.US_ASCII), text)
        val second = tlsServer.requests().first { it.path == "/media" }
        assertFalse("跨主机跳转旧的专用请求头必须被清空", second.headers.containsKey("x-vod-token"))
        assertEquals("localhost", second.host.substringBefore(':'))
    }

    @Test
    fun matrix15_safetyRejectedTargetNotRequested() {
        tlsServer.route("/start", VodLoopbackServer.Response.redirect(tlsServer.url("/blocked")))
        tlsServer.route("/blocked", VodLoopbackServer.Response.ok(body))
        val safety: (String) -> Boolean = { url -> VodLoopbackTls.loopbackUrlSafetyCheck()(url) && !url.contains("/blocked") }
        val ds = factory(safetyCheck = safety).createDataSource()
        val thrown = try {
            ds.open(spec(tlsServer.url("/start")))
            null
        } catch (e: IOException) {
            e
        }
        assertNotNull("安全回调拒绝的目标必须阻断", thrown)
        assertEquals("被拒目标路由请求计数为 0", 0, tlsServer.requestCount("/blocked"))
    }

    // ---------------- 矩阵 #3：重定向跳数超限 ----------------

    @Test
    fun matrix3_redirectLoopTerminatesAndReleasesConnections() {
        // 连续自跳形成环，超过 MAX_REDIRECTS 后必须终止
        tlsServer.route("/loop", VodLoopbackServer.Response.redirect(tlsServer.url("/loop")))
        val ds = factory().createDataSource()
        val thrown = try {
            ds.open(spec(tlsServer.url("/loop")))
            null
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            e
        }
        assertNotNull("跳数超限必须抛 InvalidResponseCodeException", thrown)
        assertEquals(302, thrown!!.responseCode)
        assertTrue("跳转次数受 MAX_REDIRECTS 限制", tlsServer.requestCount("/loop") <= 6)
        assertConnectionsEventuallyZero(tlsServer)
    }

    // ---------------- 底层非 2xx 与 Range 真实运行时复核 ----------------

    @Test
    fun non2xxStatusCodePreservedAfterClose() {
        val codes = listOf(401, 403, 404, 410, 429, 500)
        codes.forEach { code ->
            val path = "/status-$code"
            tlsServer.route(path, VodLoopbackServer.Response.status(code))
            val ds = factory().createDataSource()
            val thrown = try {
                ds.open(spec(tlsServer.url(path)))
                null
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                e
            }
            assertNotNull("$code 必须抛 InvalidResponseCodeException", thrown)
            assertEquals("$code 状态码在连接关闭后必须保留", code, thrown!!.responseCode)
            assertFalse("响应头不含 null 键", thrown.headerFields.keys.any { it == null })
        }
        assertConnectionsEventuallyZero(tlsServer)
    }

    @Test
    fun range206ExactSliceAndAcceptEncodingIdentity() {
        tlsServer.route("/range", VodLoopbackServer.Response.ok(body))
        val ds = factory().createDataSource()
        val length = ds.open(spec(tlsServer.url("/range"), mapOf("Range" to "bytes=10-19")))
        assertEquals(10L, length)
        val buf = ByteArray(64)
        val n = ds.read(buf, 0, buf.size)
        ds.close()
        assertEquals("KLMNOPQRST", String(buf, 0, n, Charsets.US_ASCII))
        val req = tlsServer.requests().first { it.path == "/range" }
        assertEquals("identity", req.headers["accept-encoding"])
    }

    @Test
    fun range200IgnoreRangeSkipsBytes() {
        tlsServer.route("/ignore", VodLoopbackServer.Response(200, body, ignoreRange = true))
        val ds = factory().createDataSource()
        // Media3 契约：偏移由 DataSpec.position/length 表达，Range 头由 DataSource 内部生成；
        // 服务端忽略 Range 返回 200 时，生产按 position 逐字节跳过并按 length 封顶。
        val spec = DataSpec.Builder()
            .setUri(android.net.Uri.parse(tlsServer.url("/ignore")))
            .setPosition(20L)
            .setLength(10L)
            .build()
        ds.open(spec)
        val buf = ByteArray(64)
        val n = ds.read(buf, 0, buf.size)
        ds.close()
        assertEquals("UVWXYZ0123", String(buf, 0, n, Charsets.US_ASCII))
    }

    @Test
    fun invalid206StartMismatchClosesAndThrows() {
        // 服务返回起点错位的 206（请求 0-9 却返回 20-29）
        tlsServer.route("/bad206", VodLoopbackServer.Response(206, body, contentRange = "bytes 20-29/${body.size}"))
        val ds = factory().createDataSource()
        val thrown = try {
            ds.open(spec(tlsServer.url("/bad206"), mapOf("Range" to "bytes=0-9")))
            null
        } catch (e: IOException) {
            e
        }
        assertNotNull("非法 206 必须抛错", thrown)
        assertConnectionsEventuallyZero(tlsServer)
    }

    private fun assertConnectionsEventuallyZero(server: VodLoopbackServer) {
        val latch = CountDownLatch(1)
        Thread {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (server.activeConnections.get() > 0 && System.nanoTime() < deadline) {
                Thread.yield()
            }
            latch.countDown()
        }.start()
        assertTrue("活跃连接计数最终归零", latch.await(4, TimeUnit.SECONDS))
        assertEquals(0, server.activeConnections.get())
    }
}
