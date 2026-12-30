package com.livetv.android.data.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 3 独立熔断状态机：瞬态窗、429/封控阶梯、半开单探针、鉴权锁与重置。 */
class DoubanCircuitBreakerTest {

    private class FakeStore : DoubanCircuitBreakerStore {
        var state: String? = null
        var openUntilMs: Long = 0L
        var backoffLevel: Int = 0

        override fun readState(): String? = state
        override fun readOpenUntilMs(): Long? = openUntilMs
        override fun readBackoffLevel(): Int? = backoffLevel

        override fun write(state: String?, openUntilMs: Long, backoffLevel: Int) {
            this.state = state
            this.openUntilMs = openUntilMs
            this.backoffLevel = backoffLevel
        }

        override fun clear() {
            state = null
            openUntilMs = 0L
            backoffLevel = 0
        }
    }

    private fun subjectSuccess() = DoubanTransportResult.SubjectSuccess(
        DoubanRawSubject(
            doubanId = "1292052",
            mediaType = DoubanMediaType.MOVIE,
            title = "测试片名",
        ),
    )

    private fun transient() = DoubanTransportResult.TransientError()

    private fun breaker(
        now: () -> Long,
        store: DoubanCircuitBreakerStore,
    ) = DoubanCircuitBreaker(
        nowMs = now,
        jitterFactor = { 1.0 },
        store = store,
    )

    @Test
    fun `transient opens after three failures in two minute window and follows ladder`() {
        var now = 0L
        val store = FakeStore()
        val breaker = breaker({ now }, store)
        repeat(2) {
            val permit = breaker.tryAcquire(true)
            assertTrue(permit is DoubanCircuitPermit.Normal)
            breaker.record(transient(), permit)
            assertTrue(breaker.currentState() == DoubanCircuitState.CLOSED)
            now += 30_000L
        }
        val third = breaker.tryAcquire(true)
        breaker.record(transient(), third)
        assertEquals(DoubanCircuitState.OPEN_TRANSIENT, breaker.currentState())
        assertEquals(60_000L + 30_000L, breaker.currentOpenUntilMs())
        assertNull("OPEN_TRANSIENT 不持久化", store.state)

        now = 90_000L
        val probe = breaker.tryAcquire(true)
        assertTrue(probe is DoubanCircuitPermit.Probe)
        breaker.record(transient(), probe)
        assertEquals(DoubanCircuitState.OPEN_TRANSIENT, breaker.currentState())
        assertEquals(90_000L + 120_000L, breaker.currentOpenUntilMs())

        now = 210_000L
        val probe2 = breaker.tryAcquire(true)
        assertTrue(probe2 is DoubanCircuitPermit.Probe)
        breaker.record(transient(), probe2)
        assertEquals(DoubanCircuitState.OPEN_TRANSIENT, breaker.currentState())
        assertEquals(210_000L + 300_000L, breaker.currentOpenUntilMs())
    }

    @Test
    fun `transient window slides so old failures expire`() {
        var now = 0L
        val breaker = breaker({ now }, FakeStore())
        breaker.record(transient(), breaker.tryAcquire(true))
        now = 60_000L
        breaker.record(transient(), breaker.tryAcquire(true))
        now = 121_000L
        breaker.record(transient(), breaker.tryAcquire(true))
        assertEquals("首条已滑出 2 分钟窗，不得熔断", DoubanCircuitState.CLOSED, breaker.currentState())
        now = 122_000L
        breaker.record(transient(), breaker.tryAcquire(true))
        assertEquals(DoubanCircuitState.OPEN_TRANSIENT, breaker.currentState())
    }

    @Test
    fun `rate limit persists backoff and respects larger retry after`() {
        var now = 0L
        val store = FakeStore()
        val breaker = breaker({ now }, store)
        breaker.record(
            DoubanTransportResult.RateLimited(retryAfterSec = 3_600L),
            breaker.tryAcquire(true),
        )
        assertEquals(DoubanCircuitState.OPEN_RATE_LIMITED, breaker.currentState())
        assertEquals(3_600_000L, breaker.currentOpenUntilMs())
        assertEquals(DoubanCircuitState.OPEN_RATE_LIMITED.name, store.state)
        assertEquals(3_600_000L, store.openUntilMs)
        assertEquals(0, store.backoffLevel)

        val restarted = breaker({ now }, store)
        assertEquals(DoubanCircuitState.OPEN_RATE_LIMITED, restarted.currentState())
        assertTrue(restarted.tryAcquire(true) == DoubanCircuitPermit.Rejected)

        now = 3_600_000L
        val probe = restarted.tryAcquire(true)
        assertTrue(probe is DoubanCircuitPermit.Probe)
        restarted.record(DoubanTransportResult.RateLimited(), probe)
        assertEquals(DoubanCircuitState.OPEN_RATE_LIMITED, restarted.currentState())
        assertEquals(1, restarted.currentBackoffLevel())
        assertEquals(1, store.backoffLevel)
        assertEquals(now + 10L * 60L * 1_000L, restarted.currentOpenUntilMs())
    }

