package com.livetv.android.util

/**
 * 超分管线无法进入 CNN 处理时的原因。
 */
enum class VideoEnhanceBypassReason {
    /** 输出为 HDR，当前 SDR 模型不处理。 */
    HDR_UNSUPPORTED,

    /** 源分辨率已达到策略直通阈值。 */
    HIGH_RESOLUTION,

    /** 目标输出或中间纹理超过设备 GL 最大纹理尺寸。 */
    MAX_TEXTURE_SIZE,

    /** 着色器资源加载失败。 */
    SHADER_LOAD_FAILED,

    /** 着色器编译、链接或 FBO 创建失败。 */
    GL_INIT_FAILED,

    /** 帧渲染阶段失败。 */
    GL_RENDER_FAILED,
}

enum class VideoEnhanceRuntimeStatus {
    OFF,
    INITIALIZING,
    ACTIVE,
    BYPASSED,
    FAILED_FALLBACK,
}

/**
 * 超分管线的真实运行态，与用户选择的 [VideoEnhanceMode] 分离。
 *
 * 只有实际处理过至少一帧视频后才会进入 [VideoEnhanceRuntimeStatus.ACTIVE]。
 */
data class VideoEnhanceRuntimeState(
    val status: VideoEnhanceRuntimeStatus,
    val reason: VideoEnhanceBypassReason? = null,
    val inputWidth: Int = 0,
    val inputHeight: Int = 0,
    val outputWidth: Int = 0,
    val outputHeight: Int = 0,
    val scale: Int = 1,
) {
    val isActive: Boolean
        get() = status == VideoEnhanceRuntimeStatus.ACTIVE

    val hasDimensions: Boolean
        get() = inputWidth > 0 && inputHeight > 0 && outputWidth > 0 && outputHeight > 0

    companion object {
        val OFF: VideoEnhanceRuntimeState =
            VideoEnhanceRuntimeState(status = VideoEnhanceRuntimeStatus.OFF)

        val INITIALIZING: VideoEnhanceRuntimeState =
            VideoEnhanceRuntimeState(status = VideoEnhanceRuntimeStatus.INITIALIZING)

        fun active(
            inputWidth: Int,
            inputHeight: Int,
            outputWidth: Int,
            outputHeight: Int,
            scale: Int,
        ): VideoEnhanceRuntimeState = VideoEnhanceRuntimeState(
            status = VideoEnhanceRuntimeStatus.ACTIVE,
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            outputWidth = outputWidth,
            outputHeight = outputHeight,
            scale = scale,
        )

        fun bypassed(
            reason: VideoEnhanceBypassReason,
            inputWidth: Int = 0,
            inputHeight: Int = 0,
            outputWidth: Int = inputWidth,
            outputHeight: Int = inputHeight,
        ): VideoEnhanceRuntimeState = VideoEnhanceRuntimeState(
            status = VideoEnhanceRuntimeStatus.BYPASSED,
            reason = reason,
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            outputWidth = outputWidth,
            outputHeight = outputHeight,
        )

        fun failedFallback(
            reason: VideoEnhanceBypassReason,
            inputWidth: Int = 0,
            inputHeight: Int = 0,
            outputWidth: Int = inputWidth,
            outputHeight: Int = inputHeight,
        ): VideoEnhanceRuntimeState = VideoEnhanceRuntimeState(
            status = VideoEnhanceRuntimeStatus.FAILED_FALLBACK,
            reason = reason,
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            outputWidth = outputWidth,
            outputHeight = outputHeight,
        )
    }
}

/**
 * 解析处于 [VideoEnhanceRuntimeStatus.INITIALIZING] 时的暂态直通原因。
 *
 * Media3 在源格式未变化时可能不会重发输入格式回调；例如 1080p HDR 在运行中由 OFF
 * 切到 ON，此时 effect 尚未进入 shader configure，但输入格式缓存仍可证明源是 HDR。
 * HDR 必须优先于分辨率判定，避免把 HDR 直通误报为 [VideoEnhanceBypassReason.HIGH_RESOLUTION]。
 */
fun VideoEnhanceRuntimeState.resolveInitializingBypass(
    inputWidth: Int,
    inputHeight: Int,
    inputIsHdr: Boolean,
    mode: VideoEnhanceMode = VideoEnhanceMode.STANDARD,
): VideoEnhanceRuntimeState {
    if (status != VideoEnhanceRuntimeStatus.INITIALIZING) return this
    val reason = when {
        inputIsHdr -> VideoEnhanceBypassReason.HDR_UNSUPPORTED
        inputWidth > 0 &&
            inputHeight > 0 &&
            VideoEnhancePolicy.shouldBypassForMode(mode, inputWidth, inputHeight) ->
            VideoEnhanceBypassReason.HIGH_RESOLUTION
        else -> return this
    }
    return VideoEnhanceRuntimeState.bypassed(
        reason = reason,
        inputWidth = inputWidth,
        inputHeight = inputHeight,
    )
}

/**
 * 运行态状态机。GL 线程回调经宿主切回主线程后写入本对象；关闭后忽略迟到回调。
 */
class VideoEnhanceRuntimeTracker {

    var state: VideoEnhanceRuntimeState = VideoEnhanceRuntimeState.OFF
        private set

    fun onModeSelected(mode: VideoEnhanceMode) {
        state = if (mode == VideoEnhanceMode.OFF) {
            VideoEnhanceRuntimeState.OFF
        } else {
            VideoEnhanceRuntimeState.INITIALIZING
        }
    }

    fun onInitialize() {
        if (state.status != VideoEnhanceRuntimeStatus.OFF) {
            state = VideoEnhanceRuntimeState.INITIALIZING
        }
    }

    fun onEffectState(reported: VideoEnhanceRuntimeState) {
        if (state.status == VideoEnhanceRuntimeStatus.OFF) return
        if (reported.status == VideoEnhanceRuntimeStatus.OFF) return
        state = reported
    }

    fun onBypassed(reason: VideoEnhanceBypassReason, inputWidth: Int, inputHeight: Int) {
        if (state.status == VideoEnhanceRuntimeStatus.OFF) return
        state = VideoEnhanceRuntimeState.bypassed(
            reason = reason,
            inputWidth = inputWidth,
            inputHeight = inputHeight,
        )
    }

    fun onOff() {
        state = VideoEnhanceRuntimeState.OFF
    }
}
