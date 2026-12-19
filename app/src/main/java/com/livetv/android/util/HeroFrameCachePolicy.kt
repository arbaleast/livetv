package com.livetv.android.util

import java.security.MessageDigest
import kotlin.math.max

/**
 * 手机首页 Hero 尾帧缓存的纯 Kotlin 策略。
 *
 * 不依赖 Android / View / Bitmap：文件名映射、容量裁剪、像素有效性判定与频道一致性
 * 都在这里完成，方便 JVM 单测直接覆盖。Android 侧只负责取像素和文件 I/O。
 */
object HeroFrameCachePolicy {

    /** 对齐设计文档：每频道一张，最近 30 个频道，磁盘上限 2 MB。 */
    const val MAX_ENTRIES = 30
    const val MAX_CACHE_BYTES = 2L * 1024L * 1024L

    /** 缓存帧长边上限与 JPEG 质量。 */
    const val MAX_FRAME_EDGE_PX = 640
    const val JPEG_QUALITY = 75

    /** 缓存目录（相对 context.cacheDir）与文件名后缀。 */
    const val CACHE_DIR = "hero_frames"
    const val IMAGE_SUFFIX = ".jpg"
    const val TEMP_SUFFIX = ".tmp"
    const val META_SUFFIX = ".meta"

    /** 首帧稳定后的轻量基准抓帧延迟；退场补抓的最近一次节流间隔。 */
    const val BASELINE_CAPTURE_DELAY_MS = 2_500L
    const val CAPTURE_THROTTLE_MS = 1_000L

    /** 近黑判定阈值：沿用现有过渡尾帧的 12/255 口径。 */
    private const val NEAR_BLACK_CHANNEL = 12
    private const val DARK_SCENE_LUMA = 18
    private const val NEAR_BLACK_RATIO_LIMIT = 0.995f
    private const val COLOR_BUCKET_SHIFT = 4

    private const val HEX = "0123456789abcdef"

    /** 缓存条目元数据，供 LRU 与总容量裁剪使用。 */
    data class CacheEntry(
        val fileName: String,
        val channelId: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
    )

    /** 像素采样结果，供调用方记录日志与单测断言。 */
    data class FrameAnalysis(
        val sampleCount: Int,
        val averageLuma: Float,
        val nearBlackRatio: Float,
        val distinctColorBuckets: Int,
        val hasBrightPixel: Boolean,
    )

    /** 将任意 channelId 确定性映射为安全文件名，避免路径穿越、分隔符与非法字符。 */
    fun safeFileName(channelId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(channelId.toByteArray(Charsets.UTF_8))
        return "frame_${digest.joinToString("") { byte -> byte.toHex() }}$IMAGE_SUFFIX"
    }

    fun temporaryFileName(fileName: String): String = fileName + TEMP_SUFFIX

    fun metaFileName(fileName: String): String = fileName + META_SUFFIX

    /** 校验文件名是否仍在安全命名空间内。 */
    fun isSafeFileName(fileName: String): Boolean {
        if (fileName.isEmpty() || fileName.startsWith(".")) return false
        if (fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) return false
        val base = when {
            fileName.endsWith(IMAGE_SUFFIX) -> fileName.removeSuffix(IMAGE_SUFFIX)
            fileName.endsWith(TEMP_SUFFIX) -> fileName.removeSuffix(TEMP_SUFFIX)
            else -> return false
        }
        if (!base.startsWith("frame_")) return false
        val digest = base.removePrefix("frame_")
        if (digest.length != 64) return false
        return digest.all { it in '0'..'9' || it in 'a'..'f' }
    }

    /**
     * 按最近写入时间（LRU）裁剪条目：先限制条目数，再限制总字节数。
     * 同一毫秒内按文件名排序，保证结果确定可测。
     */
    fun pruneToLimit(entries: List<CacheEntry>): List<CacheEntry> {
        val ordered = entries.sortedWith(
            compareByDescending<CacheEntry> { it.lastModifiedMs }
                .thenBy { it.fileName },
        )
        val kept = ArrayList<CacheEntry>(minOf(MAX_ENTRIES, ordered.size))
        var totalBytes = 0L
        for (entry in ordered) {
            if (kept.size >= MAX_ENTRIES) break
            if (totalBytes + entry.sizeBytes > MAX_CACHE_BYTES && kept.isNotEmpty()) continue
            kept += entry
            totalBytes += entry.sizeBytes
        }
        return kept
    }

    /** 找出没有对应已保留图片的临时文件与孤立元数据文件。 */
    fun orphanFiles(allFileNames: List<String>, retainedImageNames: List<String>): List<String> {
        val retained = retainedImageNames.toSet()
        return allFileNames.filter { name ->
            when {
                // 临时文件永不保留：成功的写入已原子改名为正式图片，残留即为孤儿。
                name.endsWith(TEMP_SUFFIX) -> true
                name.endsWith(META_SUFFIX) ->
                    name.removeSuffix(META_SUFFIX) !in retained
                else -> false
            }
        }
    }

