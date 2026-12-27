package com.livetv.android.domain.model

/**
 * 端侧广告语音检测单次输出信号（纯 Kotlin，零 Android / Media3 依赖）。
 */
data class AdAudioSignal(
    val keyword: String?,
    val score: Float,
    val isSpeech: Boolean,
    val timestampMs: Long,
)

/**
 * 16kHz 单声道 Float PCM 音频检测器抽象。
 */
interface AdAudioDetector {
    fun processPcm16k(samples: FloatArray): AdAudioSignal?
    fun reset()
    fun release()
}

/**
 * 降级兜底空实现（模型/原生库不可用时静默关闭）。
 */
object NoOpAdAudioDetector : AdAudioDetector {
    override fun processPcm16k(samples: FloatArray): AdAudioSignal? = null
    override fun reset() = Unit
    override fun release() = Unit
}
