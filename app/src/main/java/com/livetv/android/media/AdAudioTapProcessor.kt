package com.livetv.android.media

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.livetv.android.domain.model.AdAudioDetector
import com.livetv.android.domain.model.AdAudioSignal
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.min

/**
 * Media3 音频旁路采样处理器：
 * - 仅对 `ENCODING_PCM_16BIT` 启用旁路拷贝，其余格式零开销透传；
 * - `queueInput()` 运行在 ExoPlayer 音频渲染线程，仅做无锁 SPSC 环形缓冲写入并原样输出 `ByteBuffer`；
 * - 独立低优先级后台线程 `livetv-ad-audio` 负责多声道混音、44.1kHz/48kHz → 16kHz 线性降采样并喂给 [AdAudioDetector]。
 */
@UnstableApi
class AdAudioTapProcessor(
    private val detector: AdAudioDetector,
    private val onSignal: (AdAudioSignal) -> Unit,
) : BaseAudioProcessor() {

    private val ringBuffer = ShortArray(RING_CAPACITY_SHORTS)
    private val writeCount = AtomicLong(0L)
    private val readCount = AtomicLong(0L)
    private val resetGeneration = AtomicInteger(0)
    private val pendingReset = AtomicBoolean(false)

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var configuredSampleRate: Int = 0

    @Volatile
    private var configuredChannelCount: Int = 0

    private val released = AtomicBoolean(false)
    private val workerStarted = AtomicBoolean(false)
    private val workerThreadLock = Any()
    private var workerThread: Thread? = null

    fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
        if (enabled) {
            ensureWorkerStarted()
        } else {
            pendingReset.set(true)
            resetGeneration.incrementAndGet()
        }
    }

    /**
     * 切台/停止时丢弃旧播放缓冲并推进代次：
     * - 仅推进代次与置位重置标记，读写指针与 detector 重置由 worker 在安全点完成；
     * - 已进入 `processPcm16k` 的旧样本结果因代次不一致被丢弃，不触发新会话静音回调；
     * - 不触碰 native 释放路径，release 后调用为安全空操作。
     */
    fun resetForPlayback() {
        if (released.get()) return
        pendingReset.set(true)
        resetGeneration.incrementAndGet()
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.channelCount <= 0 ||
            inputAudioFormat.sampleRate <= 0
        ) {
            configuredSampleRate = 0
            configuredChannelCount = 0
            return AudioFormat.NOT_SET
        }
        configuredSampleRate = inputAudioFormat.sampleRate
        configuredChannelCount = inputAudioFormat.channelCount
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val sampleRate = configuredSampleRate
        val channels = configuredChannelCount
        if (enabled && sampleRate > 0 && channels > 0) {
            val startPos = inputBuffer.position()
            val endPos = inputBuffer.limit()
            var pos = startPos
            var w = writeCount.get()
            while (pos + 1 < endPos) {
                val lo = inputBuffer.get(pos).toInt() and 0xFF
                val hi = inputBuffer.get(pos + 1).toInt()
                ringBuffer[(w and RING_MASK).toInt()] = ((hi shl 8) or lo).toShort()
                w++
                pos += 2
            }
            writeCount.lazySet(w)
        }

        val output = replaceOutputBuffer(remaining)
        output.put(inputBuffer)
        output.flip()
    }

    override fun onFlush() {
        pendingReset.set(true)
        resetGeneration.incrementAndGet()
    }

    override fun onReset() {
        configuredSampleRate = 0
        configuredChannelCount = 0
        pendingReset.set(true)
        resetGeneration.incrementAndGet()
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        enabled = false
        readCount.set(writeCount.get())
        val hasWorker = synchronized(workerThreadLock) {
            val thread = workerThread
            thread?.interrupt()
            thread != null
        }
        if (!hasWorker) {
            runCatching { detector.release() }
        }
    }

    private fun ensureWorkerStarted() {
        if (released.get() || !workerStarted.compareAndSet(false, true)) return
        synchronized(workerThreadLock) {
            if (released.get()) return
            workerThread = Thread(::workerLoop, WORKER_THREAD_NAME).apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
                start()
            }
        }
    }

    private fun workerLoop() {
        val drainBuffer = ShortArray(DRAIN_CHUNK_SHORTS)
        val monoOutBuffer = FloatArray(OUT_16K_CHUNK_CAPACITY)
        var lastResetGen = resetGeneration.get()
        var resamplePos = 0.0
        var prevMonoSample = 0.0f
        var hasPrevSample = false

        try {
            while (!released.get() && !Thread.currentThread().isInterrupted) {
                val currentGen = resetGeneration.get()
                if (pendingReset.getAndSet(false) || currentGen != lastResetGen) {
                    lastResetGen = currentGen
                    readCount.set(writeCount.get())
                    resamplePos = 0.0
                    prevMonoSample = 0.0f
                    hasPrevSample = false
                    runCatching { detector.reset() }
                }
                val processingGen = resetGeneration.get()

                if (!enabled) {
                    readCount.set(writeCount.get())
                    LockSupport.parkNanos(IDLE_PARK_NS)
                    continue
                }

                val sampleRate = configuredSampleRate
                val channels = configuredChannelCount
                if (sampleRate <= 0 || channels <= 0) {
                    LockSupport.parkNanos(IDLE_PARK_NS)
                    continue
                }

                val w = writeCount.get()
                var r = readCount.get()
                val available = w - r
                if (available <= 0) {
                    LockSupport.parkNanos(POLL_PARK_NS)
                    continue
                }
                if (available > RING_CAPACITY_SHORTS) {
                    r = w - RING_CAPACITY_SHORTS
                }
                // Align to whole frames
                val usableShorts = min(DRAIN_CHUNK_SHORTS, (w - r).toInt())
                val frameAlignedShorts = usableShorts - (usableShorts % channels)
                if (frameAlignedShorts <= 0) {
                    LockSupport.parkNanos(POLL_PARK_NS)
                    continue
                }

                for (i in 0 until frameAlignedShorts) {
                    drainBuffer[i] = ringBuffer[((r + i) and RING_MASK).toInt()]
                }
                readCount.lazySet(r + frameAlignedShorts)

                val frameCount = frameAlignedShorts / channels
                val step = sampleRate.toDouble() / TARGET_SAMPLE_RATE_HZ
                var outCount = 0

                while (resamplePos < frameCount && outCount < monoOutBuffer.size) {
                    val idx0 = resamplePos.toInt()
                    val frac = (resamplePos - idx0).toFloat()
                    val s0 = monoSampleAt(drainBuffer, idx0, channels)
                    val s1 = if (idx0 + 1 < frameCount) {
                        monoSampleAt(drainBuffer, idx0 + 1, channels)
                    } else {
                        s0
                    }
                    val base = if (idx0 == 0 && hasPrevSample && resamplePos < 1.0) {
                        prevMonoSample + (s0 - prevMonoSample) * frac
                    } else {
                        s0 + (s1 - s0) * frac
                    }
                    monoOutBuffer[outCount++] = base
                    resamplePos += step
                }
                resamplePos -= frameCount.toDouble()
                if (frameCount > 0) {
                    prevMonoSample = monoSampleAt(drainBuffer, frameCount - 1, channels)
                    hasPrevSample = true
                }

                if (outCount > 0) {
                    val pcm16k = monoOutBuffer.copyOf(outCount)
                    val signal = runCatching { detector.processPcm16k(pcm16k) }.getOrNull()
                    if (signal != null &&
                        !released.get() &&
                        resetGeneration.get() == processingGen
                    ) {
                        onSignal(signal)
                    }
                }
            }
        } finally {
            synchronized(workerThreadLock) {
                workerThread = null
            }
            runCatching { detector.release() }
        }
    }

    private fun monoSampleAt(interleaved: ShortArray, frameIdx: Int, channels: Int): Float {
        val base = frameIdx * channels
        if (channels == 1) {
            return interleaved[base] / 32768.0f
        }
        var sum = 0
        for (c in 0 until channels) {
            sum += interleaved[base + c].toInt()
        }
        return (sum.toFloat() / channels) / 32768.0f
    }

    companion object {
        private const val WORKER_THREAD_NAME = "livetv-ad-audio"
        private const val TARGET_SAMPLE_RATE_HZ = 16_000.0
        private const val RING_CAPACITY_SHORTS = 65_536 // 2^16
        private const val RING_MASK = (RING_CAPACITY_SHORTS - 1).toLong()
        private const val DRAIN_CHUNK_SHORTS = 4_096
        private const val OUT_16K_CHUNK_CAPACITY = 4_096
        private const val POLL_PARK_NS = 20_000_000L
        private const val IDLE_PARK_NS = 50_000_000L
    }
}
