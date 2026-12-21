package com.livetv.android.ui.vod

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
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
 * 海报隔离加载器（ui/vod，图片策略独立通道，P5-2A-2）。
 *
 * 与直播 / 播放器的网络与线程池完全隔离：独立固定线程池 + 主线程回写。每跳重定向都做
 * HTTPS 主机校验（复用 [VodUrlSafetyPolicy]），3xx 手动跟随且不继承任何媒体请求头；
 * 任一环节失败、超大响应或离屏取消都回落到占位图，绝不让半张图或空 ImageView 泄漏到界面。
 *
 * 离屏取消采用 token 标记：列表项复用时先 cancel 旧 token，回写时比对 tag，过期任务直接丢弃。
 */
class VodPosterLoader(
    private val io: ExecutorService = Executors.newFixedThreadPool(VodHostWiring.POSTER_IO_THREADS),
    private val main: Handler = Handler(Looper.getMainLooper()),
    private val placeholderRes: Int = R.drawable.vod_poster_placeholder,
) {
    private data class Token(val id: Long)

    private val tokenSeq = AtomicLong(0L)

    /** 发起一次加载；调用方须在主线程调用，并在列表项回收时调用 [cancel]。 */
    fun load(url: String, view: ImageView, onResult: ((Boolean) -> Unit)? = null) {
        val token = Token(tokenSeq.incrementAndGet())
        view.setTag(token)
        view.setImageResource(placeholderRes)
        if (url.isBlank()) {
            onResult?.invoke(false)
            return
        }
        io.execute {
            val bitmap = runCatching { fetchChecked(url) }.getOrNull()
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

    /** 页面销毁时关闭独立线程池，避免线程泄漏。 */
    fun shutdown() {
        io.shutdown()
    }

    /** 逐跳校验的取图：每跳都过 [VodUrlSafetyPolicy]，不跟随自动重定向。 */
    private fun fetchChecked(url: String): Bitmap? {
        var current = url
        repeat(VodHostWiring.POSTER_MAX_REDIRECTS + 1) {
            if (!VodUrlSafetyPolicy.isAllowed(current)) return null
            val connection = URL(current).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.requestMethod = "GET"
            try {
                val status = connection.responseCode
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank()) return null
                    // 相对重定向按当前 URL 解析成绝对地址，下一跳重新校验主机。
                    current = URL(URL(current), location).toString()
                    return@repeat
                }
                if (status !in 200..299) return null
                val bytes = readCapped(connection.inputStream)
                return decodeSampled(bytes)
            } finally {
                connection.disconnect()
            }
        }
        return null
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

    /** 先读边界再按 2 的幂采样，控制解码峰值内存。 */
    private fun decodeSampled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val maxEdge = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (maxEdge / sample > VodHostWiring.POSTER_TARGET_EDGE_PX) sample *= 2
        val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS: Int = 10_000
        const val READ_TIMEOUT_MS: Int = 10_000
    }
}
