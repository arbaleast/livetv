package com.livetv.android.data.mgtv

import com.livetv.android.domain.logging.LogSanitizer
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.stream.Clock
import com.livetv.android.domain.stream.MonotonicClock
import com.livetv.android.domain.stream.ResolvedStream
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.stream.StreamResolveResult
import com.livetv.android.domain.stream.StreamResolver
import com.livetv.android.domain.stream.StreamTypeDetector
import java.util.concurrent.ConcurrentHashMap

/**
 * MGTV 播放源获取抽象（便于测试注入脱敏 fixture，并在无合规授权时显式熔断返回 `AuthUnavailable`）。
 */
sealed interface MgtvSourceFetchResult {
    data class RawJson(val body: String) : MgtvSourceFetchResult
    data class HttpError(val code: Int, val message: String = "") : MgtvSourceFetchResult
    data class NetworkError(val message: String = "") : MgtvSourceFetchResult
    data class AuthUnavailable(val reason: String) : MgtvSourceFetchResult
}

fun interface MgtvSourceFetcher {
    /**
     * @param npuk 上一次响应里的 `sources[].npuk`：带上它服务端会换一个 CDN 节点（官方换节点重试）。
     *             `null` 表示首次请求。
     */
    fun fetchSourceJson(
        cameraId: String,
        preferredDefinition: String?,
        npuk: String?,
    ): MgtvSourceFetchResult
}


/**
 * MGTV 动态直播流解析器。
 *
 * 职责：
 * - 通过注入的 [MgtvSourceFetcher] 获取 `/v1/live/source` 响应；
 * - 调用 [MgtvJsonParser] 与 [MgtvSourceSelector] 执行白盒筛选（放行非 DRM、`.m3u8`、`effectiveHdcp == 0` 且合法 HTTPS 源，不过滤 `isp2p`）；
 * - 使用可注入 [Clock] 计算动态地址过期时间戳 `expiresAtMs`；
 * - 输出带 Host 白名单隔离（`mgtv.com`）的通用 [ResolvedStream]，与 `PlayerManager` 完全解耦。
 */
