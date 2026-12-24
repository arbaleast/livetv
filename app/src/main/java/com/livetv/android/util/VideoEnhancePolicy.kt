package com.livetv.android.util

/**
 * 播放器实时画质增强档位。
 *
 * - [OFF]：完全关闭，`ExoPlayer` 不挂载任何 `VideoEffect`（保留原生 `SurfaceView api=3` 硬件直出与系统 PQ/SR）。
 * - [STANDARD]：Anime4K `Restore_CNN_M + Upscale_CNN_x2_M`（17 Pass；PKG110 历史手测参考值 360p ~7.9ms / 540p ~15.4ms，非可复现基准）。
 * - [STRONG]：Anime4K `Restore_CNN_L + Upscale_CNN_x2_M`（18 Pass；PKG110 历史手测参考值 360p ~11.5ms / 540p ~21.9ms，非可复现基准）。
 * - [FILM]：真人影视向 FSR1（EASU + RCAS）：720p 及以下优先 2x，1080p 走 1x RCAS；
 *   与 CNN 档位共用 HDR / 失败回退状态契约。
 */
enum class VideoEnhanceMode(val storageValue: String) {
    OFF("off"),
    STANDARD("standard"),
    STRONG("strong"),
    FILM("film"),
    ;

    fun next(): VideoEnhanceMode = when (this) {
        OFF -> STANDARD
        STANDARD -> STRONG
        STRONG -> FILM
        FILM -> OFF
    }

    companion object {
        fun fromStorageValue(raw: String?): VideoEnhanceMode =
            entries.firstOrNull { it.storageValue == raw } ?: OFF
    }
}

enum class VideoEnhanceStatus {
    OFF,
    ACTIVE_STANDARD,
    ACTIVE_STRONG,
    ACTIVE_FILM,
    BYPASSED_HIGH_RES,
}

/**
 * 实时 CNN 超分策略判定（纯 Kotlin，无 Android/Media3 依赖）。
 */
object VideoEnhancePolicy {

    private const val BYPASS_MIN_LONG_EDGE = 1920
    private const val BYPASS_MIN_SHORT_EDGE = 1080
    private const val FOUR_X_MAX_LONG_EDGE = 960
    private const val FOUR_X_MAX_SHORT_EDGE = 480
    private const val FILM_MAX_LONG_EDGE = 1280
    private const val FILM_MAX_SHORT_EDGE = 720

    /**
     * 仅当档位非 [VideoEnhanceMode.OFF] 时，才在播放器启动阶段挂载 VideoEffect；
     * [VideoEnhanceMode.OFF] 启动期绝对不调用 `setVideoEffects(...)`，防止把原生 `api=3` 降级为 `api=1` EGL。
     */
    fun shouldApplyOnPlayerStart(mode: VideoEnhanceMode): Boolean =
        mode != VideoEnhanceMode.OFF

    /**
     * 长边 `>= 1920` 或短边 `>= 1080` 的 `1080p` 高清源，以及无效尺寸，自动直通跳过
     * 2x CNN 推理，避免浪费 GPU 算力。按长短边归一化，避免竖屏 `720×1280` 因高度
     * 达到 1080 被误判为 1080p。
     */
    fun shouldBypassForSource(width: Int, height: Int): Boolean =
        if (width <= 0 || height <= 0) {
            true
        } else {
            val longEdge = maxOf(width, height)
            val shortEdge = minOf(width, height)
            longEdge >= BYPASS_MIN_LONG_EDGE || shortEdge >= BYPASS_MIN_SHORT_EDGE
        }

    /**
     * 真人档 FSR1 的直通边界：只跳过超过 1080p 的源；1080p 本身走 1x RCAS，
     * 由更高分辨率的源继续放大没有收益。
     */
    fun shouldBypassForFilmSource(width: Int, height: Int): Boolean =
        if (width <= 0 || height <= 0) {
            true
        } else {
            val longEdge = maxOf(width, height)
            val shortEdge = minOf(width, height)
            longEdge > BYPASS_MIN_LONG_EDGE || shortEdge > BYPASS_MIN_SHORT_EDGE
        }

    /** 按当前档位选择真实直通边界。 */
    fun shouldBypassForMode(
        mode: VideoEnhanceMode,
        width: Int,
        height: Int,
    ): Boolean = when (mode) {
        VideoEnhanceMode.OFF -> false
        VideoEnhanceMode.FILM -> shouldBypassForFilmSource(width, height)
        VideoEnhanceMode.STANDARD,
        VideoEnhanceMode.STRONG,
        -> shouldBypassForSource(width, height)
    }

    /** 返回当前源尺寸下画质增强引擎的实际生效状态。 */
    fun resolveStatus(mode: VideoEnhanceMode, inputWidth: Int, inputHeight: Int): VideoEnhanceStatus =
        when (mode) {
            VideoEnhanceMode.OFF -> VideoEnhanceStatus.OFF
            VideoEnhanceMode.STANDARD ->
                if (shouldBypassForSource(inputWidth, inputHeight)) VideoEnhanceStatus.BYPASSED_HIGH_RES
                else VideoEnhanceStatus.ACTIVE_STANDARD
            VideoEnhanceMode.STRONG ->
                if (shouldBypassForSource(inputWidth, inputHeight)) VideoEnhanceStatus.BYPASSED_HIGH_RES
                else VideoEnhanceStatus.ACTIVE_STRONG
            VideoEnhanceMode.FILM ->
                if (shouldBypassForFilmSource(inputWidth, inputHeight)) VideoEnhanceStatus.BYPASSED_HIGH_RES
                else VideoEnhanceStatus.ACTIVE_FILM
        }

