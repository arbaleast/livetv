package com.livetv.android.data.cctv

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

/**
 * CCTV 直播流解析器（纯 Kotlin 策略 + 注入式 [CctvDnFetcher]）。
 *
 * - 职责：把 `cctv:` 频道经本地 VDN 鉴权换成的明文 HLS master，转成通用 [ResolvedStream]；
 * - 只覆盖 cctv1–cctv17（VDN 直播）：`cctv4k` / `cctv8k` 是点播轮播，VDN 不支持，
 *   由路由层交给 WebView 兜底；
 * - 请求不携带 Cookie、不冒用他人会话，无需附加鉴权头；
 * - TS 容器明文但视频 NAL 载荷另有加密层，解析结果以 [ResolvedStream.requiresDecrypt]
 *   标记，由 `media/` 层的解密 DataSource 在进入播放器前还原，本解析器不感知解密细节。
 *
 * 与 `PlayerManager` 完全解耦，只消费/产出通用流模型。
 */
class CctvDnStreamResolver(
    private val fetcher: CctvDnFetcher = HttpCctvDnFetcher(),
    private val clock: Clock = MonotonicClock,
    private val logSink: LogSink = NoOpLogSink,
) : StreamResolver {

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
        val key = extractCctvKey(channel)
        if (key == null || !isLiveChannelKey(key)) {
            return StreamResolveResult.Failure(
                error = StreamResolveError.UNSUPPORTED_SOURCE,
                message = "not a VDN live CCTV channel: ${channel.id}",
            )
        }

        val startNs = System.nanoTime()
        val result = when (val fetched = fetcher.fetch(key)) {
            is CctvDnFetchResult.RawJson -> {
                val parsed = CctvDnAuthResponse.parse(fetched.body)
                if (parsed == null) {
                    StreamResolveResult.Failure(
                        error = StreamResolveError.HTTP_FORBIDDEN,
                        message = "VDN auth rejected (ack/status not ok or no hls manifest)",
                    )
                } else {
                    // 响应未给出明确有效期，采用保守短 TTL，临期由 StreamRefreshCoordinator 主动重解析。
                    val expiresAtMs = clock.nowMs() + TTL_MS
                    StreamResolveResult.Success(
                        ResolvedStream(
                            url = parsed.hlsMasterUrl,
                            headers = emptyMap(),
                            expiresAtMs = expiresAtMs,
                            mimeType = StreamTypeDetector.MIME_HLS,
                            allowedHeaderHosts = emptySet(),
                            definitionLabel = "直播",
                            requiresDecrypt = true,
                        ),
                    )
                }
            }
            is CctvDnFetchResult.HttpError -> StreamResolveResult.Failure(
                error = when (fetched.code) {
                    403 -> StreamResolveError.HTTP_FORBIDDEN
                    404 -> StreamResolveError.HTTP_NOT_FOUND
                    429 -> StreamResolveError.HTTP_RATE_LIMITED
                    else -> StreamResolveError.NETWORK_ERROR
                },
                message = "HTTP ${fetched.code}: ${fetched.message}",
            )
            is CctvDnFetchResult.NetworkError -> StreamResolveResult.Failure(
                error = StreamResolveError.NETWORK_ERROR,
                message = fetched.message,
            )
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        when (result) {
            is StreamResolveResult.Success -> logSink.i(LogTag.CCTV) {
                "stream resolved channel=$key url=${LogSanitizer.sanitizeUrl(result.stream.url)} ms=$elapsedMs"
            }
            is StreamResolveResult.Failure -> logSink.w(LogTag.CCTV) {
                "stream resolve failed channel=$key error=${result.error} msg=${result.message} ms=$elapsedMs"
            }
        }
        return result
    }

    companion object {
        const val CHANNEL_ID_PREFIX = "cctv:"

        /** 保守短 TTL（60 秒）：鉴权响应未给明确有效期，临期主动重解析以免流地址老化。 */
        const val TTL_MS = 60_000L

        /** `cctv:` 频道 key（去掉前缀，小写）；非 `cctv:` 频道返回 `null`。 */
        fun extractCctvKey(channel: Channel): String? {
            val id = channel.id.trim().lowercase()
            return if (id.startsWith(CHANNEL_ID_PREFIX)) {
                id.removePrefix(CHANNEL_ID_PREFIX).takeIf { it.isNotEmpty() }
            } else {
                null
            }
        }

        /** VDN 直播是否支持该频道 key：cctv1–cctv17；4k/8k 为点播轮播，不支持。 */
        fun isLiveChannelKey(key: String?): Boolean {
            val k = key?.trim()?.lowercase() ?: return false
            val number = k.removePrefix("cctv").toIntOrNull() ?: return false
            return number in 1..17 && k == "cctv$number"
        }

        /** 该频道是否应由原生 VDN 解析（供手机端路由：4k 走 WebView 兜底）。 */
        fun isNativePlayable(channelId: String?): Boolean {
            val id = channelId?.trim()?.lowercase() ?: return false
            val key = id.removePrefix(CHANNEL_ID_PREFIX)
            return isLiveChannelKey(key)
        }
    }
}
