package com.livetv.android.data.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import com.livetv.android.domain.vod.httpCodeOrNull
import com.livetv.android.domain.vod.traceErrorClass

/**
 * pomo 的无状态播放适配器（A3）。
 *
 * 不直接访问媒体，只调用注入的 [PomoCatalogLoader] 做静态控制面解析：
 * - `fengbao` 无单集播放页，`VodEpisodeRef.playPageUrl` 为 `null`，直链只在内存索引；
 * - `xigua` 只接受非签名播放页，再静态提取页面内联 HTTPS m3u8；Adapter 单次解析，
 *   签名 401/403 的同源单次重取由 A0-2 的 `VodSessionController` 与播放器层负责，
 *   不在 Adapter 内重复手写 `MEDIA` 重取循环；TLS/404 同样不在此重取；
 * - `tiantang` 与 `feifan` 不进入可播放分支。
 */
class PomoSourceAdapter(
    private val loader: PomoCatalogLoader = PomoCatalogLoader(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val ttlMs: Long = DEFAULT_TTL_MS,
) : VodSourceAdapter {
    constructor(
        fetcher: VodControlHttpFetcher,
        clockMs: () -> Long = { System.currentTimeMillis() },
        ttlMs: Long = DEFAULT_TTL_MS,
    ) : this(
        loader = PomoCatalogLoader(client = fetcher, clockMs = clockMs),
        clockMs = clockMs,
        ttlMs = ttlMs,
    )
    init {
        require(ttlMs > 0L) { "ttlMs must be positive" }
    }

    override val siteKey: String = PomoSiteProfile.SITE_KEY

    override fun resolve(ref: VodEpisodeRef): VodResolveResult {
        if (ref.siteKey != PomoSiteProfile.SITE_KEY) {
            return failure(StreamResolveError.UNSUPPORTED_SOURCE, "site mismatch")
        }
        if (!PomoSiteProfile.isValidId(ref.workId) || ref.episodeId.isBlank()) {
            return failure(StreamResolveError.PARSE_ERROR, "invalid episode reference")
        }
        val handle = PomoParser.parseSourceId(ref.sourceId)
            ?: return failure(StreamResolveError.PARSE_ERROR, "invalid source reference")
        val declaredProvider = PomoSiteProfile.normalizeProvider(ref.providerId)
        val providerId = declaredProvider ?: handle.providerId
        if (providerId != handle.providerId) {
            return failure(StreamResolveError.PARSE_ERROR, "provider reference mismatch")
        }

        return when (providerId) {
            PomoSiteProfile.PROVIDER_FENGBAO -> resolveFengbao(ref)
            PomoSiteProfile.PROVIDER_XIGUA -> resolveXigua(ref)
            PomoSiteProfile.PROVIDER_TIANTANG,
            PomoSiteProfile.PROVIDER_FEIFAN,
            -> failure(StreamResolveError.UNSUPPORTED_SOURCE, "provider is not playable")
            else -> failure(StreamResolveError.UNSUPPORTED_SOURCE, "unknown provider")
        }
    }

    private fun resolveFengbao(ref: VodEpisodeRef): VodResolveResult {
        if (ref.playPageUrl != null) {
            return failure(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "fengbao must not carry a play page or media url",
            )
        }
        val mediaUrl = when (val resolved = loader.resolveDirectMedia(ref)) {
            is PomoDirectMediaResult.Failure -> {
                val error = resolved.error
                return failure(
                    error.toResolveError(),
                    error.toSafeMessage(),
                    httpCode = error.httpCodeOrNull(),
                    detailCode = error.traceErrorClass(),
                )
            }
            is PomoDirectMediaResult.Success -> resolved.mediaUrl
        }
        if (!PomoSiteProfile.isDirectHlsUrl(mediaUrl) || !VodUrlSafetyPolicy.isAllowed(mediaUrl)) {
            return failure(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "unsafe direct media url",
                detailCode = "safety_rejected",
            )
        }
        return success(
            ref = ref.copy(
                siteKey = PomoSiteProfile.SITE_KEY,
                providerId = PomoSiteProfile.PROVIDER_FENGBAO,
                playPageUrl = null,
            ),
            mediaUrl = mediaUrl,
        )
    }

    private fun resolveXigua(ref: VodEpisodeRef): VodResolveResult {
        val pageUrl = ref.playPageUrl
        if (pageUrl == null || !PomoSiteProfile.isNonSignedPlaybackPageUrl(pageUrl)) {
            return failure(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "xigua requires a non-signed play page",
            )
        }
        val uri = runCatching { java.net.URI(pageUrl) }.getOrNull()
            ?: return failure(StreamResolveError.PARSE_ERROR, "invalid play page")
        if (!"https".equals(uri.scheme, ignoreCase = true) ||
            uri.host?.equals(PomoSiteProfile.SITE_HOST, ignoreCase = true) != true ||
            (uri.port != -1 && uri.port != 443)
        ) {
            return failure(StreamResolveError.UNSUPPORTED_SOURCE, "untrusted play page host")
        }
        val gid = queryValue(uri.rawQuery, PomoSiteProfile.PLAYBACK_GID_PARAM)
            ?.takeIf(PomoSiteProfile::isValidId)
            ?: ref.workId

        return when (
            val pageResult = loader.loadPlaybackPage(
                gid = gid,
                playPageUrl = pageUrl,
                providerId = PomoSiteProfile.PROVIDER_XIGUA,
            )
        ) {
            is PomoPlaybackParseResult.Failure -> {
                val error = pageResult.error
                failure(
                    error.toResolveError(),
                    error.toSafeMessage(),
                    httpCode = error.httpCodeOrNull(),
                    detailCode = error.traceErrorClass(),
                )
            }
            is PomoPlaybackParseResult.Success -> {
                val page = pageResult.page
                if (page.gid != gid) {
                    return failure(
                        StreamResolveError.PARSE_ERROR,
                        "playback identity mismatch",
                        detailCode = "contract_mismatch",
                    )
                }
                val inline = page.inlineMediaUrl
                    ?: if (page.requiresAggregateSources) {
                        return failure(
                            StreamResolveError.UNSUPPORTED_SOURCE,
                            "playback page requires aggregate sources",
                            detailCode = "aggregate_required",
                        )
                    } else {
                        return failure(
                            StreamResolveError.UNSUPPORTED_SOURCE,
                            "playback page did not expose inline media",
                        )
                    }
                if (!PomoSiteProfile.isDirectHlsUrl(inline) ||
                    !VodUrlSafetyPolicy.isAllowed(inline)
                ) {
                    return failure(
                        StreamResolveError.UNSUPPORTED_SOURCE,
                        "unsafe inline media url",
                        detailCode = "safety_rejected",
                    )
                }
                success(
                    ref = ref.copy(
                        siteKey = PomoSiteProfile.SITE_KEY,
                        providerId = PomoSiteProfile.PROVIDER_XIGUA,
                        playPageUrl = pageUrl,
                    ),
                    mediaUrl = inline,
                )
            }
        }
    }

    private fun success(
        ref: VodEpisodeRef,
        mediaUrl: String,
    ): VodResolveResult {
        val now = clockMs()
        return VodResolveResult.Success(
            VodResolvedSession(
                episodeRef = ref,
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

    private fun queryValue(rawQuery: String?, name: String): String? {
        val query = rawQuery ?: return null
        return query.split('&')
            .asSequence()
            .mapNotNull { part ->
                val pieces = part.split('=', limit = 2)
                if (pieces.size != 2) return@mapNotNull null
                val key = runCatching {
                    java.net.URLDecoder.decode(pieces[0], Charsets.UTF_8.name())
                }.getOrNull()
                if (key != name) return@mapNotNull null
                runCatching {
                    java.net.URLDecoder.decode(pieces[1], Charsets.UTF_8.name())
                }.getOrNull()
            }
            .firstOrNull()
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
            403 -> StreamResolveError.HTTP_FORBIDDEN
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

    /** 错误信息不携带上游正文、播放页签名查询串或媒体地址。 */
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
        const val DEFAULT_TTL_MS: Long = 30_000L
        const val MIME_HLS: String = "application/vnd.apple.mpegurl"
    }
}
