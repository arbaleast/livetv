package com.livetv.android.webplayer

import android.webkit.WebResourceResponse
import com.livetv.android.domain.logging.LogSanitizer
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.logging.AppLogSinkFactory
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

/**
 * CCTV 静态核心脚本/WASM 内存缓存准入策略（纯 Kotlin，可纯 JVM 单测）。
 *
 * 严格遵循零核心侵入与合规边界：
 * - 仅缓存官方静态播放器脚本（`.js`）、WebAssembly（`.wasm`）与样式表（`.css`）；
 * - 绝不缓存 HTML 主文档、鉴权/时间/配置接口（`.json` / `time.tv.cctv.com` / `vdnx.live.cntv.cn`）或媒体流切片。
 */
internal object CctvWebStaticCachePolicy {

    private val ALLOWED_HOSTS = setOf(
        "js.player.cntv.cn",
        "player.cntv.cn",
        "r.img.cctvpic.com",
    )

    private val CORE_SCRIPT_MARKERS = listOf(
        "liveplayer.js",
        "liveplayer_controls.js",
        "live.worker.js",
        "swfobject.js",
        "zepto.min.js",
        "jquery-1.7.2.min.js",
        "configtool",
    )

    fun isCacheableStaticAsset(method: String?, host: String?, path: String?): Boolean {
        if (!method.equals("GET", ignoreCase = true)) return false
        val h = host?.trim()?.lowercase().orEmpty()
        if (h !in ALLOWED_HOSTS) return false
        val p = path?.trim()?.lowercase()?.substringBefore('?')?.substringBefore('#').orEmpty()
        if (p.isEmpty() || p.endsWith("/")) return false
        if (p.endsWith(".wasm")) return true
        if (!p.endsWith(".js")) return false
        return CORE_SCRIPT_MARKERS.any { marker -> p.contains(marker) }
    }

    fun mimeTypeForPath(path: String?): String {
        val p = path?.trim()?.lowercase()?.substringBefore('?')?.substringBefore('#').orEmpty()
        return when {
            p.endsWith(".wasm") -> "application/wasm"
            p.endsWith(".css") -> "text/css"
            else -> "application/javascript"
        }
    }
}

/**
 * 进程内 CCTV 静态核心资源（JS/WASM/CSS）纯内存 LRU 缓存。
 *
 * - `shouldInterceptRequest` 仅调用纯内存只读接口 [getIfPresent]：命中立即返回，未命中立即返回 `null`
 *   交由 Chromium 原生 HTTP/2 网络栈并行拉取，彻底消除拦截线程同步网络阻塞；
 * - 空闲预热通过 [prefetchAsync] 在后台线程池异步预拉取白名单核心资源并写入内存缓存。
 */
internal object CctvWebStaticResourceCache {

    private val logSink get() = AppLogSinkFactory.create()
    private const val MAX_CACHE_BYTES = 16 * 1024 * 1024
    internal const val MAX_ENTRY_BYTES = 4 * 1024 * 1024
    private const val ENTRY_TTL_MS = 15 * 60 * 1000L
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 5_000

    private data class CachedEntry(
        val mimeType: String,
        val bytes: ByteArray,
        val fetchedAtMs: Long,
    )

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, CachedEntry>(16, 0.75f, true) {}
    private var totalCacheBytes = 0
    private val inFlightUrls = ConcurrentHashMap.newKeySet<String>()
    private val hitCounter = AtomicLong(0L)
    private val missCounter = AtomicLong(0L)

    val hitCount: Long
        get() = hitCounter.get()

    val missCount: Long
        get() = missCounter.get()

    fun getIfPresent(
        url: String,
        method: String?,
        host: String?,
        path: String?,
    ): WebResourceResponse? {
        if (!CctvWebStaticCachePolicy.isCacheableStaticAsset(method, host, path)) return null
        return getIfPresent(url)
    }

    fun getIfPresent(url: String): WebResourceResponse? {
        val entry = getCachedEntryIfPresent(url) ?: return null
        return buildResponse(entry.mimeType, entry.bytes)
    }

    internal fun getCachedBytesIfPresent(url: String): Pair<String, ByteArray>? {
        val entry = getCachedEntryIfPresent(url) ?: return null
        return entry.mimeType to entry.bytes
    }

