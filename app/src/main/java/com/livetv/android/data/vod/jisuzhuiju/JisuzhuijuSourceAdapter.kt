package com.livetv.android.data.vod.jisuzhuiju

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * 极速追剧播放适配器：校验单集引用后只请求一次 `/api/play-url`。
 */
class JisuzhuijuSourceAdapter(
    private val fetcher: JisuzhuijuHttpFetcher = JisuzhuijuPinnedHttpFetcher(),
    private val logSink: LogSink = NoOpLogSink,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : VodSourceAdapter {

    override val siteKey: String = JisuzhuijuSiteProfile.SITE_KEY

    override fun resolve(ref: VodEpisodeRef): VodResolveResult {
        if (ref.siteKey != JisuzhuijuSiteProfile.SITE_KEY ||
            ref.providerId != JisuzhuijuSiteProfile.SITE_KEY
        ) {
            return failure(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "source_mismatch",
                "source mismatch",
            )
        }
        if (!JisuzhuijuProtocol.isDigits(ref.workId) ||
            !JisuzhuijuProtocol.isPlayFrom(ref.sourceId) ||
            !JisuzhuijuProtocol.isPositiveIndex(ref.episodeId)
        ) {
            return failure(StreamResolveError.PARSE_ERROR, "contract_mismatch", "invalid episode reference")
        }
        val canonical = JisuzhuijuProtocol.playPageUrl(ref.workId, ref.sourceId, ref.episodeId)
            ?: return failure(StreamResolveError.PARSE_ERROR, "contract_mismatch", "invalid episode reference")
        if (!ref.playPageUrl.isNullOrBlank() && ref.playPageUrl != canonical) {
            return failure(StreamResolveError.PARSE_ERROR, "contract_mismatch", "play page mismatch")
        }
        val apiUrl = JisuzhuijuProtocol.apiUrl(ref.workId, ref.sourceId, ref.episodeId)
            ?: return failure(StreamResolveError.PARSE_ERROR, "contract_mismatch", "invalid episode reference")

        val response = when (val fetched = safeGet(apiUrl)) {
            is FetchResult.Failure -> return fetched.result
            is FetchResult.Response -> fetched.response
        }
        if (JisuzhuijuProtocol.isChallenge(response.headers, response.body)) {
            return failureLogged(
                StreamResolveError.HTTP_FORBIDDEN,
                "safety_rejected",
                "play api blocked",
                httpCode = response.status,
            )
        }
        if (response.status !in 200..299) {
            return statusFailure(response.status)
        }
        val payload = runCatching { JSONObject(response.body) }.getOrNull()
            ?: return failureLogged(
                StreamResolveError.PARSE_ERROR,
                "contract_mismatch",
                "play api invalid json",
                httpCode = response.status,
            )
        val code = payload.opt("code")
        if (code !is Int) {
            return failureLogged(
                StreamResolveError.PARSE_ERROR,
                "contract_mismatch",
                "play api code mismatch",
                httpCode = response.status,
            )
        }
        if (code == 500) {
            return failureLogged(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "api_no_url",
                "play api has no url",
                httpCode = response.status,
            )
        }
        if (code != 200) {
            return failureLogged(
                StreamResolveError.PARSE_ERROR,
                "contract_mismatch",
                "play api unsupported code",
                httpCode = response.status,
            )
        }
        val rawMode = payload.opt("mode")
        val mode = when {
            rawMode == null || rawMode == JSONObject.NULL || rawMode == "" -> "native"
            rawMode is String -> rawMode
            else -> return failureLogged(
                StreamResolveError.PARSE_ERROR,
                "contract_mismatch",
                "play api mode mismatch",
                httpCode = response.status,
            )
        }
        when (mode) {
            "iframe" -> return failureLogged(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "iframe_unsupported",
                "iframe playback unsupported",
                httpCode = response.status,
            )
            "native" -> Unit
            else -> return failureLogged(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "unsupported_mode",
                "unsupported playback mode",
                httpCode = response.status,
            )
        }
        val rawUrl = payload.opt("url")
        if (rawUrl !is String || !isDirectHttpsHls(rawUrl.trim())) {
            return failureLogged(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "not_direct_hls",
                "no direct https hls",
                httpCode = response.status,
            )
        }
        return VodResolveResult.Success(
            VodResolvedSession(
                episodeRef = ref,
                candidates = listOf(
                    VodLineCandidate(
                        url = rawUrl.trim(),
                        priority = 0,
                        headers = emptyMap(),
                        allowedHeaderHosts = emptySet(),
                        mimeType = HLS_MIME,
                        urlSafety = UrlSafetyState.VALIDATED_HTTPS,
                        providerKey = JisuzhuijuSiteProfile.SITE_KEY,
                    ),
                ),
                expiresAtMs = null,
                resolvedAtMs = clockMs(),
            ),
        )
    }

    private fun isDirectHttpsHls(rawUrl: String): Boolean {
        if (!VodUrlSafetyPolicy.isAllowed(rawUrl)) return false
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase(Locale.ROOT) != "https") return false
        return uri.path.orEmpty().endsWith(".m3u8", ignoreCase = true)
    }

    private sealed interface FetchResult {
        data class Response(val response: JisuzhuijuHttpResult) : FetchResult
        data class Failure(val result: VodResolveResult.Failure) : FetchResult
    }

    private fun safeGet(url: String): FetchResult = try {
        FetchResult.Response(fetcher.get(url))
    } catch (e: JisuzhuijuBodyTooLargeException) {
        FetchResult.Failure(
            failureLogged(StreamResolveError.PARSE_ERROR, "body_too_large", "play response too large"),
        )
    } catch (e: JisuzhuijuControlRejectedException) {
        FetchResult.Failure(
            failureLogged(
                StreamResolveError.HTTP_FORBIDDEN,
                "safety_rejected",
                "play request rejected",
            ),
        )
    } catch (e: java.net.SocketTimeoutException) {
        FetchResult.Failure(
            failureLogged(StreamResolveError.NETWORK_ERROR, "timeout", "play request timeout"),
        )
    } catch (e: java.io.IOException) {
        FetchResult.Failure(
            failureLogged(StreamResolveError.NETWORK_ERROR, "network_error", "play network failure"),
        )
    } catch (e: Exception) {
        FetchResult.Failure(
            failureLogged(StreamResolveError.PARSE_ERROR, "parse_error", "play parse failure"),
        )
    }

    private fun statusFailure(status: Int): VodResolveResult.Failure {
        val (error, detail, message) = when (status) {
            401 -> Triple(StreamResolveError.AUTH_UNAVAILABLE, "http_401", "play api unauthorized")
            403 -> Triple(StreamResolveError.HTTP_FORBIDDEN, "http_forbidden", "play api blocked")
            404 -> Triple(StreamResolveError.HTTP_NOT_FOUND, "http_404", "play api not found")
            429 -> Triple(StreamResolveError.HTTP_RATE_LIMITED, "http_429", "play api rate limited")
            in 500..599 -> Triple(StreamResolveError.NETWORK_ERROR, "http_5xx", "play api server error")
            else -> Triple(StreamResolveError.NETWORK_ERROR, "http_error", "play api rejected")
        }
        return failureLogged(
            error,
            detail,
            message,
            httpCode = status.takeIf { it in 100..599 },
        )
    }

    private fun failure(
        error: StreamResolveError,
        detailCode: String,
        message: String,
        httpCode: Int? = null,
    ): VodResolveResult.Failure = VodResolveResult.Failure(
        error = error,
        message = message,
        httpCode = httpCode,
        detailCode = detailCode,
    )

    private fun failureLogged(
        error: StreamResolveError,
        detailCode: String,
        message: String,
        httpCode: Int? = null,
    ): VodResolveResult.Failure {
        logSink.w(TAG) {
            "jisuzhuiju resolve failed detail=$detailCode status=${httpCode ?: 0}"
        }
        return failure(error, detailCode, message, httpCode)
    }

    companion object {
        private val TAG = LogTag.HTTP
        private const val HLS_MIME = "application/vnd.apple.mpegurl"
    }
}
