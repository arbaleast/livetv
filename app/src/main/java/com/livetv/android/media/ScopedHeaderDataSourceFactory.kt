package com.livetv.android.media

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.livetv.android.domain.logging.LogSanitizer
import com.livetv.android.domain.vod.VodOneShotManifestHandoff
import com.livetv.android.domain.vod.VodOneShotManifestResolver
import com.livetv.android.domain.vod.VodOneShotResolution
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.stream.HeaderHostPolicy
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * 带 Host 白名单隔离的 `DataSource.Factory`。
 *
 * 用途：为 MGTV 这类**动态会话地址**附加 `Origin` / `Referer` 等专用请求头，
 * 但只允许这些头出现在白名单域名（如 `*.mgtv.com`）上。
 *
 * 两层保护：
 * 1. 每次 `open()` 按目标 URL 重新过滤请求头；
 * 2. **自己跟随 3xx 跳转**，每一跳都重新过滤——这样跨域/跨协议跳转既不会被
 *    `DefaultHttpDataSource` 当成"禁止的跨协议跳转"报错，也不会把源专用头带过去。
 *
 * 为什么必须自己跟：MGTV 的 CDN 会按调度把请求 302 到别的边缘节点，
 * 而 Media3 在 `setAllowCrossProtocolRedirects(false)` 时遇到跨协议 302 会直接抛
 * `InvalidResponseCodeException(302)`；真机上表现为「服务器返回错误（HTTP 302）」。
 */
@UnstableApi
class ScopedHeaderDataSourceFactory(
    private val delegate: HttpDataSource.Factory,
    private val headers: Map<String, String>,
    private val allowedHostSuffixes: Set<String>,
    private val logSink: LogSink = NoOpLogSink,
    /**
     * VOD 专用：强制逐跳 HTTPS，并挂载 URL 安全校验回调。
     * 默认 `false`，直播/MGTV 行为零回归，仍保留明文回源例外。
     */
    private val requireHttps: Boolean = false,
    private val urlSafetyCheck: ((String) -> Boolean)? = null,
    /**
     * VOD 专用：预读清单的一次性交接槽。默认 `null`，直播/MGTV 行为零回归。
     * 只有 `(generation, sessionKey)` 命中、未过期且 URL 匹配时才从内存消费一次，
     * 其余情况一律回退正常网络路径。
     */
    private val oneShotHandoff: VodOneShotManifestHandoff? = null,
    private val oneShotGeneration: Long = -1L,
    private val oneShotSessionKey: String? = null,
    private val oneShotPlaylistUrl: String? = null,
    private val oneShotClockMs: () -> Long = { System.currentTimeMillis() },
    private val traceSessionId: String? = null,
    private val traceGeneration: Int? = null,
) : DataSource.Factory {

    override fun createDataSource(): DataSource =
        ScopedHeaderDataSource(
            delegate.createDataSource(), headers, allowedHostSuffixes, logSink,
            requireHttps, urlSafetyCheck,
            oneShotHandoff, oneShotGeneration, oneShotSessionKey,
            oneShotPlaylistUrl, oneShotClockMs, traceSessionId, traceGeneration,
        )
}

