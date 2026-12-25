package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodCancellationHandle
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodTraceContext
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodTraceStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * P5/P6 控制面取消令牌单测：阻塞读可被立即关闭，`attempt=2` 瞬态重试前检查取消态，
 * 取消后的诊断事件归属原会话而不污染新活跃会话。
 */
class VodControlCancellationClientTest {

    private class FakeToken : VodCancellationHandle {
        @Volatile
        override var isCancelled: Boolean = false
        private val closeHandlers = mutableListOf<() -> Unit>()

        @Synchronized
        override fun registerClose(handler: () -> Unit) {
            if (isCancelled) handler() else closeHandlers += handler
        }

        fun cancel() {
            val handlers = synchronized(this) {
                isCancelled = true
                closeHandlers.toList().also { closeHandlers.clear() }
            }
            handlers.forEach { it() }
        }
    }

    /** 模拟阻塞在响应头读取的 Socket 输入流；关闭时立即释放读线程。 */
    private class BlockingResponseInput : InputStream() {
        private val closed = AtomicBoolean(false)
        private val latch = CountDownLatch(1)

        override fun read(): Int {
            latch.await()
            return -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            latch.await()
            return -1
        }

        override fun close() {
            closed.set(true)
            latch.countDown()
        }

        val isClosed: Boolean get() = closed.get()
    }

    private val endpoint = VodSiteEndpointConfig(baseUrl = "https://control.example.test")
    private val policy = VodRequestPolicy(stage = VodRequestStage.RESOLVE, timeoutMs = 30_000)

    @Test
    fun cancellation_closes_blocking_read_and_skips_attempt2_retry() {
        VodTraceRecorder.clear()
        val oldSession = VodTraceRecorder.beginSession(generation = 33)
        VodTraceRecorder.beginSession(generation = 34)
        val token = FakeToken()
        val input = BlockingResponseInput()
        val openCount = AtomicInteger(0)
        val client = PinnedHttp1ControlClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                openCount.incrementAndGet()
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = input,
                        output = ByteArrayOutputStream(),
                        close = { input.close() },
                    ),
                )
            },
            maxTransientRetries = 1,
        )
        val worker = Thread {
            VodControlCancellation.bind(
                VodControlCancellation.Scope(
                    token = token,
                    trace = VodTraceContext(sessionId = oldSession, generation = 33),
                ),
            )
            try {
                client.execute("https://control.example.test/resolve", policy, endpoint)
            } finally {
                VodControlCancellation.bind(null)
            }
        }
        worker.start()
        // 等待读线程进入阻塞响应头读取后再取消。
        while (openCount.get() == 0) Thread.yield()
        token.cancel()
        worker.join(5_000L)
        assertFalse(worker.isAlive)
        assertTrue(input.isClosed)
        assertEquals(1, openCount.get())
        val old = VodTraceRecorder.snapshot().first { it.sessionId == oldSession }
        assertTrue(old.events.isNotEmpty())
        assertTrue(old.events.all { it.generation == 33 })
        assertTrue(VodTraceRecorder.snapshot().all { it.sessionId == oldSession || it.events.isEmpty() })
    }

    @Test
    fun already_cancelled_scope_aborts_before_opening_connection() {
        val token = FakeToken().also { it.cancel() }
        val openCount = AtomicInteger(0)
        val client = PinnedHttp1ControlClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                openCount.incrementAndGet()
                PinnedControlConnectResult.Rejected(VodSiteError.NetworkUnavailable)
            },
            maxTransientRetries = 1,
        )
        VodControlCancellation.bind(VodControlCancellation.Scope(token = token))
        try {
            val result = client.execute("https://control.example.test/resolve", policy, endpoint)
            assertTrue(result is ControlHttpResult.Failure)
            assertEquals(0, openCount.get())
        } finally {
            VodControlCancellation.bind(null)
        }
    }

    @Test
    fun generation_guarded_trace_write_rejects_unknown_session() {
        VodTraceRecorder.clear()
        val oldSession = VodTraceRecorder.beginSession(generation = 1)
        repeat(VodTraceRecorder.MAX_SESSIONS) { VodTraceRecorder.beginSession(generation = it + 2) }
        VodTraceRecorder.recordControl(
            stage = VodTraceStage.C,
            hostClass = "ikanbot",
            ipFamily = "V4",
            dnsV4 = 1,
            dnsV6 = 0,
            ipTier = "FRESH",
            attempt = 2,
            httpCode = 0,
            errorClass = "timeout",
            durationMs = 30_014L,
            redirect = "none",
            generation = 1,
            sessionId = oldSession,
        )
        assertTrue(VodTraceRecorder.snapshot().none { it.sessionId == oldSession })
    }
}