    /** 将 MIME 类型映射为简短编码名称。 */
    fun formatCodecLabel(mimeType: String?): String = when (mimeType?.lowercase()) {
        "video/avc" -> "H.264"
        "video/hevc" -> "H.265"
        "video/av01" -> "AV1"
        "video/x-vnd.on2.vp9", "video/vp9" -> "VP9"
        else -> mimeType?.substringAfter('/')?.uppercase() ?: "未知"
    }

    /**
     * 长边 `<= 960` 且短边 `<= 480` 的 `<= 480p` 低清源（如 640×360、854×480，以及
     * 竖屏 360×640、480×854）在显示尺寸允许时启用两级级联 4x 超分，其余源走单级
     * 2x 超分。
     *
     * @param displayLongEdgePx 显示设备长边像素上限；提供后 4x 输出长边不得超过该值。
     * @param displayShortEdgePx 显示设备短边像素上限；提供后 4x 输出短边不得超过该值。
     */
    fun shouldUse4xForSource(
        width: Int,
        height: Int,
        displayLongEdgePx: Int? = null,
        displayShortEdgePx: Int? = null,
    ): Boolean {
        val longEdge = maxOf(width, height)
        val shortEdge = minOf(width, height)
        if (longEdge !in 1..FOUR_X_MAX_LONG_EDGE || shortEdge !in 1..FOUR_X_MAX_SHORT_EDGE) return false
        val outputLongEdge = longEdge * 4
        val outputShortEdge = shortEdge * 4
        if (displayLongEdgePx != null && displayLongEdgePx > 0 && outputLongEdge > displayLongEdgePx) {
            return false
        }
        if (displayShortEdgePx != null && displayShortEdgePx > 0 && outputShortEdge > displayShortEdgePx) {
            return false
        }
        return true
    }

    /**
     * 真人档是否启用 2x FSR1（EASU + RCAS）。仅在源不超过 720p、且 2x 输出
     * 不超过显示尺寸时启用；1080p 源由调用方走 1x RCAS。
     */
    fun shouldUseFilm2xForSource(
        width: Int,
        height: Int,
        displayLongEdgePx: Int? = null,
        displayShortEdgePx: Int? = null,
    ): Boolean {
        if (width <= 0 || height <= 0) return false
        val longEdge = maxOf(width, height)
        val shortEdge = minOf(width, height)
        if (longEdge > FILM_MAX_LONG_EDGE || shortEdge > FILM_MAX_SHORT_EDGE) return false
        val outputLongEdge = longEdge * 2
        val outputShortEdge = shortEdge * 2
        if (displayLongEdgePx != null && displayLongEdgePx > 0 && outputLongEdge > displayLongEdgePx) {
            return false
        }
        if (displayShortEdgePx != null && displayShortEdgePx > 0 && outputShortEdge > displayShortEdgePx) {
            return false
        }
        return true
    }

    /** 返回当前源尺寸下画质增强引擎的放大倍数（1 / 2 / 4）；真人档为 1x / 2x。 */
    fun scaleFactorForSource(
        mode: VideoEnhanceMode,
        width: Int,
        height: Int,
        displayLongEdgePx: Int? = null,
        displayShortEdgePx: Int? = null,
    ): Int {
        if (mode == VideoEnhanceMode.OFF) return 1
        if (mode == VideoEnhanceMode.FILM) {
            if (shouldBypassForFilmSource(width, height)) return 1
            return if (shouldUseFilm2xForSource(width, height, displayLongEdgePx, displayShortEdgePx)) 2 else 1
        }
        if (shouldBypassForSource(width, height)) {
            return 1
        }
        return if (shouldUse4xForSource(width, height, displayLongEdgePx, displayShortEdgePx)) 4 else 2
    }

    /** 返回对应档位 2x 预编译 Shader 清单的 assets 路径；[VideoEnhanceMode.OFF] 返回 `null`。 */
    fun shaderAssetPath(mode: VideoEnhanceMode): String? = when (mode) {
        VideoEnhanceMode.OFF -> null
        VideoEnhanceMode.STANDARD -> "shaders/a4k_standard.passes"
        VideoEnhanceMode.STRONG -> "shaders/a4k_strong.passes"
        VideoEnhanceMode.FILM -> null
    }

    /** 返回对应档位 4x 预编译 Shader 清单的 assets 路径；[VideoEnhanceMode.OFF] 返回 `null`。 */
    fun shader4xAssetPath(mode: VideoEnhanceMode): String? = when (mode) {
        VideoEnhanceMode.OFF -> null
        VideoEnhanceMode.STANDARD -> "shaders/a4k_standard_4x.passes"
        VideoEnhanceMode.STRONG -> "shaders/a4k_strong_4x.passes"
        VideoEnhanceMode.FILM -> null
    }
}
