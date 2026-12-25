package com.livetv.android.util

import kotlin.math.roundToInt

/**
 * 播放页触控手势与画面比例计算的纯策略模块（无 Android 依赖，可纯 JVM 单测）。
 */
object PlayerTouchGestureMath {

    /** 画面缩放模式，与 Media3 `AspectRatioFrameLayout.RESIZE_MODE_*` 对应。 */
    enum class AspectMode {
        /** 完整适应（黑边保留原比例）。 */
        FIT,

        /** 铺满拉伸（填满屏幕无黑边）。 */
        FILL,

        /** 等比裁剪铺满（无变形无黑边）。 */
        ZOOM,
        ;

        fun next(): AspectMode = when (this) {
            FIT -> FILL
            FILL -> ZOOM
            ZOOM -> FIT
        }
    }

    /** 四边系统手势防误触死区（像素）。 */
    data class EdgeExclusionInsets(
        val leftPx: Float = 0f,
        val topPx: Float = 0f,
        val rightPx: Float = 0f,
        val bottomPx: Float = 0f,
    )

    /** 亮度最小值（OLED 夜间保底不黑屏，同时映射至 HUD 0%）。 */
    const val MIN_BRIGHTNESS = 0.01f

    /** 亮度最大值。 */
    const val MAX_BRIGHTNESS = 1.0f

    /** 当窗口亮度尚未手动设置（< 0）且无法读取系统亮度时采用的基准亮度。 */
    const val DEFAULT_BRIGHTNESS = 0.5f

    /** 满量程垂直滑动距离占视图高度的比例（60% 屏幕高度覆盖 0%~100%）。 */
    const val FULL_TRAVEL_HEIGHT_RATIO = 0.6f

    /** 左右边缘默认防误触宽度（dp）。 */
    const val EDGE_EXCLUSION_HORIZONTAL_DP = 24f

    /** 顶部边缘默认防误触高度（dp）。 */
    const val EDGE_EXCLUSION_TOP_DP = 28f

    /** 顶部存在状态栏/挖孔安全区时额外叠加的缓冲高度（dp）。 */
    const val EDGE_EXCLUSION_TOP_BUFFER_DP = 12f

    /** 底部边缘默认防误触高度（dp）。 */
    const val EDGE_EXCLUSION_BOTTOM_DP = 24f

    /**
     * 合并 `systemBars`、`displayCutout` 与 `systemGestures` 安全区后计算四边防误触死区（像素）。
     *
     * - 左 / 右：`maxOf(24dp, safeLeft / safeRight)`
     * - 顶：`maxOf(28dp, safeTop + 12dp)`
     * - 底：`maxOf(24dp, safeBottom)`
     */
    fun computeEdgeExclusionInsets(
        density: Float,
        safeLeftPx: Int = 0,
        safeTopPx: Int = 0,
        safeRightPx: Int = 0,
        safeBottomPx: Int = 0,
    ): EdgeExclusionInsets {
        val d = density.coerceAtLeast(0f)
        val minHorizontal = EDGE_EXCLUSION_HORIZONTAL_DP * d
        val minTop = EDGE_EXCLUSION_TOP_DP * d
        val topBuffer = EDGE_EXCLUSION_TOP_BUFFER_DP * d
        val minBottom = EDGE_EXCLUSION_BOTTOM_DP * d
        return EdgeExclusionInsets(
            leftPx = maxOf(minHorizontal, safeLeftPx.coerceAtLeast(0).toFloat()),
            topPx = maxOf(minTop, safeTopPx.coerceAtLeast(0).toFloat() + topBuffer),
            rightPx = maxOf(minHorizontal, safeRightPx.coerceAtLeast(0).toFloat()),
            bottomPx = maxOf(minBottom, safeBottomPx.coerceAtLeast(0).toFloat()),
        )
    }

    /** 判断触点是否落在左右边缘防误触区域（避让系统侧滑返回手势）。 */
    fun isInEdgeExclusionZone(xPx: Float, viewWidthPx: Int, edgeExclusionPx: Float): Boolean {
        if (viewWidthPx <= 0) return true
        val margin = edgeExclusionPx.coerceAtLeast(0f)
        if (margin == 0f) return false
        return xPx < margin || xPx > viewWidthPx - margin
    }

