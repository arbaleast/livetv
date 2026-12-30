package com.livetv.android.data.vod

import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

enum class DoubanCircuitState {
    CLOSED,
    OPEN_TRANSIENT,
    OPEN_RATE_LIMITED,
    OPEN_BLOCKED,
    HALF_OPEN,
}

sealed interface DoubanCircuitPermit {
    data object Normal : DoubanCircuitPermit
    data object Probe : DoubanCircuitPermit
    data object Rejected : DoubanCircuitPermit
}

/** 熔断状态轻量持久化契约；仅 OPEN_RATE_LIMITED / OPEN_BLOCKED 需要持久化。 */
interface DoubanCircuitBreakerStore {
    fun readState(): String?
    fun readOpenUntilMs(): Long?
    fun readBackoffLevel(): Int?
    fun write(state: String?, openUntilMs: Long, backoffLevel: Int)
    fun clear()
}

class InMemoryDoubanCircuitBreakerStore : DoubanCircuitBreakerStore {
    private var state: String? = null
    private var openUntilMs: Long = 0L
    private var backoffLevel: Int = 0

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

/**
 * 豆瓣独立熔断状态机（与 TMDB 完全隔离）。
 *
 * - 三个 `OPEN_*` 状态互斥，各有独立退避阶梯；
 * - `OPEN_RATE_LIMITED` / `OPEN_BLOCKED` 持久化，`OPEN_TRANSIENT` 仅驻内存；
 * - `HALF_OPEN` 只放行一个热路径探针，冷搜索不允许充当探针；
 * - `reset()` 立即清空持久化冷却与鉴权锁。
 */
class DoubanCircuitBreaker(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val jitterFactor: () -> Double = { Random.nextDouble(0.85, 1.15) },
    private val store: DoubanCircuitBreakerStore = InMemoryDoubanCircuitBreakerStore(),
    private val logSink: ((String) -> Unit)? = null,
) {
    private val lock = Any()
    private val probeInFlight = AtomicBoolean(false)

    private var state: DoubanCircuitState = DoubanCircuitState.CLOSED
    private var openUntilMs: Long = 0L
    private var backoffLevel: Int = 0
    private var transientLevel: Int = 0
    private var authLocked: Boolean = false
    private var parseFailures: Int = 0
    private val transientEvents = ArrayList<Long>()

    init {
        loadPersisted()
    }

    fun tryAcquire(allowProbe: Boolean): DoubanCircuitPermit = synchronized(lock) {
        if (authLocked) return DoubanCircuitPermit.Rejected
        val now = nowMs()
        refreshExpiredLocked(now)
        when (state) {
            DoubanCircuitState.CLOSED -> DoubanCircuitPermit.Normal
            DoubanCircuitState.HALF_OPEN -> {
                if (probeInFlight.compareAndSet(false, true)) {
                    DoubanCircuitPermit.Probe
                } else {
                    DoubanCircuitPermit.Rejected
                }
            }
            DoubanCircuitState.OPEN_TRANSIENT,
            DoubanCircuitState.OPEN_RATE_LIMITED,
            DoubanCircuitState.OPEN_BLOCKED -> DoubanCircuitPermit.Rejected
        }
    }

    fun record(result: DoubanTransportResult, permit: DoubanCircuitPermit) {
        if (permit == DoubanCircuitPermit.Rejected) return
        synchronized(lock) {
            if (permit == DoubanCircuitPermit.Probe) {
                probeInFlight.set(false)
                handleProbeResult(result)
            } else if (state == DoubanCircuitState.CLOSED || result is DoubanTransportResult.AuthError) {
                handleNormalResult(result)
            }
        }
    }

    fun currentState(): DoubanCircuitState = synchronized(lock) {
        refreshExpiredLocked(nowMs())
        state
    }

    fun currentOpenUntilMs(): Long = synchronized(lock) { openUntilMs }

    fun currentBackoffLevel(): Int = synchronized(lock) { backoffLevel }

    fun isAuthLocked(): Boolean = synchronized(lock) { authLocked }

    fun reset() = synchronized(lock) {
        val previous = state
        state = DoubanCircuitState.CLOSED
        openUntilMs = 0L
        backoffLevel = 0
        transientLevel = 0
        authLocked = false
        parseFailures = 0
        transientEvents.clear()
        probeInFlight.set(false)
        store.clear()
        logTransition(previous, state, 0, 0L, "reset")
    }

    private fun handleNormalResult(result: DoubanTransportResult) {
        when (result) {
            is DoubanTransportResult.AuthError -> {
                authLocked = true
            }
            is DoubanTransportResult.SearchSuccess,
            is DoubanTransportResult.SubjectSuccess -> clearFailuresLocked()
            DoubanTransportResult.NotFound,
            DoubanTransportResult.InvalidRequest -> clearFailuresLocked()
            is DoubanTransportResult.TransientError -> {
                parseFailures = 0
                recordTransientFailureLocked()
            }
            DoubanTransportResult.ParseError -> {
                transientEvents.clear()
                parseFailures += 1
                if (parseFailures >= PARSE_FAILURE_THRESHOLD) {
                    parseFailures = 0
                    openBlockedLocked(PARSE_FAILURE_LEVEL, "parse_failure_threshold")
                }
            }
            is DoubanTransportResult.RateLimited -> {
                transientEvents.clear()
                parseFailures = 0
                openRateLimitedLocked(
                    level = 0,
                    retryAfterSec = result.retryAfterSec,
                    cause = "rate_limited",
                )
            }
            is DoubanTransportResult.Blocked -> {
                transientEvents.clear()
                parseFailures = 0
                openBlockedLocked(level = 0, cause = "blocked")
            }
        }
    }

    private fun handleProbeResult(result: DoubanTransportResult) {
        when (result) {
            is DoubanTransportResult.AuthError -> {
                authLocked = true
                probeInFlight.set(false)
            }
            is DoubanTransportResult.SearchSuccess,
            is DoubanTransportResult.SubjectSuccess,
            DoubanTransportResult.NotFound,
            DoubanTransportResult.InvalidRequest -> closeLocked()
            is DoubanTransportResult.RateLimited -> openRateLimitedLocked(
                level = (backoffLevel + 1).coerceAtMost(RATE_LIMITED_BACKOFF_MS.lastIndex),
                retryAfterSec = result.retryAfterSec,
                cause = "probe_rate_limited",
            )
            is DoubanTransportResult.Blocked -> openBlockedLocked(
                level = (backoffLevel + 1).coerceAtMost(BLOCKED_BACKOFF_MS.lastIndex),
                cause = "probe_blocked",
            )
            is DoubanTransportResult.TransientError,
            DoubanTransportResult.ParseError -> openTransientLocked(
                level = (transientLevel + 1).coerceAtMost(TRANSIENT_BACKOFF_MS.lastIndex),
                cause = if (result is DoubanTransportResult.ParseError) {
                    "probe_parse_error"
                } else {
                    "probe_transient"
                },
            )
        }
    }

    private fun recordTransientFailureLocked() {
        val now = nowMs()
        transientEvents.removeAll { now - it > TRANSIENT_WINDOW_MS }
        transientEvents += now
        if (transientEvents.size >= TRANSIENT_FAILURE_THRESHOLD) {
            transientEvents.clear()
            transientLevel = 0
            openTransientLocked(level = 0, cause = "transient_threshold")
        }
    }

    private fun openTransientLocked(level: Int, cause: String = "transient") {
        val previous = state
        transientLevel = level.coerceIn(0, TRANSIENT_BACKOFF_MS.lastIndex)
        state = DoubanCircuitState.OPEN_TRANSIENT
        val delay = jittered(TRANSIENT_BACKOFF_MS[transientLevel])
        openUntilMs = nowMs() + delay
        store.clear()
        logTransition(previous, state, transientLevel, delay, cause)
    }

    private fun openRateLimitedLocked(
        level: Int,
        retryAfterSec: Long?,
        cause: String = "rate_limited",
    ) {
        val previous = state
        backoffLevel = level.coerceIn(0, RATE_LIMITED_BACKOFF_MS.lastIndex)
        state = DoubanCircuitState.OPEN_RATE_LIMITED
        val baseDelay = jittered(RATE_LIMITED_BACKOFF_MS[backoffLevel])
        val retryDelay = retryAfterSec?.takeIf { it > 0L }?.let { it * 1_000L } ?: 0L
        val cooldownMs = maxOf(baseDelay, retryDelay)
        openUntilMs = nowMs() + cooldownMs
        persistLocked()
        logTransition(previous, state, backoffLevel, cooldownMs, cause)
    }

    private fun openBlockedLocked(level: Int, cause: String = "blocked") {
        val previous = state
        backoffLevel = level.coerceIn(0, BLOCKED_BACKOFF_MS.lastIndex)
        state = DoubanCircuitState.OPEN_BLOCKED
        val cooldownMs = jittered(BLOCKED_BACKOFF_MS[backoffLevel])
        openUntilMs = nowMs() + cooldownMs
        persistLocked()
        logTransition(previous, state, backoffLevel, cooldownMs, cause)
    }

    private fun closeLocked() {
        val previous = state
        state = DoubanCircuitState.CLOSED
        openUntilMs = 0L
        backoffLevel = 0
        transientLevel = 0
        parseFailures = 0
        transientEvents.clear()
        probeInFlight.set(false)
        store.clear()
        logTransition(previous, state, 0, 0L, "probe_ok")
    }

    private fun clearFailuresLocked() {
        transientEvents.clear()
        parseFailures = 0
    }

    private fun refreshExpiredLocked(now: Long) {
        if (state == DoubanCircuitState.OPEN_TRANSIENT ||
            state == DoubanCircuitState.OPEN_RATE_LIMITED ||
            state == DoubanCircuitState.OPEN_BLOCKED
        ) {
            if (now >= openUntilMs) {
                val previous = state
                state = DoubanCircuitState.HALF_OPEN
                val level = if (previous == DoubanCircuitState.OPEN_TRANSIENT) {
                    transientLevel
                } else {
                    backoffLevel
                }
                logTransition(previous, state, level, 0L, "cooldown_elapsed")
            }
        }
    }

    private fun logTransition(
        from: DoubanCircuitState,
        to: DoubanCircuitState,
        level: Int,
        cooldownMs: Long,
        cause: String,
    ) {
        if (from == to) return
        val sink = logSink ?: return
        runCatching {
            sink(
                "douban.breaker from=${from.name} to=${to.name} " +
                    "level=$level cooldownMs=$cooldownMs cause=$cause",
            )
        }
    }

    private fun persistLocked() {
        if (state == DoubanCircuitState.OPEN_RATE_LIMITED ||
            state == DoubanCircuitState.OPEN_BLOCKED
        ) {
            store.write(state.name, openUntilMs, backoffLevel)
        } else {
            store.clear()
        }
    }

    private fun loadPersisted() {
        val persistedState = store.readState()
            ?.let { runCatching { DoubanCircuitState.valueOf(it) }.getOrNull() }
        if (persistedState == DoubanCircuitState.OPEN_RATE_LIMITED ||
            persistedState == DoubanCircuitState.OPEN_BLOCKED
        ) {
            state = persistedState
            openUntilMs = store.readOpenUntilMs() ?: 0L
            backoffLevel = (store.readBackoffLevel() ?: 0).coerceAtLeast(0)
        }
    }

    private fun jittered(baseMs: Long): Long {
        val factor = jitterFactor().let { value ->
            if (value.isNaN() || value.isInfinite()) 1.0 else value
        }.coerceIn(MIN_JITTER, MAX_JITTER)
        return (baseMs * factor).toLong().coerceAtLeast(1L)
    }

    companion object {
        const val TRANSIENT_WINDOW_MS: Long = 2L * 60L * 1_000L
        const val TRANSIENT_FAILURE_THRESHOLD: Int = 3
        const val PARSE_FAILURE_THRESHOLD: Int = 3
        const val PARSE_FAILURE_LEVEL: Int = 2
        const val MIN_JITTER: Double = 0.85
        const val MAX_JITTER: Double = 1.15

        val TRANSIENT_BACKOFF_MS: LongArray = longArrayOf(
            30_000L,
            120_000L,
            300_000L,
        )
        val RATE_LIMITED_BACKOFF_MS: LongArray = longArrayOf(
            120_000L,
            10L * 60L * 1_000L,
            30L * 60L * 1_000L,
            60L * 60L * 1_000L,
        )
        val BLOCKED_BACKOFF_MS: LongArray = longArrayOf(
            15L * 60L * 1_000L,
            60L * 60L * 1_000L,
            4L * 60L * 60L * 1_000L,
            12L * 60L * 60L * 1_000L,
        )
    }
}
