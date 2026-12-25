package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAutoSourceCandidate
import com.livetv.android.domain.vod.VodCancellationHandle
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodFatalFailure
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodPlaybackErrorContext
import com.livetv.android.domain.vod.VodPlaybackFailoverController
import com.livetv.android.domain.vod.VodPlaybackSurface
import com.livetv.android.domain.vod.VodPlaybackSwitchTrigger
import com.livetv.android.domain.vod.VodQualityKey
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodTimelineContinuityAction
import com.livetv.android.domain.vod.VodTraceContext
import com.livetv.android.domain.vod.VodTraceRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 2 复核回归单测：
 * 1. 固定单线程池复用防 ThreadLocal 残留；
 * 2. 外层 Scope 扇出到子线程后，取消外层令牌可中断子线程阻塞读且不触发 attempt=2；
 * 3. VodSiteError.Timeout 按 MEDIA / 非 MEDIA 细分文案且不含 EXACT_MATCH。
 */
class VodControlCancellationPropagationAndTimeoutTest {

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
    fun single_thread_pool_reuse_does_not_leak_cancelled_scope_to_next_task() {
        VodTraceRecorder.clear()
        val session1 = VodTraceRecorder.beginSession(generation = 10)
        val session2 = VodTraceRecorder.beginSession(generation = 11)
        val token1 = FakeToken().also { it.cancel() }
        val token2 = FakeToken()

        val http200 = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
            .toByteArray(Charsets.UTF_8)
        val openCount = AtomicInteger(0)
        val client = PinnedHttp1ControlClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                openCount.incrementAndGet()
                PinnedControlConnectResult.Opened(
                    PinnedControlConnection(
                        input = ByteArrayInputStream(http200),
                        output = ByteArrayOutputStream(),
                        close = {},
                    ),
                )
            },
            maxTransientRetries = 1,
        )

        val executor = Executors.newSingleThreadExecutor()
        try {
            val result1 = executor.submit<ControlHttpResult> {
                VodControlCancellation.withScope(
                    VodControlCancellation.Scope(
                        token = token1,
                        trace = VodTraceContext(sessionId = session1, generation = 10),
                    ),
                ) {
                    client.execute("https://control.example.test/t1", policy, endpoint)
                }
            }.get(5, TimeUnit.SECONDS)
            assertTrue(result1 is ControlHttpResult.Failure)
            assertEquals(0, openCount.get())

            // 同一线程立即执行任务 2，不应受任务 1 已取消 Scope 污染。
            val result2 = executor.submit<ControlHttpResult> {
                assertNull(VodControlCancellation.current())
                VodControlCancellation.withScope(
                    VodControlCancellation.Scope(
                        token = token2,
                        trace = VodTraceContext(sessionId = session2, generation = 11),
                    ),
                ) {
                    client.execute("https://control.example.test/t2", policy, endpoint)
                }
            }.get(5, TimeUnit.SECONDS)
            assertTrue(result2 is ControlHttpResult.Success)
            assertEquals(1, openCount.get())
            val s2 = VodTraceRecorder.snapshot().first { it.sessionId == session2 }
            assertTrue(s2.events.isNotEmpty())
            assertTrue(s2.events.all { it.generation == 11 })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun fan_out_to_child_thread_propagates_scope_and_cancels_blocking_read_without_attempt2() {
        VodTraceRecorder.clear()
        val sessionId = VodTraceRecorder.beginSession(generation = 21)
        val token = FakeToken()
        val input = BlockingResponseInput()
        val openCount = AtomicInteger(0)
        val enteredRead = CountDownLatch(1)
        val client = PinnedHttp1ControlClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                openCount.incrementAndGet()
                enteredRead.countDown()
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

        val outerPool = Executors.newSingleThreadExecutor()
        val childPool = Executors.newSingleThreadExecutor()
        try {
            val childFinished = CountDownLatch(1)
            outerPool.execute {
                VodControlCancellation.withScope(
                    VodControlCancellation.Scope(
                        token = token,
                        trace = VodTraceContext(sessionId = sessionId, generation = 21),
                    ),
                ) {
                    // 模拟 Stage B / Stage C 向二级线程池扇出时显式捕获当前 Scope。
                    val captured = VodControlCancellation.current()
                    childPool.execute {
                        VodControlCancellation.withScope(captured) {
                            client.execute("https://control.example.test/fanout", policy, endpoint)
                        }
                        childFinished.countDown()
                    }
                }
            }
            assertTrue(enteredRead.await(5, TimeUnit.SECONDS))
            token.cancel()
            assertTrue(childFinished.await(5, TimeUnit.SECONDS))
            assertTrue(input.isClosed)
            assertEquals(1, openCount.get())
        } finally {
            outerPool.shutdownNow()
            childPool.shutdownNow()
        }
    }

    @Test
    fun nested_withScope_restores_outer_scope_instead_of_clearing() {
        val outer = VodControlCancellation.Scope(trace = VodTraceContext("outer", 1))
        val inner = VodControlCancellation.Scope(trace = VodTraceContext("inner", 2))
        VodControlCancellation.withScope(outer) {
            assertEquals("outer", VodControlCancellation.currentTrace()?.sessionId)
            VodControlCancellation.withScope(inner) {
                assertEquals("inner", VodControlCancellation.currentTrace()?.sessionId)
            }
            assertEquals("outer", VodControlCancellation.currentTrace()?.sessionId)
        }
        assertNull(VodControlCancellation.current())
    }

    @Test
    fun timeout_error_subdivides_media_vs_network_and_excludes_exact_match() {
        fun runTimeout(stage: VodRequestStage): VodFatalFailure {
            var captured: VodFatalFailure? = null
            val surface = object : VodPlaybackSurface {
                override fun currentPositionMs(): Long = 0L
                override fun currentDurationMs(): Long? = null
                override fun cancelPendingPreparations() = Unit
                override fun refetchCurrentSource(): Long = 2L
                override fun applyContinuity(
                    action: VodTimelineContinuityAction,
                    target: VodAutoSourceCandidate,
                    startPositionMs: Long,
                ) = Unit
                override fun requireUserConfirm(reason: String) = Unit
                override fun requireUserConfirm(reason: String, failure: VodFatalFailure) {
                    captured = failure
                }
                override fun reportFatal(reason: String) = Unit
                override fun reportFatal(reason: String, failure: VodFatalFailure) {
                    captured = failure
                }
            }
            val onlyCandidate = VodAutoSourceCandidate(
                siteKey = "ikanbot",
                providerId = "p1",
                sourceId = "s1",
                mediaUrl = "https://media.example.test/1.m3u8",
                matchStatus = VodMatchStatus.EXACT_MATCH,
                qualityKey = VodQualityKey("ikanbot", "p1"),
            )
            val store = com.livetv.android.domain.vod.InMemoryVodSourceQualityStore(clockMs = { 0L })
            val controller = VodPlaybackFailoverController(
                selector = com.livetv.android.domain.vod.VodAutoSourceSelector(store),
                qualityStore = store,
                surface = surface,
                clockMs = { 0L },
            )
            controller.beginPlayback(onlyCandidate, listOf(onlyCandidate))
            controller.onPlaybackError(
                VodPlaybackErrorContext(
                    error = VodSiteError.Timeout(stage),
                    trigger = VodPlaybackSwitchTrigger.FIRST_FRAME_FAILED,
                    positionMs = 0L,
                    newDurationMs = null,
                    timelineEvidenceVerified = true,
                    nowMs = 0L,
                    generation = controller.currentGeneration(),
                ),
            )
            return requireNotNull(captured)
        }

        val mediaFailure = runTimeout(VodRequestStage.MEDIA)
        val resolveFailure = runTimeout(VodRequestStage.RESOLVE)
        assertEquals("media_timeout", mediaFailure.causeClass)
        assertEquals("network_timeout", resolveFailure.causeClass)
        assertFalse(mediaFailure.reason.contains("EXACT_MATCH"))
        assertFalse(resolveFailure.reason.contains("EXACT_MATCH"))

        val stringsXml = File("src/main/res/values/strings.xml").readText(Charsets.UTF_8)
        assertTrue(stringsXml.contains("<string name=\"vod_error_reason_timeout\">视频起播超时</string>"))
        assertTrue(stringsXml.contains("<string name=\"vod_error_reason_network_timeout\">网络请求超时</string>"))
        assertFalse(stringsXml.contains("EXACT_MATCH"))
    }
}