class MgtvStreamResolver(
    private val sourceFetcher: MgtvSourceFetcher = HttpMgtvSourceFetcher(),
    private val clock: Clock = MonotonicClock,
    private val allowedHeaderHosts: Set<String> = DEFAULT_ALLOWED_HEADER_HOSTS,
    private val logSink: LogSink = NoOpLogSink,
) : StreamResolver {

    /** 每个频道上一次响应里的 npuk 与 host：仅在 `rotateNode = true`（403 重解析）时用于换节点。 */
    private val lastNpuk = ConcurrentHashMap<String, String>()
    private val lastHost = ConcurrentHashMap<String, String>()

    override fun resolve(
        channel: Channel,
        preferredDefinition: String?,
    ): StreamResolveResult = resolveWithOptions(channel, preferredDefinition, rotateNode = false)

    override fun resolveWithOptions(
        channel: Channel,
        preferredDefinition: String?,
        rotateNode: Boolean,
        reusePageUrl: String?,
    ): StreamResolveResult {
        val cameraId = extractCameraId(channel)
        if (cameraId.isEmpty()) {
            return StreamResolveResult.Failure(
                error = StreamResolveError.UNSUPPORTED_SOURCE,
                message = "missing MGTV cameraId",
            )
        }

        // 仅在 403 换节点重试时带回上一次的 npuk，防止冷切/新会话把正常节点切走
        val failedHost = if (rotateNode) lastHost[cameraId] else null
        val previousNpuk = if (rotateNode) lastNpuk[cameraId] else null
        val first = resolveOnce(cameraId, preferredDefinition, previousNpuk)
        if (rotateNode &&
            failedHost != null &&
            first is StreamResolveResult.Success &&
            extractHost(first.stream.url) == failedHost
        ) {
            // 若换节点首次仍命中同一失效 Host（如 padal），用本次新 npuk 再追跳 1 次
            val nextNpuk = lastNpuk[cameraId]
            if (!nextNpuk.isNullOrBlank() && nextNpuk != previousNpuk) {
                val second = resolveOnce(cameraId, preferredDefinition, nextNpuk)
                if (second is StreamResolveResult.Success) {
                    return second
                }
            }
        }
        return first
    }

    private fun resolveOnce(
        cameraId: String,
        preferredDefinition: String?,
        npuk: String?,
    ): StreamResolveResult {
        val startNs = System.nanoTime()
        val result = when (val fetched = sourceFetcher.fetchSourceJson(cameraId, preferredDefinition, npuk)) {

            is MgtvSourceFetchResult.AuthUnavailable -> StreamResolveResult.Failure(
                error = StreamResolveError.AUTH_UNAVAILABLE,
                message = fetched.reason,
            )

            is MgtvSourceFetchResult.NetworkError -> StreamResolveResult.Failure(
                error = StreamResolveError.NETWORK_ERROR,
                message = fetched.message,
            )

            is MgtvSourceFetchResult.HttpError -> StreamResolveResult.Failure(
                error = when (fetched.code) {
                    403 -> StreamResolveError.HTTP_FORBIDDEN
                    404 -> StreamResolveError.HTTP_NOT_FOUND
                    429 -> StreamResolveError.HTTP_RATE_LIMITED
                    else -> StreamResolveError.NETWORK_ERROR
                },
                message = "HTTP ${fetched.code}: ${fetched.message}",
            )

            is MgtvSourceFetchResult.RawJson -> parseAndSelect(fetched.body, preferredDefinition, cameraId)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        when (result) {
            is StreamResolveResult.Success -> logSink.i(LogTag.MGTV) {
                "source resolved cameraId=$cameraId def=${result.stream.definitionLabel.orEmpty()} " +
                    "url=${LogSanitizer.sanitizeUrl(result.stream.url)} ms=$elapsedMs"
            }
            is StreamResolveResult.Failure -> logSink.w(LogTag.MGTV) {
                "source resolve failed cameraId=$cameraId error=${result.error} msg=${result.message} ms=$elapsedMs"
            }
        }
        return result
    }

    private fun parseAndSelect(
        rawJson: String,
        preferredDefinition: String?,
        cameraId: String,
    ): StreamResolveResult {
        val parsed = MgtvJsonParser.parseSourceResponse(rawJson)
            ?: return StreamResolveResult.Failure(
                error = StreamResolveError.PARSE_ERROR,
                message = "failed to parse MGTV source response",
            )

        // 严格 fail-closed：顶层 code 缺失或非 "0" 一律拒绝
        if (parsed.code != "0") {
            return StreamResolveResult.Failure(
                error = StreamResolveError.HTTP_FORBIDDEN,
                message = "MGTV source error code=${parsed.code}: ${parsed.message}",
            )
        }

        val selected = MgtvSourceSelector.selectBestSource(parsed, preferredDefinition)
            ?: return StreamResolveResult.Failure(
                error = StreamResolveError.UNSUPPORTED_SOURCE,
                message = "no eligible non-DRM/non-HDCP HTTPS .m3u8 source available",
            )
        val selectedIndex = parsed.sources.indexOfFirst { it === selected }
        logSink.d(LogTag.MGTV) {
            "source selected cameraId=$cameraId index=$selectedIndex/${parsed.sources.size} def=${selected.name}"
        }

        // 记录本次的 npuk 与 host，供后续 403 "换节点重试" 使用
        selected.npuk.takeIf { it.isNotBlank() }?.let { lastNpuk[cameraId] = it }
        extractHost(selected.url)?.let { lastHost[cameraId] = it }

        val effectiveExpireSec = if (selected.urlExpireDurationSec <= 0L) {
            FALLBACK_EXPIRE_DURATION_SEC
        } else {
            selected.urlExpireDurationSec.coerceAtMost(MAX_EXPIRE_DURATION_SEC)
        }
        val expiresAtMs = clock.nowMs() + effectiveExpireSec * 1_000L

        return StreamResolveResult.Success(
            ResolvedStream(
                url = selected.url,
                headers = DEFAULT_PLAYBACK_HEADERS,
                expiresAtMs = expiresAtMs,
                mimeType = StreamTypeDetector.MIME_HLS,
                allowedHeaderHosts = allowedHeaderHosts,
                definitionLabel = selected.name,
            ),
        )
    }

    companion object {
        const val CHANNEL_ID_PREFIX = "mgtv:"

        /** 响应缺少或给出非正 `urlExpireDuration` 时的保守短 TTL（60 秒），杜绝动态流退化为“永不过期”。 */
        const val FALLBACK_EXPIRE_DURATION_SEC = 60L

        /** 有效期上限钳制（7 天），防止极端数值在毫秒换算时发生 `Long` 溢出。 */
        const val MAX_EXPIRE_DURATION_SEC = 7L * 24L * 3600L

        val DEFAULT_ALLOWED_HEADER_HOSTS = setOf("mgtv.com")

        val DEFAULT_PLAYBACK_HEADERS = mapOf(
            "Origin" to "https://www.mgtv.com",
            "Referer" to "https://www.mgtv.com/",
        )

        /** 从领域 [Channel] 中提取 MGTV 的 `cameraId`（兼容 `mgtv:287` 与纯 `287`）。 */
        fun extractCameraId(channel: Channel): String {
            val raw = channel.id.trim()
            return if (raw.startsWith(CHANNEL_ID_PREFIX)) {
                raw.removePrefix(CHANNEL_ID_PREFIX).trim()
            } else {
                raw
            }
        }

        private fun extractHost(url: String): String? =
            runCatching { java.net.URI(url).host?.lowercase(java.util.Locale.US) }.getOrNull()
    }
}