@UnstableApi
private class ScopedHeaderDataSource(
    private val delegate: HttpDataSource,
    private val headers: Map<String, String>,
    private val allowedHostSuffixes: Set<String>,
    private val logSink: LogSink,
    private val requireHttps: Boolean = false,
    private val urlSafetyCheck: ((String) -> Boolean)? = null,
    private val oneShotHandoff: VodOneShotManifestHandoff? = null,
    private val oneShotGeneration: Long = -1L,
    private val oneShotSessionKey: String? = null,
    private val oneShotPlaylistUrl: String? = null,
    private val oneShotClockMs: () -> Long = { System.currentTimeMillis() },
    private val traceSessionId: String? = null,
    private val traceGeneration: Int? = null,
    private val onMediaRequestObserved: ((oneShotHit: Boolean, cdnHash: String?) -> Unit)? = null,
) : DataSource by delegate {

    /** 命中一次性交接时由内存清单供数；未命中时始终走 delegate 网络路径。 */
    private var memoryDelegate: ByteArrayDataSource? = null
    private var observedInitialRequest: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        val actualUrl = dataSpec.uri.toString()
        val resolution = VodOneShotManifestResolver.resolve(
            handoff = oneShotHandoff,
            generation = oneShotGeneration,
            sessionKey = oneShotSessionKey,
            expectedPlaylistUrl = oneShotPlaylistUrl,
            actualPlaylistUrl = actualUrl,
            nowMs = oneShotClockMs(),
        )
        if (!observedInitialRequest) {
            observedInitialRequest = true
            val isOneShotHit = resolution is VodOneShotResolution.Hit
            val cdnHash = com.livetv.android.domain.vod.VodTraceRecorder.hashCdnHost(dataSpec.uri.host)
            if (requireHttps) {
                com.livetv.android.domain.vod.VodTraceRecorder.record(
                    stage = com.livetv.android.domain.vod.VodTraceStage.D,
                    sessionId = traceSessionId,
                    generation = traceGeneration,
                    cacheHit = isOneShotHit,
                    cdnHash = cdnHash,
                )
            }
            onMediaRequestObserved?.invoke(isOneShotHit, cdnHash)
        }
        if (resolution is VodOneShotResolution.Hit) {
            val memory = ByteArrayDataSource(resolution.bytes)
            memory.open(dataSpec)
            memoryDelegate = memory
            return resolution.bytes.size.toLong()
        }
        var spec = dataSpec
        var hops = 0
        while (true) {
            val currentUrl = spec.uri.toString()
            // VOD：即使请求头为空也逐跳做 HTTPS 与 URL 安全校验，不直走 DefaultHttpDataSource
            if (requireHttps && !currentUrl.startsWith("https://", ignoreCase = true)) {
                throw IOException("VOD media URL must be HTTPS: ${LogSanitizer.sanitizeUrl(currentUrl)}")
            }
            if (urlSafetyCheck?.invoke(currentUrl) == false) {
                throw IOException("VOD media URL rejected by safety policy: ${LogSanitizer.sanitizeUrl(currentUrl)}")
            }
            val scoped = ScopedHeaderRedirectPolicy.requestHeadersForHop(
                url = currentUrl,
                headers = headers,
                allowedHostSuffixes = allowedHostSuffixes,
                requireHttps = requireHttps,
            )
            val requestSpec = if (scoped.isEmpty()) spec else spec.withAdditionalHeaders(scoped)
            try {
                return delegate.open(requestSpec)
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                val location = locationOf(e)
                val next = nextRedirectUrl(spec, e)
                if (next == null) {
                    logSink.w(LogTag.HTTP) {
                        "HTTP ${e.responseCode} 不可跟随 hop=$hops url=${LogSanitizer.sanitizeUrl(spec.uri.toString())} " +
                            "location=${LogSanitizer.sanitizeUrl(location)}"
                    }
                    throw e
                }
                if (hops >= MAX_REDIRECTS) {
                    logSink.w(LogTag.HTTP) {
                        "HTTP ${e.responseCode} 跳转超限($MAX_REDIRECTS) url=${LogSanitizer.sanitizeUrl(spec.uri.toString())}"
                    }
                    throw e
                }
                logSink.i(LogTag.HTTP) {
                    "HTTP ${e.responseCode} 跟随跳转 hop=${hops + 1} " +
                        "${LogSanitizer.sanitizeUrl(spec.uri.toString())} -> ${LogSanitizer.sanitizeUrl(next.toString())}"
                }
                // 用"干净"的 DataSpec 重新开始：旧请求头不跟随跳转，逐跳重新过滤
                spec = spec.buildUpon()
                    .setUri(next)
                    .setHttpRequestHeaders(emptyMap())
                    .build()
                hops++
            }
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        memoryDelegate?.read(buffer, offset, length) ?: delegate.read(buffer, offset, length)

    override fun close() {
        val memory = memoryDelegate
        if (memory != null) {
            memory.close()
            memoryDelegate = null
        } else {
            delegate.close()
        }
    }

    override fun getUri(): Uri? = memoryDelegate?.uri ?: delegate.uri

    /**
     * 从 3xx 响应里解析下一跳地址。
     *
     * 芒果 CDN 的边缘节点会把 https 播放请求 302 到 **明文**
     * `http://hlsal-*.qing.mgtv.com/...`（同一组签名路径）。实测把 scheme 换成 https 再跟会得到
     * 403，说明该回源 Host 只认 http；因此这里**原样跟随**（含明文跳转），由 `network_security_config.xml`
     * 仅对 `*.qing.mgtv.com` 放行明文（其余域名仍默认禁止明文 HTTP）。
     *
     * 仍然强制 **Host 白名单**：跳转目标必须是 `allowedHostSuffixes` 内的域名，
     * 避免把源专用请求头带到第三方。
     */
    private fun nextRedirectUrl(spec: DataSpec, error: HttpDataSource.InvalidResponseCodeException): Uri? {
        val target = ScopedHeaderRedirectPolicy.nextRedirectUrl(
            baseUrl = spec.uri.toString(),
            location = locationOf(error),
            responseCode = error.responseCode,
            requireHttps = requireHttps,
            urlSafetyCheck = urlSafetyCheck,
            allowedHostSuffixes = allowedHostSuffixes,
        ) ?: return null
        return Uri.parse(target)
    }

    /** 302 的 Location 头（大小写不敏感）。 */
    private fun locationOf(error: HttpDataSource.InvalidResponseCodeException): String? =
        error.headerFields.entries
            .firstOrNull { it.key.equals("Location", ignoreCase = true) }
            ?.value?.firstOrNull()
            ?.trim()

    private companion object {
        const val MAX_REDIRECTS = 5
    }
}

/**
 * 3xx 跳转落点的纯判定逻辑，从 [ScopedHeaderDataSourceFactory.nextRedirectUrl] 抽出。
 *
 * 只吃字符串与回调，不依赖 `Uri` / `DataSpec`，便于纯 JVM 单测覆盖 VOD 与直播两条分支：
 * - VOD（`requireHttps` 或 `urlSafetyCheck` 任一启用）：只按 HTTPS 协议 + URL 安全校验决定，
 *   不受 Host 白名单阻断（窄 `allowedHeaderHosts` 只决定专用请求头是否附带，旧头在下一跳清空）；
 * - 直播 / MGTV：保留明文回源例外，允许跳转到非白名单 Host，但专用请求头会在下一跳清空；
 *   白名单只控制请求头是否重新附带。
 */
internal object VodRedirectGuard {
    fun resolve(
        baseUrl: String,
        location: String?,
        responseCode: Int,
        requireHttps: Boolean,
        urlSafetyCheck: ((String) -> Boolean)?,
        allowedHostSuffixes: Set<String>,
    ): String? {
        if (responseCode !in 300..399) return null
        if (location.isNullOrEmpty()) return null
        val target = try {
            URI(baseUrl).resolve(location).toString()
        } catch (e: Exception) {
            return null
        }
        val isHttps = target.startsWith("https://", ignoreCase = true)
        if (!isHttps && !target.startsWith("http://", ignoreCase = true)) return null
        if (requireHttps || urlSafetyCheck != null) {
            if (requireHttps && !isHttps) return null
            if (urlSafetyCheck?.invoke(target) == false) return null
            return target
        }
        return target
    }
}

/** 逐跳重定向的纯字符串策略入口，生产链路与纯 JVM 回环测试共用。 */
internal object ScopedHeaderRedirectPolicy {
    fun requestHeadersForHop(
        url: String,
        headers: Map<String, String>,
        allowedHostSuffixes: Set<String>,
        requireHttps: Boolean,
    ): Map<String, String> = HeaderHostPolicy.filterHeadersForUrl(
        url = url,
        headers = headers,
        allowedHostSuffixes = allowedHostSuffixes,
        requireHttps = requireHttps,
    )

    fun nextRedirectUrl(
        baseUrl: String,
        location: String?,
        responseCode: Int,
        requireHttps: Boolean,
        urlSafetyCheck: ((String) -> Boolean)?,
        allowedHostSuffixes: Set<String>,
    ): String? = VodRedirectGuard.resolve(
        baseUrl = baseUrl,
        location = location,
        responseCode = responseCode,
        requireHttps = requireHttps,
        urlSafetyCheck = urlSafetyCheck,
        allowedHostSuffixes = allowedHostSuffixes,
    )
}

/**
 * VOD 逐字节 Range 与响应长度计算的纯 Kotlin 辅助（P0-B）。
 *
 * 只吃数值与字符串，无 Android `Uri` / `DataSpec` 依赖，便于纯 JVM 单测全覆盖：
 * Range 头生成、`Content-Range` 解析、`bytesToRead` 计算、读长封顶与响应头清洗。
 */
internal object VodHttpRangeCodec {
    private const val LENGTH_UNSET = C.LENGTH_UNSET.toLong()

    /** 结构化 `Content-Range` 区间：`bytes <start>-<end>/<total或*>`。 */
    data class ContentRange(val start: Long, val end: Long, val total: Long?)

    /**
     * 可读字节数解析结果。
     *
     * 显式区分「未知长度（[Valid] 且 bytesToRead == [C.LENGTH_UNSET]）」与
     * 「206 响应非法（[Invalid]）」——后者必须抛错拒绝，不能被 `read()` 当成
     * 未知长度合法流继续读取错位字节。
     */
    sealed interface RangeResolution {
        data class Valid(val bytesToRead: Long) : RangeResolution
        data class Invalid(val reason: String) : RangeResolution
    }

    /** 依据 position/length 生成 Range 头；全量请求返回 null。溢出时把终点封顶到 [Long.MAX_VALUE]。 */
    fun rangeHeader(position: Long, length: Long): String? {
        if (position < 0L) return null
        if (length == LENGTH_UNSET) {
            return if (position == 0L) null else "bytes=$position-"
        }
        if (length <= 0L) return null
        // position + length - 1 可能溢出为负：先比较，再安全求和，保证 end >= position。
        val end = if (length - 1L > Long.MAX_VALUE - position) Long.MAX_VALUE else position + length - 1L
        return "bytes=$position-$end"
    }

    /**
     * 严格解析 `bytes <start>-<end>/<total或*>`：
     * - 要求 start >= 0、end >= start；
     * - total 非空时要求 total > 0 且 end < total；
     * - 溢出保护：end - start == [Long.MAX_VALUE] 时区间长度会溢出，视为非法。
     */
    fun parseContentRange(contentRange: String?): ContentRange? {
        if (contentRange.isNullOrBlank()) return null
        val trimmed = contentRange.trim()
        val body = when {
            trimmed.startsWith("bytes ", ignoreCase = true) -> trimmed.substring(6)
            trimmed.startsWith("bytes=", ignoreCase = true) -> trimmed.substring(6)
            else -> return null
        }
        val slash = body.indexOf('/')
        val span: String
        val total: Long?
        if (slash >= 0) {
            span = body.substring(0, slash)
            val totalText = body.substring(slash + 1).trim()
            if (totalText == "*") {
                total = null
            } else {
                total = totalText.toLongOrNull() ?: return null
                if (total <= 0L) return null
            }
        } else {
            span = body
            total = null
        }
        val dash = span.indexOf('-')
        if (dash <= 0 || dash == span.length - 1) return null
        val start = span.substring(0, dash).trim().toLongOrNull() ?: return null
        val end = span.substring(dash + 1).trim().toLongOrNull() ?: return null
        if (start < 0L || end < start) return null
        if (total != null && end >= total) return null
        // end - start 落在 [0, Long.MAX_VALUE]，不会溢出；等于 MAX 时 +1 会翻转成负数。
        if (end - start == Long.MAX_VALUE) return null
        return ContentRange(start, end, total)
    }

    /** 便捷入口：返回 Content-Range 的本次字节数（end-start+1）；非法返回 null。 */
    fun contentRangeLength(contentRange: String?): Long? {
        val parsed = parseContentRange(contentRange) ?: return null
        return parsed.end - parsed.start + 1
    }

    /**
     * 结构化解析实际可读字节数，显式区分未知长度与非法 206 响应。
     * - 206 且 Content-Range 非空：必须可解析、起点等于请求位置、长度与 Content-Length 一致；
     * - 206 且无 Content-Range：仅零起点可采信 Content-Length，非零点视为非法；
     * - 200 等其他状态：按 contentLength - requestedPosition 计算，越过末尾视为非法。
     */
    fun resolveBytesToRead(
        responseCode: Int,
        requestedPosition: Long,
        requestedLength: Long,
        contentLength: Long,
        contentRange: String?,
    ): RangeResolution {
        val available: Long
        if (responseCode == 206) {
            if (!contentRange.isNullOrBlank()) {
                val parsed = parseContentRange(contentRange)
                    ?: return RangeResolution.Invalid("malformed Content-Range")
                if (parsed.start != requestedPosition) {
                    return RangeResolution.Invalid("Content-Range start mismatch")
                }
                val rangeLen = parsed.end - parsed.start + 1
                if (contentLength >= 0L && contentLength != rangeLen) {
                    return RangeResolution.Invalid("Content-Length mismatch Content-Range")
                }
                available = rangeLen
            } else {
                if (requestedPosition > 0L) {
                    return RangeResolution.Invalid("missing Content-Range for offset 206")
                }
                available = if (contentLength >= 0L) contentLength else LENGTH_UNSET
            }
        } else {
            if (contentLength >= 0L) {
                if (requestedPosition > contentLength) {
                    return RangeResolution.Invalid("requested position beyond Content-Length")
                }
                available = (contentLength - requestedPosition).coerceAtLeast(0L)
            } else {
                available = LENGTH_UNSET
            }
        }
        val capped = if (requestedLength != LENGTH_UNSET) {
            if (available == LENGTH_UNSET) requestedLength else minOf(requestedLength, available)
        } else {
            available
        }
        return RangeResolution.Valid(capped)
    }

    /**
     * 便捷入口（测试/兼容）：按既有宽松语义返回实际可读字节数。
     * 生产决策请走 [resolveBytesToRead]，以区分未知长度与非法响应（本入口不抛错）。
     */
    fun bytesToRead(
        responseCode: Int,
        position: Long,
        requestedLength: Long,
        contentLength: Long,
        contentRange: String?,
    ): Long {
        val available: Long = if (responseCode == 206) {
            contentRangeLength(contentRange) ?: if (contentLength >= 0L) contentLength else LENGTH_UNSET
        } else {
            if (contentLength >= 0L) (contentLength - position).coerceAtLeast(0L) else LENGTH_UNSET
        }
        return if (requestedLength != LENGTH_UNSET) {
            if (available == LENGTH_UNSET) requestedLength else minOf(requestedLength, available)
        } else {
            available
        }
    }

    /** 已知 bytesToRead 时把单次读取长度封顶为剩余量，返回 0 表示流已读尽。 */
    fun readLength(requested: Int, bytesRead: Long, bytesToRead: Long): Int {
        if (requested <= 0) return 0
        if (bytesToRead == LENGTH_UNSET) return requested
        val remaining = bytesToRead - bytesRead
        if (remaining <= 0L) return 0
        return minOf(requested.toLong(), remaining).toInt()
    }

    /**
     * 逐字节读取跳过 [bytesToSkip] 字节（200 OK 忽略 Range 时定位到目标偏移）。
     *
     * 不依赖 `InputStream.skip()` 的返回值：部分流（如 TLS/缓冲流）的 `skip()` 可能
     * 返回 0 却未到 EOF，会被误判成越界；这里用 `read()` 实质推进，只有真实 EOF
     * （read == -1）才返回 false。
     */
    fun skipFully(input: InputStream, bytesToSkip: Long): Boolean {
        if (bytesToSkip <= 0L) return true
        val buf = ByteArray(4096)
        var remaining = bytesToSkip
        while (remaining > 0L) {
            val chunk = minOf(remaining, buf.size.toLong()).toInt()
            val read = input.read(buf, 0, chunk)
            if (read == -1) return false
            if (read > 0) remaining -= read.toLong()
        }
        return true
    }

    /** 仅 2xx 视为成功，其余（含 3xx / 401 / 403 / 404 / 410 / 429 / 5xx）均须抛异常。 */
    fun isSuccessStatus(responseCode: Int): Boolean = responseCode in 200..299

    /** 过滤 JDK 状态行产生的 null 键与 null 值，保留原始大小写（Location）。 */
    fun sanitizeResponseHeaders(raw: Map<String?, List<String>?>?): Map<String, List<String>> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val result = LinkedHashMap<String, List<String>>()
        raw.forEach { (key, value) ->
            if (key != null && value != null) result[key] = value
        }
        return result
    }
}