    /** 判断触点是否落在四边系统手势防误触区域（避让侧滑返回、下拉状态栏与底部手势条）。 */
    fun isInEdgeExclusionZone(
        xPx: Float,
        yPx: Float,
        viewWidthPx: Int,
        viewHeightPx: Int,
        insets: EdgeExclusionInsets,
    ): Boolean {
        if (viewWidthPx <= 0 || viewHeightPx <= 0) return true
        val left = insets.leftPx.coerceAtLeast(0f)
        val top = insets.topPx.coerceAtLeast(0f)
        val right = insets.rightPx.coerceAtLeast(0f)
        val bottom = insets.bottomPx.coerceAtLeast(0f)
        if (left > 0f && xPx < left) return true
        if (right > 0f && xPx > viewWidthPx - right) return true
        if (top > 0f && yPx < top) return true
        if (bottom > 0f && yPx > viewHeightPx - bottom) return true
        return false
    }

    /**
     * 将系统 `Settings.System.SCREEN_BRIGHTNESS` 原始整数（支持 255 / 4095 / 8191 档位）
     * 归一化至 `[MIN_BRIGHTNESS, MAX_BRIGHTNESS]`；异常值回退 [DEFAULT_BRIGHTNESS]。
     */
    fun normalizeSystemBrightness(rawValue: Int): Float {
        val normalized = when (rawValue) {
            in 0..255 -> rawValue / 255f
            in 256..4095 -> rawValue / 4095f
            in 4096..8191 -> rawValue / 8191f
            else -> DEFAULT_BRIGHTNESS
        }
        return normalized.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
    }

    /**
     * 将窗口亮度 `[MIN_BRIGHTNESS, MAX_BRIGHTNESS]` 线性映射为 HUD `0..100` 百分比，
     * 使最低亮度 `MIN_BRIGHTNESS` 对应 `0%` 并可触发下限边界震动。
     */
    fun brightnessToPercent(brightness: Float): Int {
        val clamped = brightness.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
        val span = MAX_BRIGHTNESS - MIN_BRIGHTNESS
        if (span <= 0f) return 0
        return (((clamped - MIN_BRIGHTNESS) / span) * 100f).roundToInt().coerceIn(0, 100)
    }

    /**
     * 按垂直滑动距离计算新的窗口亮度（向上滑 `deltaY < 0` 增亮，向下滑 `deltaY > 0` 变暗）。
     */
    fun adjustBrightness(currentBrightness: Float, deltaY: Float, viewHeightPx: Int): Float {
        val base = if (currentBrightness < 0f) DEFAULT_BRIGHTNESS else currentBrightness.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
        val travel = viewHeightPx * FULL_TRAVEL_HEIGHT_RATIO
        if (travel <= 0f) return base
        val delta = -deltaY / travel
        return (base + delta).coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
    }

    /**
     * 按垂直滑动距离计算连续浮点音量进度 `[0f, 1f]`（向上滑 `deltaY < 0` 增大，向下滑 `deltaY > 0` 减小）。
     */
    fun adjustVolumeFraction(currentFraction: Float, deltaY: Float, viewHeightPx: Int): Float {
        val base = currentFraction.coerceIn(0f, 1f)
        val travel = viewHeightPx * FULL_TRAVEL_HEIGHT_RATIO
        if (travel <= 0f) return base
        val delta = -deltaY / travel
        return (base + delta).coerceIn(0f, 1f)
    }

    /** 将连续浮点音量进度 `[0f, 1f]` 映射为系统整数音量档位 `0..maxVolume`。 */
    fun volumeFractionToStreamIndex(fraction: Float, maxVolume: Int): Int {
        if (maxVolume <= 0) return 0
        return (fraction.coerceIn(0f, 1f) * maxVolume).roundToInt().coerceIn(0, maxVolume)
    }

    /**
     * 按垂直滑动距离计算新的媒体音量（向上滑 `deltaY < 0` 增大，向下滑 `deltaY > 0` 减小）。
     */
    fun adjustVolume(currentVolume: Int, maxVolume: Int, deltaY: Float, viewHeightPx: Int): Int {
        if (maxVolume <= 0) return 0
        val base = currentVolume.coerceIn(0, maxVolume)
        val travel = viewHeightPx * FULL_TRAVEL_HEIGHT_RATIO
        if (travel <= 0f) return base
        val deltaSteps = (-deltaY / travel) * maxVolume
        return (base + deltaSteps).roundToInt().coerceIn(0, maxVolume)
    }

    /** 把 `[0, 1]` 比例转换为 `0..100` 整数百分比。 */
    fun toPercent(fraction: Float): Int = (fraction.coerceIn(0f, 1f) * 100f).roundToInt()
}
