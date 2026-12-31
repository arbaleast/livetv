package com.livetv.android.media

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import com.livetv.android.player.AdAudioDetector
import com.livetv.android.player.AdAudioSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * R-03 回归：广告音频检测的 worker 生命周期与原生对象释放顺序。
 *
 * 纯 JVM 用阻塞 detector 模拟原生 `processPcm16k` 进行中，
 * 断言主线程 release 不等待 worker、reset 不与 process 重叠、release 后不派发迟到信号。
 */
class AdAudioTapProcessorLifecycleTest {

    private class BlockingDetector(
        private val returnSignal: AdAudioSignal? = AdAudioSignal("ad-keyword", 0.95f, true, 1L),
    ) : AdAudioDetector {
        val processStarted = CountDownLatch(1)
        val allowProcessToFinish = CountDownLatch(1)
        val processReturned = CountDownLatch(1)
        val resetObserved = CountDownLatch(1)
        val released = CountDownLatch(1)

        val processCount = AtomicInteger(0)
        val resetCount = AtomicInteger(0)
        val releaseCount = AtomicInteger(0)
        val releaseDuringProcess = AtomicBoolean(false)
        val resetDuringProcess = AtomicBoolean(false)

        @Volatile
        private var inProcess = false

        override fun processPcm16k(samples: FloatArray): AdAudioSignal? {
            processCount.incrementAndGet()
            inProcess = true
            processStarted.countDown()
            while (allowProcessToFinish.count > 0L) {
                try {
                    allowProcessToFinish.await()
                } catch (_: InterruptedException) {
                    // 模拟 native 推理不可被 Java 中断，必须等本次推理返回
                }
            }
            inProcess = false
            processReturned.countDown()
            return returnSignal
        }

        override fun reset() {
            if (inProcess) resetDuringProcess.set(true)
            resetCount.incrementAndGet()
            resetObserved.countDown()
        }

        override fun release() {
            if (inProcess) releaseDuringProcess.set(true)
            releaseCount.incrementAndGet()
            released.countDown()
        }
    }

    private fun createProcessor(
        detector: AdAudioDetector,
        onSignal: (AdAudioSignal) -> Unit = {},
    ): AdAudioTapProcessor {
        val processor = AdAudioTapProcessor(detector, onSignal)
        val format = AudioFormat(16_000, 1, C.ENCODING_PCM_16BIT)
        assertEquals(format, processor.configure(format))
        processor.setEnabled(true)
        return processor
    }

    private fun feedSamples(processor: AdAudioTapProcessor, sampleCount: Int = 1_600) {
        val input = ByteBuffer.allocateDirect(sampleCount * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until sampleCount) {
            input.putShort((i % 1_000).toShort())
        }
        input.flip()
        processor.queueInput(input)
        processor.getOutput().clear()
    }

    @Test
    fun `release returns on caller thread and detector release waits for process return`() {
        val detector = BlockingDetector()
        val processor = createProcessor(detector)
        try {
            feedSamples(processor)
            assertTrue("worker must enter processPcm16k", detector.processStarted.await(5, TimeUnit.SECONDS))

            val startedAt = System.nanoTime()
            processor.release()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

            assertTrue("release must not block on worker, took ${elapsedMs}ms", elapsedMs < 1_000)
            assertEquals("detector must still be in process", 1L, detector.processReturned.count)
            assertEquals("detector release must wait for the worker", 0, detector.releaseCount.get())

            detector.allowProcessToFinish.countDown()
            assertTrue("worker finally must release detector", detector.released.await(5, TimeUnit.SECONDS))
            assertEquals(1, detector.releaseCount.get())
            assertFalse("detector.release must not overlap processPcm16k", detector.releaseDuringProcess.get())
        } finally {
            detector.allowProcessToFinish.countDown()
            processor.release()
        }
    }

    @Test
    fun `flush during process sets pending reset executed by worker after process returns`() {
        val detector = BlockingDetector()
        val processor = createProcessor(detector)
        try {
            feedSamples(processor)
            assertTrue(detector.processStarted.await(5, TimeUnit.SECONDS))
            val resetsBeforeFlush = detector.resetCount.get()

            processor.flush()

            assertEquals(
                "flush must not call detector.reset on the caller thread",
                resetsBeforeFlush,
                detector.resetCount.get(),
            )
            assertEquals(1L, detector.processReturned.count)

            detector.allowProcessToFinish.countDown()
            assertTrue("worker must execute pending reset", detector.resetObserved.await(5, TimeUnit.SECONDS))
            assertEquals(0L, detector.processReturned.count)
            assertFalse("detector.reset must not overlap processPcm16k", detector.resetDuringProcess.get())
        } finally {
            detector.allowProcessToFinish.countDown()
            processor.release()
        }
    }

    @Test
    fun `signal produced after release is not dispatched`() {
        val delivered = AtomicInteger(0)
        val detector = BlockingDetector()
        val processor = createProcessor(detector) { delivered.incrementAndGet() }
        try {
            feedSamples(processor)
            assertTrue(detector.processStarted.await(5, TimeUnit.SECONDS))

            processor.release()
            detector.allowProcessToFinish.countDown()
            assertTrue(detector.released.await(5, TimeUnit.SECONDS))
            assertEquals(1, detector.processCount.get())
            assertEquals("late signal after release must be dropped", 0, delivered.get())
        } finally {
            detector.allowProcessToFinish.countDown()
            processor.release()
        }
    }

    @Test
    fun `resetForPlayback drops in-flight stale signal and next generation still notifies`() {
        val delivered = AtomicInteger(0)
        val nextGenerationSignal = CountDownLatch(1)
        val detector = BlockingDetector()
        val processor = createProcessor(detector) {
            delivered.incrementAndGet()
            nextGenerationSignal.countDown()
        }
        try {
            feedSamples(processor)
            assertTrue(detector.processStarted.await(5, TimeUnit.SECONDS))

            processor.resetForPlayback()
            detector.allowProcessToFinish.countDown()
            assertTrue(
                "worker must execute pending reset after process returns",
                detector.resetObserved.await(5, TimeUnit.SECONDS),
            )
            assertEquals(
                "old generation signal after reset must be dropped",
                0,
                delivered.get(),
            )
            assertEquals(1L, nextGenerationSignal.count)

            feedSamples(processor)
            assertTrue(
                "new generation signal must still be delivered",
                nextGenerationSignal.await(5, TimeUnit.SECONDS),
            )
            assertEquals(1, delivered.get())
        } finally {
            detector.allowProcessToFinish.countDown()
            processor.release()
        }
    }

    @Test
    fun `resetForPlayback after release is a no-op and detector releases once`() {
        val detector = BlockingDetector()
        val processor = createProcessor(detector)
        try {
            processor.release()
            processor.resetForPlayback()
            assertTrue(detector.released.await(5, TimeUnit.SECONDS))
            assertEquals(1, detector.releaseCount.get())
        } finally {
            detector.allowProcessToFinish.countDown()
            processor.release()
        }
    }
}
