package com.livetv.android.util

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hero 环境色氛围模糊的纯 Kotlin 策略。
 *
 * 不依赖 Android / Bitmap / View：调用方只传入宽高与取色闭包，先做区域平均降采样，
 * 再做多轮可分离横纵盒式模糊，得到用于氛围背景的低频色块，便于 JVM 单测直接覆盖。
 */
object HeroAmbientBlurPolicy {

    /** 降采样长边默认上限。 */
    const val DEFAULT_LONGEST_EDGE = 44

    /** 默认模糊轮数与半径。 */
    const val DEFAULT_ROUNDS = 3
    const val DEFAULT_RADIUS = 3

    /** 下限钳制：避免退化成 0 尺寸或完全不模糊。 */
    const val MIN_LONGEST_EDGE = 8
    const val MIN_BLUR_ROUNDS = 1
    const val MIN_BLUR_RADIUS = 1

    /** 防御性上限：避免极端入参导致超长循环。 */
    const val MAX_BLUR_ROUNDS = 16

    /** 模糊后的氛围帧，pixels 为行优先 ARGB IntArray。 */
    data class AmbientFrame(
        val width: Int,
        val height: Int,
        val pixels: IntArray,
    )

    /**
     * 区域平均降采样到长边 <= [longestEdge]（保持宽高比，尺寸至少 1），再做 [rounds]
     * 轮可分离横纵盒式模糊。alpha 随各通道一起被平均保留；0/负宽高返回 null。
     */
    fun ambientBlur(
        width: Int,
        height: Int,
        getPixel: (x: Int, y: Int) -> Int,
        longestEdge: Int = DEFAULT_LONGEST_EDGE,
        rounds: Int = DEFAULT_ROUNDS,
        radius: Int = DEFAULT_RADIUS,
    ): AmbientFrame? {
        if (width <= 0 || height <= 0) return null

        val edge = max(MIN_LONGEST_EDGE, longestEdge)
        val blurRounds = rounds.coerceIn(MIN_BLUR_ROUNDS, MAX_BLUR_ROUNDS)
        val sourceLongEdge = max(width, height)
        // 半径超过长边时等价于整行/整列平均，钳到长边即可，避免 x + radius 溢出。
        val blurRadius = min(max(MIN_BLUR_RADIUS, radius), sourceLongEdge)

        val scale = min(1f, edge.toFloat() / sourceLongEdge.toFloat())
        val outWidth = max(1, min(edge, (width * scale).roundToInt()))
        val outHeight = max(1, min(edge, (height * scale).roundToInt()))

        var current = areaDownsample(width, height, getPixel, outWidth, outHeight)
        repeat(blurRounds) {
            val horizontal = boxBlurHorizontal(current, outWidth, outHeight, blurRadius)
            val vertical = boxBlurVertical(horizontal, outWidth, outHeight, blurRadius)
            current = vertical
        }
        return AmbientFrame(outWidth, outHeight, current)
    }

    private fun areaDownsample(
        width: Int,
        height: Int,
        getPixel: (x: Int, y: Int) -> Int,
        outWidth: Int,
        outHeight: Int,
    ): IntArray {
        val out = IntArray(outWidth * outHeight)
        for (oy in 0 until outHeight) {
            val y0 = oy * height / outHeight
            val y1 = (oy + 1) * height / outHeight
            for (ox in 0 until outWidth) {
                val x0 = ox * width / outWidth
                val x1 = (ox + 1) * width / outWidth
                var sumA = 0L
                var sumR = 0L
                var sumG = 0L
                var sumB = 0L
                var count = 0
                for (y in y0 until y1) {
                    for (x in x0 until x1) {
                        val color = getPixel(x, y)
                        sumA += color ushr 24
                        sumR += (color shr 16) and 0xFF
                        sumG += (color shr 8) and 0xFF
                        sumB += color and 0xFF
                        count++
                    }
                }
                out[oy * outWidth + ox] = if (count > 0) {
                    pack(
                        (sumA / count).toInt(),
                        (sumR / count).toInt(),
                        (sumG / count).toInt(),
                        (sumB / count).toInt(),
                    )
                } else {
                    getPixel(min(x0, width - 1), min(y0, height - 1))
                }
            }
        }
        return out
    }

    private fun boxBlurHorizontal(src: IntArray, w: Int, h: Int, radius: Int): IntArray {
        val dst = IntArray(src.size)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var sumA = 0L
                var sumR = 0L
                var sumG = 0L
                var sumB = 0L
                var count = 0
                val from = max(0, x - radius)
                val to = min(w - 1, x + radius)
                for (nx in from..to) {
                    val color = src[row + nx]
                    sumA += color ushr 24
                    sumR += (color shr 16) and 0xFF
                    sumG += (color shr 8) and 0xFF
                    sumB += color and 0xFF
                    count++
                }
                dst[row + x] = pack(
                    (sumA / count).toInt(),
                    (sumR / count).toInt(),
                    (sumG / count).toInt(),
                    (sumB / count).toInt(),
                )
            }
        }
        return dst
    }

    private fun boxBlurVertical(src: IntArray, w: Int, h: Int, radius: Int): IntArray {
        val dst = IntArray(src.size)
        for (x in 0 until w) {
            for (y in 0 until h) {
                var sumA = 0L
                var sumR = 0L
                var sumG = 0L
                var sumB = 0L
                var count = 0
                val from = max(0, y - radius)
                val to = min(h - 1, y + radius)
                for (ny in from..to) {
                    val color = src[ny * w + x]
                    sumA += color ushr 24
                    sumR += (color shr 16) and 0xFF
                    sumG += (color shr 8) and 0xFF
                    sumB += color and 0xFF
                    count++
                }
                dst[y * w + x] = pack(
                    (sumA / count).toInt(),
                    (sumR / count).toInt(),
                    (sumG / count).toInt(),
                    (sumB / count).toInt(),
                )
            }
        }
        return dst
    }

    private fun pack(a: Int, r: Int, g: Int, b: Int): Int =
        (a shl 24) or (r shl 16) or (g shl 8) or b
}
