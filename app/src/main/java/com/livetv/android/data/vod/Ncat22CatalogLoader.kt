package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCircuitBreaker
import com.livetv.android.domain.vod.VodCircuitLayer
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteRequestPolicies
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodWorkDetail
import java.net.URLEncoder

/** 目录单页加载结果；保留原始站点错误供熔断与适配器分层。 */
sealed interface Ncat22CatalogLoadResult {
    data class Success(
        val page: Ncat22CatalogPage,
    ) : Ncat22CatalogLoadResult

    data class Failure(
        val error: VodLoadError,
        val siteError: VodSiteError? = null,
    ) : Ncat22CatalogLoadResult
}

/**
 * ncat22 控制面 loader（A2）。
 *
 * 只组合 `PinnedHttp1ControlClient`、站点外置端点/策略与纯静态解析器。默认不注册站点、
 * 不打开门禁、不抓取媒体分片；只有调用加载入口时才可能使用注入的客户端。所有错误都
 * 收敛为脱敏的 [VodSiteError]/[VodLoadError]，非法 ID 与排除栏目在进入网络前拒绝。
 */
class Ncat22CatalogLoader(
    private val client: PinnedHttp1ControlClient = PinnedHttp1ControlClient(),
    private val endpoint: VodSiteEndpointConfig = Ncat22SiteProfile.ENDPOINT,
    private val policies: VodSiteRequestPolicies = Ncat22SiteProfile.requestPolicies(),
    private val breaker: VodCircuitBreaker? = null,
) {
    /** 单页能力的兼容入口；`page != 1` 时不发网络请求。 */
    fun loadPage(
        categoryId: String,
        page: Int = 1,
        allowHalfOpenProbe: Boolean = false,
    ): VodPageResult {
        if (page != 1) return VodPageResult.PageError(page, VodLoadError.PARSE)
        return when (val result = loadCatalogPage(categoryId, allowHalfOpenProbe)) {
            is Ncat22CatalogLoadResult.Failure ->
                VodPageResult.PageError(page, result.error)
            is Ncat22CatalogLoadResult.Success ->
                VodPageResult.Success(
                    page = page,
                    works = result.page.works,
                    hasMore = result.page.hasMore,
                )
        }
    }

    fun loadCatalogPage(
        categoryId: String,
        allowHalfOpenProbe: Boolean = false,
    ): Ncat22CatalogLoadResult {
        val categoryPath = endpoint.categoryPaths[categoryId]
        if (!Ncat22SiteProfile.isKnownCategory(categoryId) || categoryPath == null) {
            return Ncat22CatalogLoadResult.Failure(VodLoadError.PARSE)
        }
        if (Ncat22SiteProfile.isExcludedChannelPath(categoryPath)) {
            return Ncat22CatalogLoadResult.Failure(VodLoadError.PARSE)
        }
        val url = endpoint.baseUrl.trimEnd('/') + categoryPath
        return controlled(
            layer = VodCircuitLayer.CATALOG_SITE,
            key = Ncat22SiteProfile.SITE_KEY,
            allowHalfOpenProbe = allowHalfOpenProbe,
            onBlocked = { Ncat22CatalogLoadResult.Failure(VodLoadError.UPSTREAM) },
            errorOf = { (it as? Ncat22CatalogLoadResult.Failure)?.siteError },
        ) {
            when (val response = client.execute(url, policies.catalog, endpoint)) {
                is ControlHttpResult.Failure -> Ncat22CatalogLoadResult.Failure(
                    error = response.error.toLoadError(),
                    siteError = response.error,
                )
                is ControlHttpResult.Success -> Ncat22CatalogLoadResult.Success(
                    page = Ncat22Parser.parseCatalogPage(
                        html = response.response.body,
                        siteKey = Ncat22SiteProfile.SITE_KEY,
                        categoryId = categoryId,
                        baseUrl = endpoint.baseUrl,
                    ),
                )
            }
        }
    }

    fun loadPlayDetail(
        vodId: String,
        allowHalfOpenProbe: Boolean = false,
    ): Ncat22DetailResult {
        if (!Ncat22SiteProfile.isValidId(vodId)) {
            return Ncat22DetailResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "vodId"),
            )
        }
        val url = endpoint.baseUrl.trimEnd('/') + Ncat22SiteProfile.detailPagePath(vodId)
        return controlled(
            layer = VodCircuitLayer.CATALOG_SITE,
            key = Ncat22SiteProfile.SITE_KEY,
            allowHalfOpenProbe = allowHalfOpenProbe,
            onBlocked = { Ncat22DetailResult.Failure(VodSiteError.NetworkUnavailable) },
            errorOf = { (it as? Ncat22DetailResult.Failure)?.error },
        ) {
            when (val response = client.execute(url, policies.detail, endpoint)) {
                is ControlHttpResult.Failure -> Ncat22DetailResult.Failure(response.error)
                is ControlHttpResult.Success -> Ncat22Parser.parseDetailPage(
                    html = response.response.body,
                    requestedVodId = vodId,
                    baseUrl = endpoint.baseUrl,
                )
            }
        }
    }

    /** 供详情协调器消费；签名页 URL 参数不参与请求，固定使用站点规范详情路径。 */
    fun loadDetail(
        workId: String,
        @Suppress("UNUSED_PARAMETER") detailPageUrl: String = "",
        allowHalfOpenProbe: Boolean = false,
    ): VodDetailResult = when (val result = loadPlayDetail(workId, allowHalfOpenProbe)) {
        is Ncat22DetailResult.Failure -> VodDetailResult.Failure(result.error.toLoadError())
        is Ncat22DetailResult.Success -> {
            val detail = result.detail
            val groups = detail.toSourceGroups()
            val primaryEpisodes = groups.firstOrNull()?.episodes.orEmpty()
            val seasons = if (primaryEpisodes.isEmpty()) {
                emptyList()
            } else {
                listOf(VodSeason(seasonNumber = 1, title = "第 1 季", episodes = primaryEpisodes))
            }
            VodDetailResult.Success(
                VodWorkDetail(
                    siteKey = Ncat22SiteProfile.SITE_KEY,
                    workId = detail.vodId,
                    title = detail.title,
                    posterUrl = detail.posterUrl,
                    synopsis = detail.synopsis,
                    seasons = seasons,
                    sourcesState = VodAsyncSourcesState.Loaded(groups),
                ),
            )
        }
    }

    fun loadPlaybackPage(
        vodId: String,
        sourceId: String,
        episodeId: String,
        allowHalfOpenProbe: Boolean = false,
    ): Ncat22PlaybackParseResult = loadPlaybackPage(
        vodId = vodId,
        sourceId = sourceId,
        episodeId = episodeId,
        providerId = sourceId,
        allowHalfOpenProbe = allowHalfOpenProbe,
    )

    fun loadPlaybackPage(
        vodId: String,
        sourceId: String,
        episodeId: String,
        providerId: String,
        allowHalfOpenProbe: Boolean = false,
    ): Ncat22PlaybackParseResult {
        if (!Ncat22SiteProfile.isValidId(vodId) ||
            !Ncat22SiteProfile.isValidId(sourceId) ||
            !Ncat22SiteProfile.isValidId(episodeId)
        ) {
            return Ncat22PlaybackParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.PLAYBACK_PAGE, "playPage"),
            )
        }
        val path = Ncat22SiteProfile.playPagePath(vodId, sourceId, episodeId)
        val url = endpoint.baseUrl.trimEnd('/') + path
        val breakerKey = providerId.ifBlank { sourceId }
        return controlled(
            layer = VodCircuitLayer.PLAYBACK_PROVIDER,
            key = breakerKey,
            allowHalfOpenProbe = allowHalfOpenProbe,
            onBlocked = { Ncat22PlaybackParseResult.Failure(VodSiteError.NetworkUnavailable) },
            errorOf = { (it as? Ncat22PlaybackParseResult.Failure)?.error },
        ) {
            when (val response = client.execute(url, policies.playbackPage, endpoint)) {
                is ControlHttpResult.Failure -> Ncat22PlaybackParseResult.Failure(response.error)
                is ControlHttpResult.Success -> Ncat22Parser.parsePlaybackPage(
                    html = response.response.body,
                    vodId = vodId,
                    sourceId = sourceId,
                    episodeId = episodeId,
                )
            }
        }
    }

    fun loadSearchPage(
        keyword: String,
        token: String? = null,
        allowHalfOpenProbe: Boolean = false,
    ): Ncat22SearchParseResult {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) {
            return Ncat22SearchParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "k"),
            )
        }
        val url = searchUrl(trimmed, token)
        return controlled(
            layer = VodCircuitLayer.CATALOG_SITE,
            key = Ncat22SiteProfile.SITE_KEY,
            allowHalfOpenProbe = allowHalfOpenProbe,
            onBlocked = { Ncat22SearchParseResult.Failure(VodSiteError.NetworkUnavailable) },
            errorOf = { (it as? Ncat22SearchParseResult.Failure)?.error },
        ) {
            when (val response = client.execute(url, policies.catalog, endpoint)) {
                is ControlHttpResult.Failure -> Ncat22SearchParseResult.Failure(response.error)
                is ControlHttpResult.Success -> Ncat22Parser.parseSearchPage(
                    html = response.response.body,
                    baseUrl = endpoint.baseUrl,
                )
            }
        }
    }

    private fun searchUrl(keyword: String, token: String?): String {
        val encodedKeyword = URLEncoder.encode(keyword, Charsets.UTF_8.name())
        val tokenPart = token
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { "&" + Ncat22SiteProfile.SEARCH_TOKEN_PARAM + "=" + URLEncoder.encode(it, Charsets.UTF_8.name()) }
            .orEmpty()
        return endpoint.baseUrl.trimEnd('/') + Ncat22SiteProfile.SEARCH_PATH +
            "?" + Ncat22SiteProfile.SEARCH_KEYWORD_PARAM + "=" + encodedKeyword + tokenPart
    }

    private fun <T> controlled(
        layer: VodCircuitLayer,
        key: String,
        allowHalfOpenProbe: Boolean,
        onBlocked: () -> T,
        errorOf: (T) -> VodSiteError?,
        execute: () -> T,
    ): T {
        val activeBreaker = breaker ?: return execute()
        var probeGranted = false
        if (activeBreaker.isOpen(layer, key)) {
            if (!allowHalfOpenProbe) return onBlocked()
            if (!activeBreaker.tryHalfOpenProbe(layer, key)) return onBlocked()
            probeGranted = true
        }
        var recorded = false
        try {
            val result = execute()
            val error = errorOf(result)
            if (error == null) {
                activeBreaker.recordSuccess(layer, key)
                recorded = true
            } else if (countsForBreaker(layer, error)) {
                activeBreaker.recordFailure(layer, key, error)
                recorded = true
            } else if (probeGranted) {
                activeBreaker.releaseHalfOpenProbe(layer, key)
                recorded = true
            }
            return result
        } finally {
            if (probeGranted && !recorded) {
                activeBreaker.releaseHalfOpenProbe(layer, key)
            }
        }
    }

    private fun countsForBreaker(layer: VodCircuitLayer, error: VodSiteError): Boolean {
        if (error == VodSiteError.NetworkUnavailable || error is VodSiteError.Timeout) return false
        if (layer != VodCircuitLayer.CATALOG_SITE) return true
        return when (error) {
            VodSiteError.GeoOrRoleBlocked,
            VodSiteError.SignedUrlExpired,
            VodSiteError.NoTrustedMatch,
            VodSiteError.EmptyPlayableSources,
            is VodSiteError.AmbiguousMatch,
            -> false
            else -> true
        }
    }

    private fun VodSiteError.toLoadError(): VodLoadError = when (this) {
        VodSiteError.NetworkUnavailable -> VodLoadError.NETWORK
        is VodSiteError.Timeout -> VodLoadError.TIMEOUT
        is VodSiteError.ContractMismatch -> VodLoadError.PARSE
        else -> VodLoadError.UPSTREAM
    }
}
