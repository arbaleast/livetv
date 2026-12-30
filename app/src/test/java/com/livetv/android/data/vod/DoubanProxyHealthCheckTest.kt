package com.livetv.android.data.vod

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 4 `/healthz` 连通性探针与配置变更重置契约。 */
class DoubanProxyHealthCheckTest {

    private class InMemoryKv : VodKeyValueBackend {
        val map = HashMap<String, String?>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class FakeExecutor : DoubanHttpExecutor {
        val requests = mutableListOf<DoubanHttpRequest>()
        var response: DoubanHttpResponse = DoubanHttpResponse(status = 200)
        var error: Throwable? = null
        var advanceMs: Long = 0L
        var advance: ((Long) -> Unit)? = null

        override fun execute(request: DoubanHttpRequest): DoubanHttpResponse {
            requests += request
            advanceMs.let { advance?.invoke(it) }
            error?.let { throw it }
            return response
        }
    }

    private class FakeTransport : DoubanTransport {
        val calls = AtomicInteger(0)

        override fun search(
            query: String,
            mediaType: DoubanMediaType,
            year: Int?,
            limit: Int,
        ): DoubanTransportResult {
            calls.incrementAndGet()
            return DoubanTransportResult.NotFound
        }

        override fun subject(
            doubanId: String,
            mediaType: DoubanMediaType,
        ): DoubanTransportResult {
            calls.incrementAndGet()
            return DoubanTransportResult.NotFound
        }
    }

    private fun transport(
        executor: FakeExecutor,
        logs: MutableList<String> = mutableListOf(),
        now: () -> Long,
    ) = ProxyDoubanTransport(
        baseUrlProvider = { "https://proxy.example.test" },
        tokenProvider = { null },
        executor = executor,
        diagnosticLogger = { logs += it },
        nowMs = now,
    )

    @Test
    fun `healthy probe sends expected request headers and reports elapsed time`() {
        val executor = FakeExecutor()
        var now = 1_000L
        executor.response = DoubanHttpResponse(
            status = 200,
            headers = mapOf(
                "X-Proxy-Cache" to "MISS",
                "X-Request-Id" to "req-1",
            ),
        )
        executor.advance = { delta -> now += delta }
        executor.advanceMs = 42L
        val logs = mutableListOf<String>()
        val transport = transport(executor, logs, { now })

        val result = transport.checkHealthz("https://proxy.example.test/", "secret-token")
        assertTrue(result is DoubanHealthCheckResult.Healthy)
        assertEquals(42L, (result as DoubanHealthCheckResult.Healthy).elapsedMs)
        val request = executor.requests.single()
        assertEquals("https://proxy.example.test/healthz", request.url)
        assertEquals("application/json", request.headers["Accept"])
        assertEquals("Bearer secret-token", request.headers["Authorization"])
        assertEquals(ProxyDoubanTransport.HEALTHZ_TIMEOUT_MS, request.timeoutMs)
        assertTrue(logs.single().contains("cache=MISS"))
        assertFalse(logs.single().contains("secret-token"))
        assertFalse(logs.single().contains("Authorization"))
    }

    @Test
    fun `auth failures and unavailable responses are classified without leaking token`() {
        val executor = FakeExecutor()
        var now = 0L
        executor.advance = { delta -> now += delta }
        executor.advanceMs = 17L
        val logs = mutableListOf<String>()
        val transport = transport(executor, logs, { now })

        executor.response = DoubanHttpResponse(status = 401)
        val auth401 = transport.checkHealthz("https://proxy.example.test", "token-secret")
        assertTrue(auth401 is DoubanHealthCheckResult.AuthFailed)
        assertEquals(401, (auth401 as DoubanHealthCheckResult.AuthFailed).httpCode)

        executor.response = DoubanHttpResponse(status = 403)
        val auth403 = transport.checkHealthz("https://proxy.example.test", "token-secret")
        assertTrue(auth403 is DoubanHealthCheckResult.AuthFailed)
        assertEquals(403, (auth403 as DoubanHealthCheckResult.AuthFailed).httpCode)

        executor.response = DoubanHttpResponse(status = 500)
        val serverError = transport.checkHealthz("https://proxy.example.test", "token-secret")
        assertTrue(serverError is DoubanHealthCheckResult.Unreachable)
        assertEquals(500, (serverError as DoubanHealthCheckResult.Unreachable).httpCode)

        executor.error = SocketTimeoutException("timeout")
        val timeout = transport.checkHealthz("https://proxy.example.test", "token-secret")
        assertTrue(timeout is DoubanHealthCheckResult.Unreachable)

        executor.error = IOException("io")
        val io = transport.checkHealthz("https://proxy.example.test", "token-secret")
        assertTrue(io is DoubanHealthCheckResult.Unreachable)

        assertTrue(logs.all { !it.contains("token-secret") })
        assertTrue(logs.all { !it.contains("Authorization") })
    }