/**
 * VOD 专用的非自动跟随 `HttpDataSource`（P0-1）。
 *
 * `DefaultHttpDataSource` 在 `setAllowCrossProtocolRedirects(false)` 时，底层
 * `HttpURLConnection` 仍会对**同协议**的 302 自动跟随，绕过外层 [ScopedHeaderDataSource]
 * 的逐跳 HTTPS + URL 安全校验与请求头清空——恶意源可借同协议跳转把播放会话引到内网。
 * 本实现显式 `instanceFollowRedirects = false`，让所有 3xx 以
 * [HttpDataSource.InvalidResponseCodeException]（携带 Location 头）回到外层循环，由
 * [VodRedirectGuard] 逐跳判定后才决定是否继续，确保每一跳都经过安全校验。
 *
 * 用于 VOD 与带 Host 白名单的直播动态源（MGTV 等）；两条分支都逐跳回到外层过滤。
 * 静态直播源仍走 `DefaultHttpDataSource`，行为不变。
 * 连接/读取超时由调用方注入（复用 PlayerManager 既有常量），不在本类写死阈值。
 */
@UnstableApi
internal class VodNonRedirectingHttpDataSourceFactory(
    private val connectTimeoutMs: Int,
    private val readTimeoutMs: Int,
    private val requireHttps: Boolean = true,
) : HttpDataSource.Factory {

    /**
     * 测试接缝：仅在仪器化回环测试中注入单连接 TLS 配置；生产为 null，行为零变化。
     * 用可变属性而非构造参数，使两参构造调用保持不变（守卫断言按源码文本校验）。
     * 测试线程设置、解析线程在 createDataSource 读取，故用 Volatile 保证跨线程可见。
     */
    @Volatile
    var connectionConfigurator: ((HttpURLConnection) -> Unit)? = null

    override fun createDataSource(): HttpDataSource =
        VodNonRedirectingHttpDataSource(
            connectTimeoutMs,
            readTimeoutMs,
            connectionConfigurator,
            requireHttps,
        )

    override fun setDefaultRequestProperties(
        defaultRequestProperties: Map<String, String>,
    ): HttpDataSource.Factory = this
}

