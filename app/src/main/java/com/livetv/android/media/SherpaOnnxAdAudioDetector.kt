package com.livetv.android.media

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.model.AdAudioDetector
import com.livetv.android.domain.model.AdAudioSignal
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 基于 `sherpa-onnx` 中文流式 KWS 的端侧广告语音检测器。
 *
 * 严格遵循 Fail-Closed 降级原则：
 * - 延迟在 `livetv-ad-audio` 后台线程初始化原生库与模型；
 * - 若原生库加载异常或 `assets/ad_kws/` 缺少模型权重文件，自动静默降级为关闭，绝不抛出异常。
 */
class SherpaOnnxAdAudioDetector(
    context: Context,
    private val nowMsProvider: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val logSink: LogSink = NoOpLogSink,
) : AdAudioDetector {

    private val appContext = context.applicationContext
    private val initialized = AtomicBoolean(false)
    private val degraded = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val nativeLock = Any()

    private var spotter: KeywordSpotter? = null
    private var stream: OnlineStream? = null

    override fun processPcm16k(samples: FloatArray): AdAudioSignal? {
        if (samples.isEmpty() || degraded.get() || released.get()) return null
        synchronized(nativeLock) {
            if (degraded.get() || released.get()) return null
            ensureInitialized()
            val activeSpotter = spotter ?: return null
            val activeStream = stream ?: return null

            return try {
                val startNs = System.nanoTime()
                activeStream.acceptWaveform(samples, SAMPLE_RATE_16K)
                while (activeSpotter.isReady(activeStream)) {
                    activeSpotter.decode(activeStream)
                }
                val result = activeSpotter.getResult(activeStream)
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                if (elapsedMs > SLOW_INFERENCE_MS) {
                    logSink.w(LogTag.AD_KWS) { "KWS inference slow ms=$elapsedMs samples=${samples.size}" }
                }
                val keyword = result.keyword.trim()
                if (keyword.isNotEmpty()) {
                    activeSpotter.reset(activeStream)
                    val isStrong = keyword in STRONG_A_KEYWORDS
                    logSink.i(LogTag.AD_KWS) { "KWS hit keyword=$keyword strong=$isStrong ms=$elapsedMs" }
                    AdAudioSignal(
                        keyword = keyword,
                        score = if (isStrong) STRONG_SCORE else WEAK_SCORE,
                        isSpeech = true,
                        timestampMs = nowMsProvider(),
                    )
                } else {
                    null
                }
            } catch (t: Throwable) {
                logSink.w(LogTag.AD_KWS, t) { "KWS inference failed, degrading silently" }
                degradeSilently()
                null
            }
        }
    }

    override fun reset() {
        if (released.get()) return
        synchronized(nativeLock) {
            if (released.get() || degraded.get()) return
            val activeSpotter = spotter ?: return
            val activeStream = stream ?: return
            runCatching { activeSpotter.reset(activeStream) }
        }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        synchronized(nativeLock) {
            degraded.set(true)
            runCatching { stream?.release() }
            runCatching { spotter?.release() }
            stream = null
            spotter = null
        }
    }

    private fun ensureInitialized() {
        synchronized(nativeLock) {
            if (initialized.get() || degraded.get() || released.get()) return
            if (!initialized.compareAndSet(false, true)) return

            try {
                val assetFiles = appContext.assets.list(ASSET_DIR)?.toSet().orEmpty()
                val required = listOf(ENCODER_FILE, DECODER_FILE, JOINER_FILE, TOKENS_FILE, KEYWORDS_FILE)
                if (!required.all { it in assetFiles }) {
                    logSink.i(LogTag.AD_KWS) { "ad_kws model assets incomplete, degrading silently to disabled" }
                    degradeSilently()
                    return
                }
                val tokensTxt = readAssetText(TOKENS_FILE)
                val keywordsTxt = readAssetText(KEYWORDS_FILE)
                when (val validation = AdKwsKeywordsValidator.validate(tokensTxt, keywordsTxt)) {
                    AdKwsKeywordsValidator.Result.Accepted -> Unit
                    is AdKwsKeywordsValidator.Result.Rejected -> {
                        logSink.e(LogTag.AD_KWS) {
                            "ad_kws keywords validation failed line=${validation.lineNumber} " +
                                "token=${validation.token ?: "<blank>"} reason=${validation.reason}, " +
                                "degrading silently to disabled"
                        }
                        degradeSilently()
                        return
                    }
                }
                val config = KeywordSpotterConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE_16K, featureDim = 80),
                    modelConfig = OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(
                            encoder = "$ASSET_DIR/$ENCODER_FILE",
                            decoder = "$ASSET_DIR/$DECODER_FILE",
                            joiner = "$ASSET_DIR/$JOINER_FILE",
                        ),
                        tokens = "$ASSET_DIR/$TOKENS_FILE",
                        numThreads = 2,
                        debug = false,
                    ),
                    keywordsFile = "$ASSET_DIR/$KEYWORDS_FILE",
                    keywordsScore = 1.5f,
                    keywordsThreshold = 0.25f,
                )
                val createdSpotter = KeywordSpotter(appContext.assets, config)
                val createdStream = createdSpotter.createStream("")
                spotter = createdSpotter
                stream = createdStream
                logSink.i(LogTag.AD_KWS) { "sherpa-onnx KWS initialized" }
            } catch (t: Throwable) {
                logSink.w(LogTag.AD_KWS, t) { "sherpa-onnx KWS init failed, degrading silently" }
                degradeSilently()
            }
        }
    }

    private fun readAssetText(fileName: String): String =
        appContext.assets.open("$ASSET_DIR/$fileName")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }

    private fun degradeSilently() {
        synchronized(nativeLock) {
            degraded.set(true)
            runCatching { stream?.release() }
            runCatching { spotter?.release() }
            stream = null
            spotter = null
        }
    }

    companion object {
        private const val SAMPLE_RATE_16K = 16_000
        private const val SLOW_INFERENCE_MS = 30L
        private const val ASSET_DIR = "ad_kws"
        private const val ENCODER_FILE = "encoder.onnx"
        private const val DECODER_FILE = "decoder.onnx"
        private const val JOINER_FILE = "joiner.onnx"
        private const val TOKENS_FILE = "tokens.txt"
        private const val KEYWORDS_FILE = "keywords.txt"
        private const val STRONG_SCORE = 0.90f
        private const val WEAK_SCORE = 0.60f

        private val STRONG_A_KEYWORDS = setOf(
            "立即下单",
            "立即抢购",
            "拨打热线",
            "免费领取",
            "限时特惠",
            "扫码购买",
            "买一送一",
            "限时秒杀",
            "点击下方链接",
            "赶紧抢购",
        )
    }
}