    /**
     * 对缩图采样像素做亮度/色彩离散度判定。
     *
     * 仅剔除全黑、近黑无细节与单一纯色异常帧；暗场夜景只要存在少量高亮像素
     * 且颜色离散度足够，仍然放行。
     */
    fun analyzeFrame(
        width: Int,
        height: Int,
        pixelAt: (x: Int, y: Int) -> Int,
    ): FrameAnalysis {
        if (width <= 0 || height <= 0) {
            return FrameAnalysis(0, 0f, 1f, 0, false)
        }
        val steps = 5
        var sum = 0L
        var nearBlack = 0
        var bright = 0
        var sampleCount = 0
        val buckets = HashSet<Int>()
        for (iy in 0 until steps) {
            val y = scaledSampleCoordinate(iy, steps, height)
            for (ix in 0 until steps) {
                val x = scaledSampleCoordinate(ix, steps, width)
                val color = pixelAt(x, y)
                val r = color shr 16 and 0xFF
                val g = color shr 8 and 0xFF
                val b = color and 0xFF
                val luma = (r * 299 + g * 587 + b * 114) / 1000f
                sum += luma.toLong()
                if (r < NEAR_BLACK_CHANNEL && g < NEAR_BLACK_CHANNEL && b < NEAR_BLACK_CHANNEL) {
                    nearBlack++
                }
                if (maxOf(r, g, b) >= NEAR_BLACK_CHANNEL) bright++
                buckets += (r shr COLOR_BUCKET_SHIFT) shl 8 or
                    ((g shr COLOR_BUCKET_SHIFT) shl 4) or
                    (b shr COLOR_BUCKET_SHIFT)
                sampleCount++
            }
        }
        return FrameAnalysis(
            sampleCount = sampleCount,
            averageLuma = sum.toFloat() / sampleCount,
            nearBlackRatio = nearBlack.toFloat() / sampleCount,
            distinctColorBuckets = buckets.size,
            hasBrightPixel = bright > 0,
        )
    }

    fun isValidFrame(analysis: FrameAnalysis): Boolean {
        if (analysis.sampleCount == 0) return false
        if (!analysis.hasBrightPixel) return false
        if (analysis.distinctColorBuckets <= 1) return false
        if (analysis.averageLuma < 2f) return false
        // 近全黑且几乎无色彩层次：未出画 / 切台黑屏，拒绝覆盖健康历史帧。
        return !(analysis.nearBlackRatio >= NEAR_BLACK_RATIO_LIMIT &&
            analysis.averageLuma < DARK_SCENE_LUMA &&
            analysis.distinctColorBuckets < 4)
    }

    /** 展示时严格校验缓存帧所属频道，杜绝切台后张冠李戴。 */
    fun channelMatches(cachedChannelId: String?, currentChannelId: String?): Boolean {
        if (cachedChannelId.isNullOrBlank() || currentChannelId.isNullOrBlank()) return false
        return cachedChannelId == currentChannelId
    }

    /** 编码 sidecar：文件名|channelId 十六进制|时间戳|字节数。 */
    fun encodeMeta(entry: CacheEntry): String = listOf(
        entry.fileName,
        entry.channelId.toByteArray(Charsets.UTF_8).toHex(),
        entry.lastModifiedMs.toString(),
        entry.sizeBytes.toString(),
    ).joinToString("|")

    /** 损坏 / 被截断 / 文件名不安全的 sidecar 一律返回 null，由调用方静默降级。 */
    fun decodeMeta(raw: String?): CacheEntry? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split('|')
        if (parts.size != 4) return null
        val fileName = parts[0]
        if (!isSafeFileName(fileName) || !fileName.endsWith(IMAGE_SUFFIX)) return null
        val channelId = runCatching { decodeHex(parts[1]) }.getOrNull() ?: return null
        if (channelId.isBlank()) return null
        val writtenAt = parts[2].toLongOrNull() ?: return null
        val size = parts[3].toLongOrNull() ?: return null
        if (writtenAt < 0L || size <= 0L) return null
        return CacheEntry(fileName, channelId, size, writtenAt)
    }

    private fun scaledSampleCoordinate(index: Int, steps: Int, size: Int): Int {
        val fraction = 0.18f + 0.64f * index / (steps - 1)
        return (fraction * size).toInt().coerceIn(0, size - 1)
    }

    private fun Byte.toHex(): String {
        val value = this.toInt() and 0xFF
        return "${HEX[value shr 4]}${HEX[value and 0x0F]}"
    }

    private fun ByteArray.toHex(): String = joinToString("") { it.toHex() }

    private fun decodeHex(value: String): String? {
        if (value.isEmpty() || value.length % 2 != 0) return null
        val bytes = ByteArray(value.length / 2)
        for (i in bytes.indices) {
            val hi = HEX.indexOf(value[i * 2].lowercaseChar())
            val lo = HEX.indexOf(value[i * 2 + 1].lowercaseChar())
            if (hi < 0 || lo < 0) return null
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return String(bytes, Charsets.UTF_8)
    }

    /** 保留给测试校验舍入边界的辅助函数，不参与实际裁剪。 */
    internal fun scaledDimension(source: Int, maxEdge: Int): Int {
        if (source <= 0) return 1
        val scale = minOf(1f, maxEdge.toFloat() / source.toFloat())
        return max(1, (source * scale).toInt())
    }
}
