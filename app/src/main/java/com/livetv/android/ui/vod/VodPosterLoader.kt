package com.livetv.android.ui.vod

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.ImageView
import com.livetv.android.R
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 海报隔离加载器（ui/vod，图片策略独立通道）。
 *
 * 与直播 / 播放器的网络与线程池完全隔离：独立固定线程池 + 主线程回写。取图顺序固定为
 * 内存 LRU、磁盘 LRU、网络；缓存命中同样先过 [VodUrlSafetyPolicy] 的地址校验，
 * 网络路径每跳重定向都做 HTTPS 主机校验，3xx 手动跟随且不继承任何媒体请求头。
 *
 * 自愈：磁盘条目解码失败即删除并回源；回源遇到 403 / 410 或字节无法解码则清条目并进入会话内
 * 短冷却，冷却期内不再回源，直接用占位图。任一环节失败、超大响应或离屏取消都回落占位图，
 * 绝不让半张图或空 ImageView 泄漏到界面。
 *
 * 离屏取消采用 token 标记：列表项复用时先 cancel 旧 token，回写时比对 tag，过期任务直接丢弃。
 */
class VodPosterLoader(
    private val io: ExecutorService = Executors.newFixedThreadPool(VodHostWiring.POSTER_IO_THREADS),
    private val main: Handler = Handler(Looper.getMainLooper()),
    private val placeholderRes: Int = R.drawable.vod_poster_placeholder,
) {
    private data class Token(val id: Long)

    private data class Fetched(val bytes: ByteArray?, val status: Int)

    private val tokenSeq = AtomicLong(0L)

    /**
     * 兼容入口：未传 siteKey 的旧调用方归入独立占位分区，隔离语义需由带 siteKey 的重载提供。
     * 新接线一律改用 [load] 的站点重载，避免同 URL 跨站串图。
     */
    fun load(
        url: String,
        view: ImageView,
        targetWidthPx: Int = 0,
        targetHeightPx: Int = 0,
        onResult: ((Boolean) -> Unit)? = null,
    ) = load(LEGACY_SITE_KEY, url, view, targetWidthPx, targetHeightPx, onResult)

    /**
     * 发起一次加载；调用方须在主线程调用，并在列表项回收时调用 [cancel]。
     * [siteKey] 参与海报缓存键，站点间同 URL 各自独立；[targetWidthPx] / [targetHeightPx]
     * 为卡片 2:3 目标尺寸，大于 0 时按其采样解码，否则退回按最大边长采样。
     */
    fun load(
        siteKey: String,
        url: String,
        view: ImageView,
        targetWidthPx: Int = 0,
        targetHeightPx: Int = 0,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        val token = Token(tokenSeq.incrementAndGet())
        view.setTag(token)
        if (url.isBlank() || !VodUrlSafetyPolicy.isAllowed(url)) {
            view.setImageResource(placeholderRes)
            onResult?.invoke(false)
            return
        }
        val caches = VodPosterCaches.get(view.context)
        val key = caches.cacheKey(siteKey, url)
        val cached = caches.memory.get(key)
        if (cached != null && !cached.isRecycled && cached.width >= targetWidthPx) {
            view.setImageBitmap(cached)
            onResult?.invoke(true)
            return
        }
        view.setImageResource(placeholderRes)
        io.execute {
            val outcome = runCatching { resolve(caches, url, key, targetWidthPx, targetHeightPx) }
            outcome.exceptionOrNull()?.let { error ->
                Log.w(TAG, "poster resolve failed: ${error.javaClass.simpleName}")
            }
            val bitmap = outcome.getOrNull()
            main.post {
                // tag 仍是本次 token 才回写；已被取消或复用给别的作品则丢弃本次结果。
                if (view.tag === token) {
                    if (bitmap != null) {
                        view.setImageBitmap(bitmap)
                        onResult?.invoke(true)
                    } else {
                        view.setImageResource(placeholderRes)
                        onResult?.invoke(false)
                    }
                }
            }
        }
    }

    /** 列表项离屏 / 复用时调用，使在途任务回写作废。 */
    fun cancel(view: ImageView) {
        view.setTag(null)
    }

    /** 页面销毁时关闭独立线程池，避免线程泄漏。缓存由进程级持有者保留。 */
    fun shutdown() {
        io.shutdown()
    }

    private fun resolve(caches: VodPosterCaches, url: String, key: String, tw: Int, th: Int): Bitmap? {
        var bitmap: Bitmap? = null
        val onDisk = caches.disk.get(key)
        if (onDisk != null) {
            bitmap = decodeSampled(onDisk, tw, th)
            if (bitmap == null) caches.disk.remove(key)
        }
        if (bitmap == null && !caches.cooldown.isCoolingDown(key)) {
            val fetched = fetchWithRetry(url)
            val bytes = fetched.bytes
            when {
                bytes != null -> {
                    bitmap = decodeSampled(bytes, tw, th)
                    if (bitmap != null) {
                        caches.disk.put(key, bytes)
                    } else {
                        caches.disk.remove(key)
                        caches.cooldown.markFailed(key)
                    }
                }
                fetched.status == 403 || fetched.status == 410 -> {
                    caches.disk.remove(key)
                    caches.cooldown.markFailed(key)
                }
            }
        }
        if (bitmap != null) caches.memory.put(key, bitmap)
        return bitmap
    }

    /** 逐跳校验的取图：关闭输入流以归还 JDK Keep-Alive 连接池（不调用 disconnect），每跳均过 [VodUrlSafetyPolicy]。 */
    private fun fetchChecked(url: String): Fetched {
        var current = url
        repeat(VodHostWiring.POSTER_MAX_REDIRECTS + 1) {
            if (!VodUrlSafetyPolicy.isAllowed(current)) return Fetched(null, -1)
            val connection = URL(current).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.requestMethod = "GET"
            val status = connection.responseCode
            if (status in 300..399) {
                val location = connection.getHeaderField("Location")
                runCatching { connection.inputStream.close() }
                if (location.isNullOrBlank()) return Fetched(null, status)
                // 相对重定向按当前 URL 解析成绝对地址，下一跳重新校验主机。
                current = URL(URL(current), location).toString()
                return@repeat
            }
            if (status !in 200..299) {
                runCatching { connection.errorStream?.close() }
                Log.w(TAG, "poster fetch status=$status")
                return Fetched(null, status)
            }
            return connection.inputStream.use { stream ->
                Fetched(readCapped(stream), status)
            }
        }
        return Fetched(null, -1)
    }

    /** 对瞬时 HTTP 状态与网络异常做有限重试，避免首屏因偶发失败永久停在占位图。 */
    private fun fetchWithRetry(url: String): Fetched {
        var last = Fetched(null, -1)
        repeat(MAX_FETCH_ATTEMPTS) { attempt ->
            last = try {
                fetchChecked(url)
            } catch (error: Exception) {
                Log.w(TAG, "poster fetch failed: ${error.javaClass.simpleName}")
                Fetched(null, -1)
            }
            if (last.bytes != null || (last.status != -1 && last.status !in TRANSIENT_STATUSES)) {
                return last
            }
            if (attempt < MAX_FETCH_ATTEMPTS - 1) {
                try {
                    Thread.sleep(RETRY_BACKOFF_MS * (attempt + 1))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return last
                }
            }
        }
        return last
    }

    /** 按字节上限读取，超限直接放弃，避免超大图造成 OOM。 */
    private fun readCapped(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            total += read
            if (total > VodHostWiring.POSTER_MAX_BYTES) throw IllegalStateException("poster too large")
            out.write(chunk, 0, read)
        }
        return out.toByteArray()
    }

    /** 先读边界再按 2 的幂采样；有卡片目标尺寸时保证解码结果不小于目标，否则按最大边长封顶。 */
    private fun decodeSampled(bytes: ByteArray, targetWidthPx: Int, targetHeightPx: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            if (targetWidthPx > 0 && targetHeightPx > 0) {
                while (bounds.outWidth / (sample * 2) >= targetWidthPx &&
                    bounds.outHeight / (sample * 2) >= targetHeightPx
                ) {
                    sample *= 2
                }
            } else {
                val maxEdge = maxOf(bounds.outWidth, bounds.outHeight)
                while (maxEdge / sample > VodHostWiring.POSTER_TARGET_EDGE_PX) sample *= 2
            }
            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    private companion object {
        const val TAG = "VodPosterLoader"
        const val MAX_FETCH_ATTEMPTS: Int = 2
        const val RETRY_BACKOFF_MS: Long = 250L
        val TRANSIENT_STATUSES: Set<Int> = setOf(408, 425, 429, 500, 502, 503, 504)
        const val CONNECT_TIMEOUT_MS: Int = 10_000
        const val READ_TIMEOUT_MS: Int = 10_000
        /** 旧入口的占位站点分区；仅用于尚未传入 siteKey 的遗留调用。 */
        const val LEGACY_SITE_KEY: String = "legacy-unscoped"
    }
}