    @Test
    fun `invalid base urls are blocked locally and optional token header is omitted when blank`() {
        val executor = FakeExecutor()
        val transport = transport(executor, now = { 0L })

        listOf(
            null,
            "",
            "ftp://proxy.example.test",
            "https://",
            "https://user@proxy.example.test",
            "https://proxy.example.test?x=1",
        ).forEach { invalid ->
            val result = transport.checkHealthz(invalid, "secret-token")
            assertTrue("应本地拦截: $invalid", result is DoubanHealthCheckResult.InvalidUrl)
        }
        assertEquals(0, executor.requests.size)

        executor.response = DoubanHttpResponse(status = 200)
        transport.checkHealthz("https://proxy.example.test", null)
        assertEquals(1, executor.requests.size)
        assertFalse(executor.requests.single().headers.containsKey("Authorization"))
    }

    @Test
    fun `healthz 403 or timeout never changes circuit breaker state`() {
        val executor = FakeExecutor()
        val store = VodMetadataConfigStore(InMemoryKv())
        val breaker = DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 })
        val transport = transport(executor, now = { 0L })
        // 与真实网关共用同一个熔断器实例；健康探针不得触碰它的状态。
        DoubanMetadataClient(store, transport, breaker)
        store.setDoubanProxyBaseUrl("https://proxy.example.test")

        executor.response = DoubanHttpResponse(status = 403)
        transport.checkHealthz("https://proxy.example.test", null)
        assertEquals(DoubanCircuitState.CLOSED, breaker.currentState())
        assertEquals(0, breaker.currentBackoffLevel())
        assertFalse(breaker.isAuthLocked())

        executor.error = SocketTimeoutException("timeout")
        transport.checkHealthz("https://proxy.example.test", null)
        assertEquals(DoubanCircuitState.CLOSED, breaker.currentState())
        assertEquals(0, breaker.currentBackoffLevel())
        assertFalse(breaker.isAuthLocked())
    }

    @Test
    fun `config changes reset breaker and clearing proxy disables gateway`() {
        val store = VodMetadataConfigStore(InMemoryKv())
        val breaker = DoubanCircuitBreaker(nowMs = { 0L }, jitterFactor = { 1.0 })
        store.addDoubanConfigChangedListener { breaker.reset() }
        val transport = FakeTransport()
        val client = DoubanMetadataClient(store, transport, breaker)

        store.setDoubanProxyBaseUrl("https://proxy.example.test")
        breaker.record(DoubanTransportResult.Blocked(), breaker.tryAcquire(true))
        assertEquals(DoubanCircuitState.OPEN_BLOCKED, breaker.currentState())
        store.setDoubanProxyBaseUrl("https://proxy2.example.test")
        assertEquals(DoubanCircuitState.CLOSED, breaker.currentState())

        store.setDoubanProxyBaseUrl("https://proxy2.example.test")
        breaker.record(DoubanTransportResult.Blocked(), breaker.tryAcquire(true))
        store.setDoubanProxyToken("new-token")
        assertEquals(DoubanCircuitState.CLOSED, breaker.currentState())

        store.setDoubanProxyBaseUrl(null)
        assertFalse(store.isDoubanProxyConfigured())
        val disabled = client.fetchByDoubanId("1292052")
        assertTrue(disabled == DoubanGatewayResult.Disabled)
        assertEquals("清空代理后传输层必须零调用", 0, transport.calls.get())
    }
}