    private fun getCachedEntryIfPresent(url: String): CachedEntry? {
        val now = System.currentTimeMillis()
        val cached = synchronized(cacheLock) {
            val existing = cache[url]
            if (existing != null && now - existing.fetchedAtMs <= ENTRY_TTL_MS) {
                existing
            } else {
                if (existing != null) {
                    cache.remove(url)
                    totalCacheBytes = (totalCacheBytes - existing.bytes.size).coerceAtLeast(0)
                }
                null
            }
        }
        return if (cached != null) {
            hitCounter.incrementAndGet()
            cached
        } else {
            missCounter.incrementAndGet()
            null
        }
    }

    fun prefetchAsync(
        urls: List<String>,
        executor: Executor,
        fetcher: (String) -> ByteArray? = { targetUrl -> fetchBytes(targetUrl) },
    ) {
        urls.forEach { rawUrl ->
            val url = rawUrl.trim()
            if (url.isEmpty()) return@forEach
            val uri = runCatching { URI(url) }.getOrNull() ?: return@forEach
            val host = uri.host
            val path = uri.rawPath
            if (!CctvWebStaticCachePolicy.isCacheableStaticAsset("GET", host, path)) return@forEach

            val now = System.currentTimeMillis()
            val alreadyFresh = synchronized(cacheLock) {
                val existing = cache[url]
                existing != null && now - existing.fetchedAtMs <= ENTRY_TTL_MS
            }
            if (alreadyFresh || !inFlightUrls.add(url)) return@forEach

            runCatching {
                executor.execute {
                    try {
                        val bytes = fetcher(url) ?: return@execute
                        if (bytes.isEmpty() || bytes.size > MAX_ENTRY_BYTES) return@execute
                        val mimeType = CctvWebStaticCachePolicy.mimeTypeForPath(path)
                        putEntry(url, CachedEntry(mimeType = mimeType, bytes = bytes, fetchedAtMs = System.currentTimeMillis()))
                    } finally {
                        inFlightUrls.remove(url)
                    }
                }
            }.onFailure {
                inFlightUrls.remove(url)
            }
        }
    }

    private fun putEntry(url: String, entry: CachedEntry) {
        if (entry.bytes.size > MAX_ENTRY_BYTES) return
        synchronized(cacheLock) {
            cache.remove(url)?.let { previous ->
                totalCacheBytes = (totalCacheBytes - previous.bytes.size).coerceAtLeast(0)
            }
            cache[url] = entry
            totalCacheBytes += entry.bytes.size
            val iterator = cache.entries.iterator()
            while (totalCacheBytes > MAX_CACHE_BYTES && iterator.hasNext()) {
                val eldest = iterator.next()
                totalCacheBytes = (totalCacheBytes - eldest.value.bytes.size).coerceAtLeast(0)
                iterator.remove()
            }
        }
    }

    fun clear() {
        synchronized(cacheLock) {
            cache.clear()
            totalCacheBytes = 0
        }
    }

    internal fun resetStatsForTest() {
        hitCounter.set(0L)
        missCounter.set(0L)
    }

    private fun buildResponse(mimeType: String, bytes: ByteArray): WebResourceResponse =
        WebResourceResponse(
            mimeType,
            "utf-8",
            200,
            "OK",
            mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "public, max-age=900",
            ),
            ByteArrayInputStream(bytes),
        )

    private fun fetchBytes(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as? HttpURLConnection) ?: return null
            conn.instanceFollowRedirects = true
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.requestMethod = "GET"
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val contentLength = conn.contentLength
            if (contentLength > MAX_ENTRY_BYTES) return null

            conn.inputStream.use { input ->
                val buffer = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_ENTRY_BYTES) return null
                    out.write(buffer, 0, read)
                }
                val bytes = out.toByteArray()
                bytes.takeIf { it.isNotEmpty() }
            }
        } catch (t: Throwable) {
            logSink.d(LogTag.WEB_CACHE) {
                "static cache prefetch failed url=${LogSanitizer.sanitizeUrl(url)} err=${t.javaClass.simpleName}"
            }
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
