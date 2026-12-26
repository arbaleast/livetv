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
 * ncat22 的无状态播放适配器（A2）。
 *
 * 不直接访问媒体：先通过注入的 [Ncat22CatalogLoader] 静态解析播放页，再产出一次性的
 * `VodResolvedSession`。签名地址只存在于返回的会话候选中，不写入 [VodEpisodeRef]；
 * 播放页引用固定回写为规范 `/play/{vodId}-{sourceId}-{episodeId}.html`。媒体 401/403
 * 的有限重取由会话层统一管理，本适配器每次强制刷新都重新解析播放页。
 */
class Ncat22SourceAdapter(
    private val loader: Ncat22CatalogLoader = Ncat22CatalogLoader(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val ttlMs: Long = DEFAULT_TTL_MS,
) : VodSourceAdapter {
    constructor(
        fetcher: VodControlHttpFetcher,
        clockMs: () -> Long = { System.currentTimeMillis() },
        ttlMs: Long = DEFAULT_TTL_MS,
    ) : this(
        loader = Ncat22CatalogLoader(client = fetcher),
        clockMs = clockMs,
        ttlMs = ttlMs,
    )
    init {
        require(ttlMs > 0L) { "ttlMs must be positive" }
    }

    override val siteKey: String = Ncat22SiteProfile.SITE_KEY

    override fun resolve(ref: VodEpisodeRef): VodResolveResult {
        if (ref.siteKey != Ncat22SiteProfile.SITE_KEY) {
            return failure(StreamResolveError.UNSUPPORTED_SOURCE, "site mismatch")
        }
        if (!Ncat22SiteProfile.isValidId(ref.workId) ||
            !Ncat22SiteProfile.isValidId(ref.sourceId) ||
            !Ncat22SiteProfile.isValidId(ref.episodeId)
        ) {
            return failure(StreamResolveError.PARSE_ERROR, "invalid episode reference")
        }
        val canonicalPath = Ncat22SiteProfile.playPagePath(
            ref.workId,
            ref.sourceId,
            ref.episodeId,
        )
        val pageUrl = ref.playPageUrl
            ?: return failure(StreamResolveError.UNSUPPORTED_SOURCE, "playPageUrl missing")
        if (!isCanonicalPlayPageUrl(pageUrl, canonicalPath)) {
            return failure(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "playPageUrl must be a canonical play page",
            )
        }
        if (ref.providerId.isBlank()) {
            return failure(StreamResolveError.PARSE_ERROR, "providerId missing")
        }
        val providerId = ref.providerId
        val resolved = loader.loadPlaybackPage(
            vodId = ref.workId,
            sourceId = ref.sourceId,
            episodeId = ref.episodeId,
            providerId = providerId,
        )
        return when (resolved) {
            is Ncat22PlaybackParseResult.Failure -> failure(
                resolved.error.toResolveError(),
                resolved.error.toSafeMessage(),
                httpCode = resolved.error.httpCodeOrNull(),
                detailCode = resolved.error.traceErrorClass(),
            )
            is Ncat22PlaybackParseResult.Success -> {
                val page = resolved.page
                if (page.vodId != ref.workId ||
                    page.sourceId != ref.sourceId ||
                    page.episodeId != ref.episodeId
                ) {
                    return failure(StreamResolveError.PARSE_ERROR, "playback identity mismatch")
                }
                if (!isSafeHttpsMedia(page.src)) {
                    return failure(StreamResolveError.UNSUPPORTED_SOURCE, "unsafe media url")
                }

                val canonicalRef = ref.copy(
                    siteKey = Ncat22SiteProfile.SITE_KEY,
                    workId = ref.workId,
                    sourceId = ref.sourceId,
                    episodeId = ref.episodeId,
                    playPageUrl = canonicalPath,
                    providerId = providerId,
                )
                val now = clockMs()
                VodResolveResult.Success(
                    VodResolvedSession(
                        episodeRef = canonicalRef,
                        candidates = listOf(
                            VodLineCandidate(
                                url = page.src,
                                priority = 0,
                                headers = Ncat22SiteProfile.PLAYBACK_MEDIA_HEADERS,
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
        canonicalPath: String,
    ): Boolean {
        if (playPageUrl.isEmpty() || playPageUrl.contains(".m3u8", ignoreCase = true)) {
            return false
        }
        if (playPageUrl == canonicalPath) return true
        val uri = try {
            URI(playPageUrl)
        } catch (_: Exception) {
            return false
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.host?.equals(Ncat22SiteProfile.SITE_HOST, ignoreCase = true) != true) return false
        if (uri.port != -1 && uri.port != 443) return false
        if (uri.rawUserInfo != null) return false
        if (uri.rawQuery != null || uri.rawFragment != null) return false
        return uri.rawPath == canonicalPath
    }

    private fun isSafeHttpsMedia(src: String): Boolean {
        val uri = try {
            URI(src)
        } catch (_: Exception) {
            return false
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.rawUserInfo != null) return false
        if (!uri.rawPath.orEmpty().endsWith(".m3u8", ignoreCase = true)) return false
        return VodUrlSafetyPolicy.isAllowed(src)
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

    /** 错误信息不携带上游响应正文、签名地址或令牌。 */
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
        /** 未知签名有效期时的短上限，不承诺跨会话复用。 */
        const val DEFAULT_TTL_MS: Long = 60_000L
        const val MIME_HLS: String = "application/vnd.apple.mpegurl"
    }
}
