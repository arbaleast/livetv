package com.livetv.android.data.vod.xifang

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
import java.net.URI
import java.util.Locale

/**
 * xifang 播放源适配器：校验单集引用后仅发一次 `/vodplay/` 请求，解析 `player_aaaa`。
 *
 * 无跨请求可变状态，不读取目录缓存、不调用详情接口、不跟随页面里的官方播放链接。
 */
class XifangSourceAdapter(
    private val fetcher: XifangHttpFetcher = XifangPinnedHttpFetcher(),
    private val logSink: LogSink = NoOpLogSink,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : VodSourceAdapter {

    override val siteKey: String = XifangSiteProfile.SITE_KEY

    override fun resolve(ref: VodEpisodeRef): VodResolveResult {
        if (ref.siteKey != XifangSiteProfile.SITE_KEY || ref.providerId != XifangSiteProfile.SITE_KEY) {
            return failure(StreamResolveError.UNSUPPORTED_SOURCE, "unsupported_source", "source mismatch")
        }
        if (!XifangProtocol.isDigits(ref.workId) ||
            !SID_RE.matches(ref.sourceId) ||
            !NID_RE.matches(ref.episodeId)
        ) {
            return failure(StreamResolveError.PARSE_ERROR, "contract_mismatch", "invalid episode reference")
        }
        val sid = ref.sourceId.removePrefix("sid-")
        val nid = ref.episodeId.removePrefix("nid-")
        val canonical = XifangProtocol.playPageUrl(ref.workId, sid, nid)
            ?: return failure(StreamResolveError.PARSE_ERROR, "contract_mismatch", "invalid episode reference")
        if (!ref.playPageUrl.isNullOrBlank() && ref.playPageUrl != canonical) {
            return failure(StreamResolveError.PARSE_ERROR, "contract_mismatch", "play page mismatch")
        }

        val page = when (val fetched = safeGet(canonical)) {
            is FetchResult.Failure -> return fetched.result
            is FetchResult.Response -> fetched.response
        }
        if (XifangProtocol.isChallenge(page.headers, page.body)) {
            return failure(
                StreamResolveError.HTTP_FORBIDDEN,
                "safety_rejected",
                "play page blocked",
                httpCode = page.status,
            )
        }
        if (page.status !in 200..299) {
            return statusFailure(page.status, "play page")
        }
        if (XifangProtocol.isSiteRootRedirect(page.finalUrl, page.redirectCount)) {
            return failure(
                StreamResolveError.HTTP_NOT_FOUND,
                "play_not_found",
                "play page redirected to site root",
                httpCode = page.status,
            )
        }
        if (XifangProtocol.isMissingHint(page.body)) {
            return failure(
                StreamResolveError.HTTP_NOT_FOUND,
                "play_not_found",
                "play page not found",
                httpCode = page.status,
            )
        }
        val player = XifangProtocol.extractPlayerObject(page.body)
            ?: return failure(StreamResolveError.PARSE_ERROR, "contract_mismatch", "missing player")
        val fields = XifangProtocol.parsePlayerFields(player)
            ?: return failure(StreamResolveError.PARSE_ERROR, "contract_mismatch", "player contract mismatch")
        if (XifangProtocol.normalizeDigits(fields.id) != XifangProtocol.normalizeDigits(ref.workId) ||
            XifangProtocol.normalizeDigits(fields.sid) != XifangProtocol.normalizeDigits(sid) ||
            XifangProtocol.normalizeDigits(fields.nid) != XifangProtocol.normalizeDigits(nid)
        ) {
            return failure(StreamResolveError.PARSE_ERROR, "identity_mismatch", "player identity mismatch")
        }
        if (XifangProtocol.normalizeDigits(fields.encrypt) != "0") {
            return failure(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "encrypted_source",
                "encrypted playback unsupported",
            )
        }
        val mediaUrl = fields.url.trim()
        if (mediaUrl.isEmpty() || !isDirectHttpsHls(mediaUrl)) {
            return failure(StreamResolveError.UNSUPPORTED_SOURCE, "not_direct_hls", "no direct https hls")
        }
        return VodResolveResult.Success(
            VodResolvedSession(
                episodeRef = ref,
                candidates = listOf(
                    VodLineCandidate(
                        url = mediaUrl,
                        priority = 0,
                        headers = emptyMap(),
                        allowedHeaderHosts = emptySet(),
                        mimeType = HLS_MIME,
                        urlSafety = UrlSafetyState.VALIDATED_HTTPS,
                        providerKey = XifangSiteProfile.SITE_KEY,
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
        data class Response(val response: XifangHttpResult) : FetchResult
        data class Failure(val result: VodResolveResult.Failure) : FetchResult
    }

    private fun safeGet(url: String): FetchResult = try {
        FetchResult.Response(fetcher.get(url))
    } catch (e: XifangBodyTooLargeException) {
        logSink.w(TAG) { "xifang play response too large" }
        FetchResult.Failure(failure(StreamResolveError.PARSE_ERROR, "body_too_large", "play response too large"))
    } catch (e: XifangControlRejectedException) {
        logSink.w(TAG) { "xifang play control rejected" }
        FetchResult.Failure(failure(StreamResolveError.HTTP_FORBIDDEN, "safety_rejected", "play request rejected"))
    } catch (e: java.net.SocketTimeoutException) {
        logSink.w(TAG) { "xifang play timeout" }
        FetchResult.Failure(failure(StreamResolveError.NETWORK_ERROR, "timeout", "play request timeout"))
    } catch (e: java.io.IOException) {
        logSink.w(TAG) { "xifang play network failure" }
        FetchResult.Failure(failure(StreamResolveError.NETWORK_ERROR, "network_error", "play network failure"))
    } catch (e: Exception) {
        logSink.w(TAG) { "xifang play parse failure" }
        FetchResult.Failure(failure(StreamResolveError.PARSE_ERROR, "parse_error", "play parse failure"))
    }

    private fun statusFailure(status: Int, label: String): VodResolveResult.Failure {
        val (error, detail, message) = when (status) {
            401 -> Triple(StreamResolveError.AUTH_UNAVAILABLE, "auth_unavailable", "$label unauthorized")
            403 -> Triple(StreamResolveError.HTTP_FORBIDDEN, "http_forbidden", "$label blocked")
            404 -> Triple(StreamResolveError.HTTP_NOT_FOUND, "http_not_found", "$label not found")
            429 -> Triple(StreamResolveError.HTTP_RATE_LIMITED, "http_429", "$label rate limited")
            in 500..599 -> Triple(StreamResolveError.NETWORK_ERROR, "http_5xx", "$label server error")
            else -> Triple(StreamResolveError.NETWORK_ERROR, "http_error", "$label rejected")
        }
        return failure(error, detail, message, httpCode = status.takeIf { it in 100..599 })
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

    companion object {
        private val TAG = LogTag.HTTP
        private const val HLS_MIME = "application/vnd.apple.mpegurl"
        private val SID_RE = Regex("""^sid-[0-9]+$""")
        private val NID_RE = Regex("""^nid-[0-9]+$""")
    }
}
