package com.livetv.android.domain.vod.ui

/** 播放器左上角 ClearLogo 高度档位（纯 Kotlin）。 */
enum class VodLogoHeightTier {
    /** 宽横排单行徽标（aspectRatio >= 2.2），高 38dp / 最大宽 260dp。 */
    WIDE,

    /** 中等比例 / 双行徽标（1.4 <= aspectRatio < 2.2），高 46dp / 最大宽 240dp。 */
    MEDIUM,

    /** 近方型 / 竖排书法徽标（aspectRatio < 1.4），高 52dp / 最大宽 240dp。 */
    SQUARE,
}

/** 透明边距裁剪后的非透明内容包围盒（闭区间 left..right, top..bottom）。 */
data class VodLogoBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left + 1).coerceAtLeast(1)
    val height: Int get() = (bottom - top + 1).coerceAtLeast(1)
}

/**
 * ClearLogo 透明边距裁剪、比例分档与深色笔触自动提亮判定（纯 Kotlin，可纯 JVM 单测）。
 */
object VodTitleLogoPresentation {

    const val WIDE_ASPECT_RATIO_THRESHOLD: Double = 2.2
    const val MEDIUM_ASPECT_RATIO_THRESHOLD: Double = 1.4
    const val TRIM_ALPHA_THRESHOLD: Int = 16
    const val TRIM_PADDING_PX: Int = 2
    const val OPAQUE_ALPHA_THRESHOLD: Int = 128
    const val DARK_LUMINANCE_THRESHOLD: Double = 0.28

    /**
     * 裁掉四周透明像素（`alpha <= alphaThreshold` 视为透明），四周保留 [paddingPx] 余量防切边锯齿；
     * 若整图全透明则返回 `null`，调用方应回退纯文本标题。
     */
    fun computeTrimmedBounds(
        pixels: IntArray,
        width: Int,
        height: Int,
        alphaThreshold: Int = TRIM_ALPHA_THRESHOLD,
        paddingPx: Int = TRIM_PADDING_PX,
    ): VodLogoBounds? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                val alpha = (pixels[rowOffset + x] ushr 24) and 0xFF
                if (alpha > alphaThreshold) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < minX || maxY < minY) return null
        val pad = paddingPx.coerceAtLeast(0)
        return VodLogoBounds(
            left = (minX - pad).coerceAtLeast(0),
            top = (minY - pad).coerceAtLeast(0),
            right = (maxX + pad).coerceAtMost(width - 1),
            bottom = (maxY + pad).coerceAtMost(height - 1),
        )
    }

    fun resolveHeightTier(widthPx: Int, heightPx: Int): VodLogoHeightTier {
        if (widthPx <= 0 || heightPx <= 0) return VodLogoHeightTier.WIDE
        val aspectRatio = widthPx.toDouble() / heightPx.toDouble()
        return when {
            aspectRatio >= WIDE_ASPECT_RATIO_THRESHOLD -> VodLogoHeightTier.WIDE
            aspectRatio >= MEDIUM_ASPECT_RATIO_THRESHOLD -> VodLogoHeightTier.MEDIUM
            else -> VodLogoHeightTier.SQUARE
        }
    }

    /**
     * 对非透明像素（alpha > 128）计算平均相对亮度；
     * 若平均亮度低于 [DARK_LUMINANCE_THRESHOLD]（如黑字透明 PNG），判定为深色徽标需自动转白。
     */
    fun isDarkLogo(argbSamples: IntArray): Boolean {
        var opaqueCount = 0
        var luminanceSum = 0.0
        for (argb in argbSamples) {
            val alpha = (argb ushr 24) and 0xFF
            if (alpha <= OPAQUE_ALPHA_THRESHOLD) continue
            val r = ((argb ushr 16) and 0xFF) / 255.0
            val g = ((argb ushr 8) and 0xFF) / 255.0
            val b = (argb and 0xFF) / 255.0
            luminanceSum += 0.2126 * r + 0.7152 * g + 0.0722 * b
            opaqueCount += 1
        }
        if (opaqueCount == 0) return false
        return (luminanceSum / opaqueCount) < DARK_LUMINANCE_THRESHOLD
    }
}
