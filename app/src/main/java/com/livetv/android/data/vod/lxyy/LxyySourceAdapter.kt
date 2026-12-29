package com.livetv.android.data.vod.lxyy

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSourceAdapter
import java.io.IOException
import java.net.SocketTimeoutException

/** 洛雪播放适配器：直接解码来源与集标识，只复取一次目标来源详情，不重复搜索。 */
class LxyySourceAdapter(
    private val fetcher: LxyyHttpFetcher = LxyyPinnedHttpFetcher(),
    private val logSink: LogSink = NoOpLogSink,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : VodSourceAdapter {

    override val siteKey: String = LxyySiteProfile.SITE_KEY

    override fun resolve(ref: VodEpisodeRef): VodResolveResult {
        if (cancellationRequested()) return cancelledFailure()
        if (ref.siteKey != LxyySiteProfile.SITE_KEY) {
            return failure(StreamResolveError.UNSUPPORTED_SOURCE, "unsupported_source", "site mismatch")
        }
        val workKey = LxyyProtocol.decodeWorkId(ref.workId)
            ?: return failure(
                StreamResolveError.PARSE_ERROR,
                "contract_mismatch",
                "invalid work id",
            )
        val sourceKey = LxyyProtocol.decodeSourceId(ref.sourceId)
            ?: return failure(
                StreamResolveError.PARSE_ERROR,
                "contract_mismatch",
                "invalid source id",
            )
        val episodeKey = LxyyProtocol.decodeEpisodeId(ref.episodeId)
            ?: return failure(
                StreamResolveError.PARSE_ERROR,
                "contract_mismatch",
                "invalid episode id",
            )
        if (!LxyyProtocol.isDirectSource(sourceKey.source) ||
            !LxyyProtocol.isDirectSource(episodeKey.source) ||
            !LxyyProtocol.isDirectSource(ref.providerId)
        ) {
            return failure(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "not_direct_hls",
                "source is not direct hls",
            )
        }
        if (ref.providerId != sourceKey.source ||
            sourceKey.source != episodeKey.source ||
            sourceKey.group != episodeKey.group
        ) {
            return failure(
                StreamResolveError.PARSE_ERROR,
                "contract_mismatch",
                "episode reference mismatch",
            )
        }
        val apiUrl = LxyyProtocol.detailUrl(sourceKey.source, sourceKey.upstreamId)
            ?: return failure(
                StreamResolveError.PARSE_ERROR,
                "contract_mismatch",
                "invalid detail request",
            )

        val response = when (val fetched = safeGet(apiUrl)) {
            is FetchResult.Failure -> return fetched.result
            is FetchResult.Response -> fetched.response
        }
        if (cancellationRequested()) return cancelledFailure()
        if (LxyyProtocol.isChallenge(response.headers, response.body)) {
            return failureLogged(
                StreamResolveError.HTTP_FORBIDDEN,
                "safety_rejected",
                "detail request blocked",
                httpCode = response.status,
                source = sourceKey.source,
            )
        }
        if (response.status !in 200..299) {
            return statusFailure(response.status, sourceKey.source)
        }
        val rows = when (val parsed = LxyyPayloadParser.parseDetails(
            response.body,
            isMovie = workKey.mediaType == LxyyMediaType.MOVIE,
        )) {
            is LxyyParseResult.Success -> parsed.value
            is LxyyParseResult.Invalid -> return failureLogged(
                StreamResolveError.PARSE_ERROR,
                parsed.detailCode,
                "detail response invalid",
                httpCode = response.status,
                source = sourceKey.source,
            )
            is LxyyParseResult.Rejected -> return when (parsed.detailCode) {
                "need_captcha" -> failureLogged(
                    StreamResolveError.HTTP_RATE_LIMITED,
                    "need_captcha",
                    "detail captcha required",
                    httpCode = response.status,
                    source = sourceKey.source,
                )
                else -> failureLogged(
                    StreamResolveError.NETWORK_ERROR,
                    "upstream_rejected",
                    "detail rejected",
                    httpCode = response.status,
                    source = sourceKey.source,
                )
            }
        }

        val row = rows.firstOrNull {
            it.source == sourceKey.source && it.upstreamId == sourceKey.upstreamId
        } ?: return failureLogged(
            StreamResolveError.NO_PLAYABLE_SOURCE,
            "source_not_found",
            "source not found",
            httpCode = response.status,
            source = sourceKey.source,
        )
        val group = row.groups.firstOrNull { it.group == sourceKey.group }
            ?: return failureLogged(
                StreamResolveError.NO_PLAYABLE_SOURCE,
                "group_not_found",
                "group not found",
                httpCode = response.status,
                source = sourceKey.source,
            )
        if (episodeKey.normalizedName in group.nonHlsNames ||
            (group.episodes.isEmpty() && group.hadEpisodeEntries && !group.hadDirectHlsEntry)
        ) {
            return failureLogged(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "not_direct_hls",
                "group is not direct hls",
                httpCode = response.status,
                source = sourceKey.source,
            )
        }
        val episode = group.episodes.firstOrNull { it.name == episodeKey.normalizedName }
            ?: return failureLogged(
                StreamResolveError.NO_PLAYABLE_SOURCE,
                "episode_not_found",
                "episode not found",
                httpCode = response.status,
                source = sourceKey.source,
            )
        if (!LxyyProtocol.isDirectHttpsHls(episode.url)) {
            return failureLogged(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "not_direct_hls",
                "episode url is not direct hls",
                httpCode = response.status,
                source = sourceKey.source,
            )
        }
        if (cancellationRequested()) return cancelledFailure()
        return VodResolveResult.Success(
            VodResolvedSession(
                episodeRef = ref,
                candidates = listOf(
                    VodLineCandidate(
                        url = episode.url,
                        priority = 0,
                        headers = emptyMap(),
                        allowedHeaderHosts = emptySet(),
                        mimeType = HLS_MIME,
                        urlSafety = UrlSafetyState.VALIDATED_HTTPS,
                        providerKey = LxyySiteProfile.SITE_KEY,
                    ),
                ),
                expiresAtMs = null,
                resolvedAtMs = clockMs(),
            ),
        )
    }

    private sealed interface FetchResult {
        data class Response(val response: LxyyHttpResult) : FetchResult
        data class Failure(val result: VodResolveResult.Failure) : FetchResult
    }

    private fun cancellationRequested(): Boolean =
        VodControlCancellation.isCancelled() || Thread.currentThread().isInterrupted

    private fun cancelledFailure(): VodResolveResult.Failure =
        failure(StreamResolveError.NETWORK_ERROR, "cancelled", "detail request cancelled")

    private fun safeGet(url: String): FetchResult {
        if (cancellationRequested()) return FetchResult.Failure(cancelledFailure())
        return try {
            val response = fetcher.get(url, VodRequestStage.RESOLVE)
            if (cancellationRequested()) {
                FetchResult.Failure(cancelledFailure())
            } else {
                FetchResult.Response(response)
            }
        } catch (_: LxyyRequestCancelledException) {
            FetchResult.Failure(cancelledFailure())
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            FetchResult.Failure(cancelledFailure())
        } catch (_: LxyyBodyTooLargeException) {
            FetchResult.Failure(
                failureLogged(
                    StreamResolveError.PARSE_ERROR,
                    "body_too_large",
                    "detail response too large",
                ),
            )
        } catch (_: LxyyControlRejectedException) {
            FetchResult.Failure(
                failureLogged(
                    StreamResolveError.HTTP_FORBIDDEN,
                    "safety_rejected",
                    "detail request rejected",
                ),
            )
        } catch (_: SocketTimeoutException) {
            if (cancellationRequested()) {
                FetchResult.Failure(cancelledFailure())
            } else {
                FetchResult.Failure(
                    failureLogged(StreamResolveError.NETWORK_ERROR, "timeout", "detail request timeout"),
                )
            }
        } catch (_: IOException) {
            if (cancellationRequested()) {
                FetchResult.Failure(cancelledFailure())
            } else {
                FetchResult.Failure(
                    failureLogged(StreamResolveError.NETWORK_ERROR, "network_error", "detail network failure"),
                )
            }
        } catch (_: Exception) {
            if (cancellationRequested()) {
                FetchResult.Failure(cancelledFailure())
            } else {
                FetchResult.Failure(
                    failureLogged(StreamResolveError.PARSE_ERROR, "parse_error", "detail parse failure"),
                )
            }
        }
    }

    private fun statusFailure(status: Int, source: String): VodResolveResult.Failure {
        val (error, detail, message) = when (status) {
            401 -> Triple(StreamResolveError.AUTH_UNAVAILABLE, "http_401", "detail unauthorized")
            403 -> Triple(StreamResolveError.HTTP_FORBIDDEN, "http_forbidden", "detail blocked")
            404, 410 -> Triple(StreamResolveError.HTTP_NOT_FOUND, "http_404", "detail not found")
            429 -> Triple(StreamResolveError.HTTP_RATE_LIMITED, "http_429", "detail rate limited")
            in 500..599 -> Triple(StreamResolveError.NETWORK_ERROR, "http_5xx", "detail server error")
            else -> Triple(StreamResolveError.NETWORK_ERROR, "http_error", "detail rejected")
        }
        return failureLogged(
            error,
            detail,
            message,
            httpCode = status.takeIf { it in 100..599 },
            source = source,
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
        source: String = "",
    ): VodResolveResult.Failure {
        logSink.w(TAG) {
            "lxyy resolve failed detail=$detailCode status=${httpCode ?: 0} source=$source"
        }
        return failure(error, detailCode, message, httpCode)
    }

    companion object {
        private val TAG = LogTag.HTTP
        private const val HLS_MIME = "application/vnd.apple.mpegurl"
    }
}
