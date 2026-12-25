package com.livetv.android.ui.mobile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.livetv.android.util.HeroFrameCachePolicy
import com.livetv.android.util.HeroAmbientBlurPolicy
import com.livetv.android.util.HeroFrameVisualPolicy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * 手机首页 Hero 的尾帧缓存：内存 1–2 帧 + 私有 cacheDir 磁盘 LRU。
 *
 * 所有文件 I/O 与 Bitmap 编解码都运行在 [io]；主线程只读取已解码的内存帧。
 * 任何损坏、OOM、磁盘不可写异常都静默降级为 null，由首页回退 Phase 3A 渐变底。
 */
class HeroFrameCache(
    context: Context,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val policy = HeroFrameCachePolicy
    private val directory = File(context.cacheDir, HeroFrameCachePolicy.CACHE_DIR)
    private val memory = LruCache<String, Bitmap>(MEMORY_ENTRIES)
    private val ambientMemory = LruCache<String, Bitmap>(MEMORY_ENTRIES)

    /** 仅供主线程读取内存帧，不做任何磁盘操作。 */
    fun peek(channelId: String): Bitmap? =
        memory.get(channelId)?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }

    /** 仅供主线程读取氛围图：来自已缓存帧的纯 Kotlin 降采样 + 多轮盒式模糊。 */
    fun peekAmbient(channelId: String): Bitmap? =
        ambientMemory.get(channelId)?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }

    /** 冷启动 / 重建 ViewHolder 时异步读取磁盘帧；失败返回 null。 */
    suspend fun load(channelId: String): Bitmap? = withContext(io) {
        peek(channelId)?.let { return@withContext it }
        if (channelId.isBlank()) return@withContext null

        val fileName = policy.safeFileName(channelId)
        val metaFile = File(directory, policy.metaFileName(fileName))
        val imageFile = File(directory, fileName)
        val entry = runCatching { metaFile.readText(Charsets.UTF_8) }
            .getOrNull()
            ?.let { policy.decodeMeta(it) }
            ?: return@withContext null
        if (!policy.channelMatches(entry.channelId, channelId)) return@withContext null
        if (entry.fileName != fileName || !imageFile.exists()) return@withContext null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(imageFile.path, bounds) }.getOrNull()
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null

        val decodeOptions = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
            inSampleSize = maxOf(
                1,
                maxOf(bounds.outWidth, bounds.outHeight) / HeroFrameCachePolicy.MAX_FRAME_EDGE_PX,
            )
        }
        val bitmap = runCatching { BitmapFactory.decodeFile(imageFile.path, decodeOptions) }
            .getOrNull()
            ?: return@withContext null
        if (bitmap.width <= 0 || bitmap.height <= 0) {
            runCatching { bitmap.recycle() }
            return@withContext null
        }

        val analysis = policy.analyzeFrame(bitmap.width, bitmap.height) { x, y -> bitmap.getPixel(x, y) }
        if (!policy.isValidFrame(analysis)) {
            runCatching { bitmap.recycle() }
            return@withContext null
        }
        memory.put(channelId, bitmap)
        bitmap
    }

    /**
     * 读取有效缓存帧并生成极小氛围图：只保留冷暖光晕，不显示清晰文字/台标/人脸。
     * 结果在内存复用；磁盘帧读取与像素生成都运行在 [io]。
     */
    suspend fun loadAmbient(channelId: String): Bitmap? = withContext(io) {
        peekAmbient(channelId)?.let { return@withContext it }
        val frame = load(channelId) ?: return@withContext null
        val ambient = runCatching {
            HeroAmbientBlurPolicy.ambientBlur(
                width = frame.width,
                height = frame.height,
                getPixel = { x, y -> frame.getPixel(x, y) },
            )
        }.getOrNull() ?: return@withContext null
        val bitmap = runCatching {
            Bitmap.createBitmap(ambient.pixels, ambient.width, ambient.height, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return@withContext null
        if (bitmap.width <= 0 || bitmap.height <= 0) {
            runCatching { bitmap.recycle() }
            return@withContext null
        }
        ambientMemory.put(channelId, bitmap)
        bitmap
    }

    /**
     * 保存一帧。无效帧（全黑 / 单色）直接返回 false，绝不覆盖该频道已有历史帧。
     * 成功落盘后更新内存缓存并异步执行 LRU 裁剪。
     */
    suspend fun save(channelId: String, source: Bitmap): Boolean = withContext(io) {
        if (channelId.isBlank() || source.isRecycled || source.width <= 0 || source.height <= 0) {
            return@withContext false
        }
        // 先裁掉播放 Surface 自带的 pillarbox / letterbox，再把纯净视频画面缩到缓存尺寸。
        val crop = HeroFrameVisualPolicy.detectCrop(source.width, source.height) { x, y ->
            val color = source.getPixel(x, y)
            val r = color shr 16 and 0xFF
            val g = color shr 8 and 0xFF
            val b = color and 0xFF
            r < HeroFrameVisualPolicy.NEAR_BLACK_CHANNEL &&
                g < HeroFrameVisualPolicy.NEAR_BLACK_CHANNEL &&
                b < HeroFrameVisualPolicy.NEAR_BLACK_CHANNEL
        }
        val cropped = crop?.let {
            runCatching {
                Bitmap.createBitmap(source, it.left, it.top, it.width, it.height)
            }.getOrNull()
        }
        try {
            val cropSource = cropped ?: source
            val scale = minOf(
                1f,
                HeroFrameCachePolicy.MAX_FRAME_EDGE_PX.toFloat() / maxOf(cropSource.width, cropSource.height),
            )
            val targetWidth = maxOf(1, (cropSource.width * scale).toInt())
            val targetHeight = maxOf(1, (cropSource.height * scale).toInt())
            val scaled = runCatching {
                Bitmap.createScaledBitmap(cropSource, targetWidth, targetHeight, true)
            }.getOrNull() ?: return@withContext false

            val analysis = policy.analyzeFrame(scaled.width, scaled.height) { x, y -> scaled.getPixel(x, y) }
            if (!policy.isValidFrame(analysis)) {
                runCatching { scaled.recycle() }
                return@withContext false
            }

            val fileName = policy.safeFileName(channelId)
            val imageFile = File(directory, fileName)
            val metaFile = File(directory, policy.metaFileName(fileName))
            val imageTmp = File(directory, policy.temporaryFileName(fileName))
            val metaTmp = File(directory, policy.temporaryFileName(policy.metaFileName(fileName)))
            val entry = HeroFrameCachePolicy.CacheEntry(
                fileName = fileName,
                channelId = channelId,
                sizeBytes = 0L,
                lastModifiedMs = System.currentTimeMillis(),
            )

            val written = runCatching {
                if (!directory.exists() && !directory.mkdirs()) throw IOException("hero frame cache dir unavailable")
                imageTmp.outputStream().use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, HeroFrameCachePolicy.JPEG_QUALITY, out)
                }
                val bytes = imageTmp.length()
                if (bytes <= 0L) throw IOException("hero frame encode failed")
                metaTmp.writeText(
                    policy.encodeMeta(entry.copy(sizeBytes = bytes)),
                    Charsets.UTF_8,
                )
                if (imageFile.exists() && !imageFile.delete()) throw IOException("old hero frame locked")
                if (metaFile.exists() && !metaFile.delete()) throw IOException("old hero meta locked")
                if (!imageTmp.renameTo(imageFile)) throw IOException("hero frame rename failed")
                if (!metaTmp.renameTo(metaFile)) throw IOException("hero meta rename failed")
                bytes
            }.getOrNull()

            if (written == null) {
                runCatching { imageTmp.delete() }
                runCatching { metaTmp.delete() }
                runCatching { scaled.recycle() }
                return@withContext false
            }
            memory.put(channelId, scaled)
            ambientMemory.remove(channelId)
            pruneLocked()
            return@withContext true
        } finally {
            // cropped 只是中间产物；scaled 已交由内存缓存持有，绝不在此释放。
            runCatching { cropped?.recycle() }
        }
    }

    /** 显式清理某频道，用于频道一致性校验失败或用户主动清除。 */
    suspend fun clear(channelId: String) = withContext(io) {
        memory.remove(channelId)
        ambientMemory.remove(channelId)
        val fileName = policy.safeFileName(channelId)
        runCatching { File(directory, fileName).delete() }
        runCatching { File(directory, policy.metaFileName(fileName)).delete() }
    }

    /** 清理全部首页 Hero 尾帧磁盘缓存（严格跳过 `.tmp` 原子写入文件）并同步清空两个内存 LRU。 */
    fun clearAll() {
        memory.evictAll()
        ambientMemory.evictAll()
        if (!directory.isDirectory) return
        runCatching {
            directory.listFiles()?.forEach { file ->
                if (file.isFile && !file.name.endsWith(".tmp")) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    private suspend fun pruneLocked() = withContext(io) {
        if (!directory.exists()) return@withContext
        val files = runCatching { directory.listFiles()?.filter { it.isFile } }
            .getOrNull() ?: return@withContext
        val names = files.map { it.name }.toSet()
        val entries = files
            .filter { it.name.endsWith(HeroFrameCachePolicy.META_SUFFIX) }
            .mapNotNull { file ->
                runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
                    ?.let { policy.decodeMeta(it) }
            }
            .filter { it.fileName in names }
        val retained = policy.pruneToLimit(entries)
        val retainedNames = retained.map { it.fileName }.toSet()
        val retainedAll = retainedNames + retainedNames.map { policy.metaFileName(it) }
        val orphaned = policy.orphanFiles(names.toList(), retainedNames.toList())
        (files.map { it.name } - retainedAll + orphaned)
            .distinct()
            .forEach { name -> runCatching { File(directory, name).delete() } }
    }

    private companion object {
        const val MEMORY_ENTRIES = 2
    }
}