    @Test
    fun `blocked opens immediately and parse failures block at four hours`() {
        var now = 0L
        val store = FakeStore()
        val breaker = breaker({ now }, store)
        breaker.record(DoubanTransportResult.Blocked(), breaker.tryAcquire(true))
        assertEquals(DoubanCircuitState.OPEN_BLOCKED, breaker.currentState())
        assertEquals(15L * 60L * 1_000L, breaker.currentOpenUntilMs())
        assertEquals(DoubanCircuitState.OPEN_BLOCKED.name, store.state)

        var now2 = 0L
        val parseStore = FakeStore()
        val parseBreaker = breaker({ now2 }, parseStore)
        repeat(3) {
            parseBreaker.record(DoubanTransportResult.ParseError, parseBreaker.tryAcquire(true))
            if (it < 2) {
                assertEquals(DoubanCircuitState.CLOSED, parseBreaker.currentState())
            }
        }
        assertEquals(DoubanCircuitState.OPEN_BLOCKED, parseBreaker.currentState())
        assertEquals(4L * 60L * 60L * 1_000L, parseBreaker.currentOpenUntilMs())
        assertEquals(2, parseBreaker.currentBackoffLevel())
    }

    @Test
    fun `half open allows cold path to claim single probe and closes on success`() {
        var now = 0L
        val store = FakeStore()
        val logs = ArrayList<String>()
        val breaker = DoubanCircuitBreaker(
            nowMs = { now },
            jitterFactor = { 1.0 },
            store = store,
            logSink = logs::add,
        )
        breaker.record(
            DoubanTransportResult.RateLimited(),
            breaker.tryAcquire(true),
        )
        now = 120_000L

        val probe = breaker.tryAcquire(allowProbe = false)
        assertTrue(probe is DoubanCircuitPermit.Probe)
        assertTrue(
            "探针在途期间并发冷请求继续短路",
            breaker.tryAcquire(allowProbe = false) == DoubanCircuitPermit.Rejected,
        )
        assertTrue(
            "探针在途期间并发热请求继续短路",
            breaker.tryAcquire(allowProbe = true) == DoubanCircuitPermit.Rejected,
        )
        breaker.record(subjectSuccess(), probe)
        assertEquals(DoubanCircuitState.CLOSED, breaker.currentState())
        assertEquals(0, breaker.currentBackoffLevel())
        assertTrue(breaker.tryAcquire(true) is DoubanCircuitPermit.Normal)
        assertTrue(
            logs.contains(
                "douban.breaker from=OPEN_RATE_LIMITED to=HALF_OPEN " +
                    "level=0 cooldownMs=0 cause=cooldown_elapsed",
            ),
        )
        assertTrue(
            logs.contains(
                "douban.breaker from=HALF_OPEN to=CLOSED " +
                    "level=0 cooldownMs=0 cause=probe_ok",
            ),
        )

        now = 300_000L
        val rateOpen = breaker.tryAcquire(true)
        breaker.record(DoubanTransportResult.RateLimited(), rateOpen)
        now += 120_000L
        val rateProbe = breaker.tryAcquire(true)
        assertTrue(rateProbe is DoubanCircuitPermit.Probe)
        breaker.record(DoubanTransportResult.RateLimited(), rateProbe)
        assertEquals(DoubanCircuitState.OPEN_RATE_LIMITED, breaker.currentState())
        assertEquals(1, breaker.currentBackoffLevel())
    }

    @Test
    fun `not found and invalid request never trip and auth lock is isolated and resettable`() {
        var now = 0L
        val store = FakeStore()
        val breaker = breaker({ now }, store)
        breaker.record(DoubanTransportResult.NotFound, DoubanCircuitPermit.Normal)
        breaker.record(DoubanTransportResult.InvalidRequest, DoubanCircuitPermit.Normal)
        assertEquals(DoubanCircuitState.CLOSED, breaker.currentState())
        assertNull(store.state)

        breaker.record(DoubanTransportResult.AuthError(), DoubanCircuitPermit.Normal)
        assertTrue(breaker.isAuthLocked())
        assertTrue(breaker.tryAcquire(true) == DoubanCircuitPermit.Rejected)
        assertEquals(0, breaker.currentBackoffLevel())

        breaker.record(DoubanTransportResult.Blocked(), DoubanCircuitPermit.Normal)
        assertNotNull(store.state)
        breaker.reset()
        assertFalse(breaker.isAuthLocked())
        assertEquals(DoubanCircuitState.CLOSED, breaker.currentState())
        assertNull(store.state)
        assertTrue(breaker.tryAcquire(true) is DoubanCircuitPermit.Normal)
    }
}
