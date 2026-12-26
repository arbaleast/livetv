package com.livetv.android.data.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import com.livetv.android.domain.vod.classifyHttp403
import com.livetv.android.domain.vod.httpCodeOrNull
import com.livetv.android.domain.vod.traceErrorClass
import java.net.URI

/**
 * ikanbot 的播放来源适配器（A1-2）。
 *
 * 无缓存、无网络直连：目录/详情/getResN 全部经注入的 [IkanbotCatalogLoader] 控制面完成。
 * 输出只包含当前会话的 HTTPS 候选地址与空媒体头；`playPageUrl` 固定回写为
 * `/play/{videoId}`，绝不透传 `.m3u8` 或带签名地址。
 *
 * ikanbot 当前为无签名直链源，不启用媒体签名重取预算；控制面 403 仍统一经
 * [classifyHttp403] 归类，若上游显式返回 [VodSiteError.SignedUrlExpired] 则按失败处理，
 * 不静默吞掉。
 */
class IkanbotSourceAdapter(
    private val loader: IkanbotCatalogLoader = IkanbotCatalogLoader(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val ttlMs: Long = DEFAULT_TTL_MS,
) : VodSourceAdapter {
    constructor(
        fetcher: VodControlHttpFetcher,
        clockMs: () -> Long = { System.currentTimeMillis() },
        ttlMs: Long = DEFAULT_TTL_MS,
    ) : this(
        loader = IkanbotCatalogLoader(client = fetcher, clockMs = clockMs),
        clockMs = clockMs,
        ttlMs = ttlMs,
    )
    init {
        require(ttlMs > 0L) { "ttlMs must be positive" }
    }

    override val siteKey: String = IkanbotSiteProfile.SITE_KEY

    override fun resolve(ref: VodEpisodeRef): VodResolveResult = resolve(ref, forceRefresh = false)

    override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult {
        if (ref.siteKey != IkanbotSiteProfile.SITE_KEY) {
            return failure(StreamResolveError.UNSUPPORTED_SOURCE, "site mismatch")
        }
        if (!IkanbotSiteProfile.isValidVideoId(ref.workId)) {
            return failure(StreamResolveError.PARSE_ERROR, "invalid videoId")
        }
        if (ref.sourceId.isBlank() || ref.episodeId.isBlank()) {
            return failure(StreamResolveError.UNSUPPORTED_SOURCE, "source or episode missing")
        }
        if (ref.providerId.isBlank()) {
            return failure(StreamResolveError.PARSE_ERROR, "providerId missing")
        }
        val pageUrl = ref.playPageUrl
            ?: return failure(StreamResolveError.UNSUPPORTED_SOURCE, "playPageUrl missing")
        if (!isCanonicalPlayPageUrl(pageUrl, ref.workId)) {
            return failure(StreamResolveError.UNSUPPORTED_SOURCE, "playPageUrl must be a canonical play page")
        }

        val resolved = loader.loadSources(ref.workId, forceRefresh = forceRefresh)
        return when (resolved) {
            is IkanbotResolveParseResult.Failure -> failure(
                resolved.error.toResolveError(),
                resolved.error.toSafeMessage(),
                httpCode = resolved.error.httpCodeOrNull(),
                detailCode = resolved.error.traceErrorClass(),
            )
            is IkanbotResolveParseResult.Success -> {
                val group = resolved.groups.firstOrNull { it.sourceId == ref.sourceId }
                    ?: return failure(StreamResolveError.UNSUPPORTED_SOURCE, "source not found")
                val episode = group.episodes.firstOrNull { it.ref.episodeId == ref.episodeId }
                    ?: return failure(StreamResolveError.UNSUPPORTED_SOURCE, "episode not found")
                val mediaUrl = resolved.mediaUrl(ref.sourceId, ref.episodeId)
                    ?: return failure(StreamResolveError.UNSUPPORTED_SOURCE, "no playable media")
                if (!mediaUrl.startsWith("https://", ignoreCase = true) ||
                    !VodUrlSafetyPolicy.isAllowed(mediaUrl)
                ) {
                    return failure(StreamResolveError.UNSUPPORTED_SOURCE, "unsafe media url")
                }

                val canonicalRef = episode.ref.copy(
                    siteKey = IkanbotSiteProfile.SITE_KEY,
                    workId = ref.workId,
                    sourceId = ref.sourceId,
                    episodeId = ref.episodeId,
                    playPageUrl = IkanbotSiteProfile.detailPagePath(ref.workId),
                    providerId = ref.providerId,
                )
                val now = clockMs()
                VodResolveResult.Success(
                    VodResolvedSession(
                        episodeRef = canonicalRef,
                        candidates = listOf(
                            VodLineCandidate(
                                url = mediaUrl,
                                priority = 0,
                                headers = emptyMap(),
                                allowedHeaderHosts = emptySet(),
                                mimeType = MIME_HLS,
                                urlSafety = UrlSafetyState.VALIDATED_HTTPS,
                            ),
                        ),
                        expiresAtMs = now + ttlMs,
                        resolvedAtMs = now,
                    ),
                )
            }
        }
    }

    private fun isCanonicalPlayPageUrl(
        playPageUrl: String,
        workId: String,
    ): Boolean {
        if (playPageUrl.isEmpty() || playPageUrl.contains(".m3u8", ignoreCase = true)) {
            return false
        }
        val canonicalPath = IkanbotSiteProfile.detailPagePath(workId)
        if (playPageUrl == canonicalPath) return true

        val uri = try {
            URI(playPageUrl)
        } catch (_: Exception) {
            return false
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.host?.equals(IkanbotSiteProfile.SITE_HOST, ignoreCase = true) != true) return false
        if (uri.port != -1 && uri.port != 443) return false
        if (uri.rawUserInfo != null) return false
        if (uri.rawQuery != null || uri.rawFragment != null) return false
        return uri.rawPath == canonicalPath
    }

    private fun failure(
        error: StreamResolveError,
        message: String,
        httpCode: Int? = null,
        detailCode: String? = null,
    ): VodResolveResult.Failure = VodResolveResult.Failure(
        error = error,
        message = message,
        httpCode = httpCode,
        detailCode = detailCode,
    )

    private fun VodSiteError.toResolveError(): StreamResolveError = when (this) {
        is VodSiteError.HttpStatus -> when (code) {
            401 -> StreamResolveError.AUTH_UNAVAILABLE
            403 -> forbiddenToResolveError(stage)
            404 -> StreamResolveError.HTTP_NOT_FOUND
            429 -> StreamResolveError.HTTP_RATE_LIMITED
            else -> StreamResolveError.NETWORK_ERROR
        }
        VodSiteError.NetworkUnavailable, is VodSiteError.Timeout -> StreamResolveError.NETWORK_ERROR
        is VodSiteError.TlsOrSafetyReject,
        VodSiteError.GeoOrRoleBlocked,
        VodSiteError.SignedUrlExpired,
        VodSiteError.NoTrustedMatch,
        VodSiteError.EmptyPlayableSources,
        is VodSiteError.AmbiguousMatch -> StreamResolveError.UNSUPPORTED_SOURCE
        is VodSiteError.ContractMismatch -> StreamResolveError.PARSE_ERROR
    }

    private fun forbiddenToResolveError(stage: VodRequestStage): StreamResolveError {
        val classified = classifyHttp403(
            stage = stage,
            isSignedUrl = false,
            alreadyRefetched = false,
        )
        return when (classified) {
            is VodSiteError.HttpStatus -> StreamResolveError.HTTP_FORBIDDEN
            VodSiteError.SignedUrlExpired -> StreamResolveError.UNSUPPORTED_SOURCE
            VodSiteError.GeoOrRoleBlocked -> StreamResolveError.UNSUPPORTED_SOURCE
            else -> classified.toResolveError()
        }
    }

    /** 错误信息不携带上游响应正文、URL 或令牌。 */
    private fun VodSiteError.toSafeMessage(): String = when (this) {
        is VodSiteError.HttpStatus -> "upstream http $code"
        is VodSiteError.Timeout -> "request timeout"
        is VodSiteError.ContractMismatch -> "contract mismatch"
        is VodSiteError.TlsOrSafetyReject -> "unsafe or untrusted endpoint"
        VodSiteError.NetworkUnavailable -> "network unavailable"
        VodSiteError.GeoOrRoleBlocked -> "site unavailable"
        VodSiteError.SignedUrlExpired -> "url expired"
        VodSiteError.NoTrustedMatch -> "no trusted source"
        is VodSiteError.AmbiguousMatch -> "ambiguous source"
        VodSiteError.EmptyPlayableSources -> "no playable sources"
    }

    companion object {
        /** 未取得服务端显式有效期时的本地保守上限。 */
        const val DEFAULT_TTL_MS: Long = 60_000L
        const val MIME_HLS: String = "application/vnd.apple.mpegurl"
    }
}
