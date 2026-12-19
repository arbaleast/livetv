package com.livetv.android.util

import kotlin.math.max
import kotlin.math.min

/**
 * Hero 实景帧的纯 Kotlin 视觉策略：黑边裁剪与偏上 centerCrop 矩阵计算。
 *
 * 不依赖 Android / Bitmap / View：调用方只传入尺寸与取色闭包，便于 JVM 单测覆盖。
 */
object HeroFrameVisualPolicy {

    /** 与 [HeroFrameCachePolicy] 一致的近黑通道阈值。 */
    const val NEAR_BLACK_CHANNEL = 12

    /** 单边最多裁掉 30%，避免把暗夜正常画面误裁成细条。 */
    const val MAX_CROP_FRACTION = 0.30f

    /** 宽屏扁 Hero 的垂直裁切锚点：0.28 表示从图片上方保留更多内容。 */
    const val WIDE_VERTICAL_ANCHOR = 0.28f

    private const val EDGE_DARK_RATIO = 0.92f
    private const val MIN_REMAINING_FRACTION = 0.40f
    private const val EDGE_SAMPLE_COUNT = 9

    /** 裁剪矩形，right/bottom 为开区间端点。 */
    data class CropRect(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = max(0, right - left)
        val height: Int get() = max(0, bottom - top)
    }

    /** 等比铺满后的缩放与平移，供 ImageView.MATRIX 直接使用。 */
    data class CropTransform(
        val scale: Float,
        val dx: Float,
        val dy: Float,
    )

    /**
     * 扫描四边连续近黑行列并给出安全裁剪矩形。
     *
     * 全黑帧直接放弃裁剪，交给后续黑帧有效性判定拦截；暗景中心非黑时只允许
     * 每边最多 30% 的保守裁剪，并保证剩余画面不少于 40%。
     */
    fun detectCrop(
        width: Int,
        height: Int,
        isNearBlack: (x: Int, y: Int) -> Boolean,
    ): CropRect? {
        if (width <= 0 || height <= 0) return null
        val centerX = width / 2
        val centerY = height / 2
        if (isNearBlack(centerX, centerY)) return null

        val maxHorizontal = (width * MAX_CROP_FRACTION).toInt()
        val maxVertical = (height * MAX_CROP_FRACTION).toInt()

        var left = 0
        while (left < maxHorizontal && isColumnDark(height, left, isNearBlack)) left++
        var right = width
        while (right > width - maxHorizontal && isColumnDark(height, right - 1, isNearBlack)) right--

        var top = 0
        while (top < maxVertical && isRowDark(width, top, isNearBlack)) top++
        var bottom = height
        while (bottom > height - maxVertical && isRowDark(width, bottom - 1, isNearBlack)) bottom--

        if (left == 0 && top == 0 && right == width && bottom == height) return null
        val remainingWidth = right - left
        val remainingHeight = bottom - top
        if (remainingWidth < width * MIN_REMAINING_FRACTION ||
            remainingHeight < height * MIN_REMAINING_FRACTION
        ) return null
        return CropRect(left, top, right, bottom)
    }

    /**
     * 计算 centerCrop 矩阵：视图比图片更宽时使用偏上锚点，避免横屏窄高 Hero 切头；
     * 视图更高时保持水平居中。0 尺寸返回 null，避免除零。
     */
    fun centerCropTransform(
        viewWidth: Int,
        viewHeight: Int,
        imageWidth: Int,
        imageHeight: Int,
        verticalAnchor: Float = WIDE_VERTICAL_ANCHOR,
    ): CropTransform? {
        if (viewWidth <= 0 || viewHeight <= 0 || imageWidth <= 0 || imageHeight <= 0) return null
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val imageAspect = imageWidth.toFloat() / imageHeight.toFloat()
        val scale = max(viewWidth.toFloat() / imageWidth, viewHeight.toFloat() / imageHeight)
        val scaledWidth = imageWidth * scale
        val scaledHeight = imageHeight * scale
        val dx = (viewWidth - scaledWidth) / 2f
        val anchor = if (viewAspect > imageAspect) verticalAnchor.coerceIn(0f, 1f) else 0.5f
        val dy = (viewHeight - scaledHeight) * anchor
        return CropTransform(scale, dx, dy)
    }

    private fun isColumnDark(
        height: Int,
        x: Int,
        isNearBlack: (x: Int, y: Int) -> Boolean,
    ): Boolean {
        var dark = 0
        for (i in 0 until min(EDGE_SAMPLE_COUNT, height)) {
            val y = sampleCoordinate(i, EDGE_SAMPLE_COUNT, height)
            if (isNearBlack(x, y)) dark++
        }
        val samples = min(EDGE_SAMPLE_COUNT, height)
        return samples > 0 && dark.toFloat() / samples >= EDGE_DARK_RATIO
    }

    private fun isRowDark(
        width: Int,
        y: Int,
        isNearBlack: (x: Int, y: Int) -> Boolean,
    ): Boolean {
        var dark = 0
        for (i in 0 until min(EDGE_SAMPLE_COUNT, width)) {
            val x = sampleCoordinate(i, EDGE_SAMPLE_COUNT, width)
            if (isNearBlack(x, y)) dark++
        }
        val samples = min(EDGE_SAMPLE_COUNT, width)
        return samples > 0 && dark.toFloat() / samples >= EDGE_DARK_RATIO
    }

    private fun sampleCoordinate(index: Int, steps: Int, size: Int): Int {
        if (size <= 1) return 0
        return (index.toFloat() * (size - 1) / (steps - 1)).toInt().coerceIn(0, size - 1)
    }
}