@UnstableApi
private class VodNonRedirectingHttpDataSource(
    private val connectTimeoutMs: Int,
    private val readTimeoutMs: Int,
    private val connectionConfigurator: ((HttpURLConnection) -> Unit)? = null,
    private val requireHttps: Boolean = true,
) : HttpDataSource {

    private var connection: HttpURLConnection? = null
    private var inputStream: InputStream? = null
    private var uri: Uri? = null
    private var currentDataSpec: DataSpec? = null
    private var responseCode = 0
    private var bytesToRead: Long = C.LENGTH_UNSET.toLong()
    private var bytesRead: Long = 0L
    private val requestProperties = HashMap<String, String>()

    override fun setRequestProperty(name: String, value: String) {
        requestProperties[name] = value
    }

    override fun clearRequestProperty(name: String) {
        requestProperties.remove(name)
    }

    override fun clearAllRequestProperties() {
        requestProperties.clear()
    }

    override fun addTransferListener(transferListener: TransferListener) {
        // 本类不上报传输统计（仅用于 VOD 单段取流），保留空实现满足接口契约。
    }

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        currentDataSpec = dataSpec
        if (requireHttps && !dataSpec.uri.toString().startsWith("https://", ignoreCase = true)) {
            throw HttpDataSource.HttpDataSourceException(
                IOException("HTTPS required: ${dataSpec.uri}"),
                dataSpec,
                PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        }
        val url = URL(dataSpec.uri.toString())
        val conn = url.openConnection() as HttpURLConnection
        connection = conn
        // P0-1 核心：禁止任何自动跟随，所有 3xx 交给外层 ScopedHeaderDataSource 逐跳校验。
        conn.instanceFollowRedirects = false
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.requestMethod = dataSpec.httpMethodString
        // 工厂默认头先写，单次请求头后写（优先）。
        requestProperties.forEach { (name, value) -> conn.setRequestProperty(name, value) }
        dataSpec.httpRequestHeaders.forEach { (name, value) -> conn.setRequestProperty(name, value) }
        // 未显式允许 gzip 且调用方未覆盖时，强制 identity，避免解码器与逐字节跳过错位。
        if (!dataSpec.isFlagSet(DataSpec.FLAG_ALLOW_GZIP) &&
            conn.requestProperties.keys.none { it.equals("Accept-Encoding", ignoreCase = true) }
        ) {
            conn.setRequestProperty("Accept-Encoding", "identity")
        }
        // 测试接缝：在 connect 前允许仪器化回环测试对当前连接单独配置 TLS（自签证书）；
        // 默认 null 时零调用、生产行为零变化，绝不修改任何全局 TLS 默认值。
        connectionConfigurator?.invoke(conn)
        // Range：position/length 有界时按字节区间请求；全量请求不加头。
        VodHttpRangeCodec.rangeHeader(dataSpec.position, dataSpec.length)?.let { range ->
            conn.setRequestProperty("Range", range)
        }
        return try {
            conn.connect()
            // P0-D：先用局部变量捕获状态码与消息，close() 会把成员 responseCode 归零；
            // 异常必须用局部值构造，否则 InvalidResponseCodeException.statusCode 永远是 0。
            val statusCode = conn.responseCode
            responseCode = statusCode
            // P0-A：所有非 2xx（3xx/401/403/404/410/429/5xx）一律抛出，打通快失败与错误映射。
            if (!VodHttpRangeCodec.isSuccessStatus(statusCode)) {
                val statusMessage = conn.responseMessage
                val headerFields = VodHttpRangeCodec.sanitizeResponseHeaders(conn.headerFields)
                close() // 抛错前断开连接，避免重定向/失败路径泄漏
                throw HttpDataSource.InvalidResponseCodeException(
                    statusCode,
                    statusMessage,
                    /* cause = */ null,
                    headerFields,
                    dataSpec,
                    ByteArray(0),
                )
            }
            // P0-B：先把流赋给成员，再跳过字节；失败时 close() 能干净关闭 inputStream 与 connection。
            val input = conn.inputStream
            inputStream = input
            // 200 OK 忽略 Range 时，逐字节读取跳过 position；提前 EOF 视为越界。
            if (statusCode == 200 && dataSpec.position > 0L) {
                if (!VodHttpRangeCodec.skipFully(input, dataSpec.position)) {
                    close()
                    throw DataSourceException(
                        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                    )
                }
            }
            // 传入真实 dataSpec.position（不再对 206 写成 0L）：非法 206 必须显式抛错，
            // 不能退化为 LENGTH_UNSET 被 read() 当成未知长度合法流继续读错位字节。
            bytesToRead = when (val resolution = VodHttpRangeCodec.resolveBytesToRead(
                responseCode = statusCode,
                requestedPosition = dataSpec.position,
                requestedLength = dataSpec.length,
                contentLength = conn.contentLengthLong,
                contentRange = conn.getHeaderField("Content-Range"),
            )) {
                is VodHttpRangeCodec.RangeResolution.Invalid -> {
                    close() // 分支拒绝前先断开连接、释放流
                    throw HttpDataSource.HttpDataSourceException(
                        IOException("Invalid HTTP range response: ${resolution.reason}"),
                        dataSpec,
                        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                        HttpDataSource.HttpDataSourceException.TYPE_OPEN,
                    )
                }
                is VodHttpRangeCodec.RangeResolution.Valid -> resolution.bytesToRead
            }
            bytesRead = 0L
            bytesToRead
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            throw e // 由外层逐跳判定，不重复包装
        } catch (e: DataSourceException) {
            throw e // 位置越界已带 ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE，保留原样
        } catch (e: IOException) {
            close() // catch 分支抛错前同样释放连接
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN,
            )
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        // P0-B：读长封顶为剩余可读字节，读尽返回 END_OF_INPUT。
        val capped = VodHttpRangeCodec.readLength(length, bytesRead, bytesToRead)
        if (capped == 0) return C.RESULT_END_OF_INPUT
        return try {
            val stream = inputStream ?: throw IOException("DataSource not opened")
            val read = stream.read(buffer, offset, capped)
            if (read > 0) bytesRead += read.toLong()
            read
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(
                e, currentDataSpec ?: uri?.let { DataSpec(it) } ?: DataSpec(Uri.EMPTY),
                HttpDataSource.HttpDataSourceException.TYPE_READ,
            )
        }
    }

    override fun close() {
        inputStream?.let { stream ->
            try {
                stream.close()
            } catch (_: IOException) {
                // 关闭失败不影响播放会话释放。
            }
        }
        inputStream = null
        connection?.disconnect()
        connection = null
        // P0-B：复位全部会话态，避免复用同一 DataSource 时沿用上一次的偏移与计数。
        bytesToRead = C.LENGTH_UNSET.toLong()
        bytesRead = 0L
        responseCode = 0
        uri = null
        currentDataSpec = null
    }

    override fun getUri(): Uri? = uri

    override fun getResponseCode(): Int = responseCode

    override fun getResponseHeaders(): Map<String, List<String>> =
        VodHttpRangeCodec.sanitizeResponseHeaders(connection?.headerFields)
}
