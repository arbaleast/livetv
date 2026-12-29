package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCircuitBreaker
import com.livetv.android.domain.vod.VodCircuitLayer
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteRequestPolicies
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodWorkDetail
import java.net.URLEncoder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/** 目录页抓取/解析结果；保留原始站点错误供适配器映射与熔断分类。 */
sealed interface IkanbotCatalogLoadResult {
    data class Success(
        val pageNumber: Int,
        val pageCursor: String?,
        val page: IkanbotCatalogPage,
    ) : IkanbotCatalogLoadResult

    data class Failure(
        val pageNumber: Int,
        val error: VodLoadError,
        val siteError: VodSiteError? = null,
    ) : IkanbotCatalogLoadResult
}

/**
 * Ikanbot 控制面 loader（A1-2）。
 *
 * 只组合 `PinnedHttp1ControlClient` + `IkanbotSiteProfile` 的端点/请求策略 + 纯离线解析器，
 * 不注册站点、不修改 `VodSiteGate`、不抓取媒体分片。默认构造不发起任何网络请求，只有调用
 * `loadPage` / `loadDetail` / `loadResolve` 时才会使用注入的客户端。
 *
 * 所有控制面失败都收敛为脱敏的 [VodSiteError] / [VodLoadError]；不记录原始 HTML、Cookie、
 * e_token 或上游 URL。分类错误、非法游标与非法 videoId 在进入网络前先生成失败结果。
 */
class IkanbotCatalogLoader(
    private val client: VodControlHttpFetcher = PinnedHttp1ControlClient(),
    private val endpoint: VodSiteEndpointConfig = IkanbotSiteProfile.ENDPOINT,
    private val policies: VodSiteRequestPolicies = IkanbotSiteProfile.requestPolicies(),
    private val breaker: VodCircuitBreaker? = null,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val resolveCacheTtlMs: Long = DEFAULT_RESOLVE_CACHE_TTL_MS,
    private val resolveCacheMaxEntries: Int = DEFAULT_RESOLVE_CACHE_MAX_ENTRIES,
) {
    private data class CachedResolveEntry(
        val result: IkanbotResolveParseResult.Success,
        val createdAtMs: Long,
        val expiresAtMs: Long,
    )

    private val resolveCacheLock = Any()
    private val resolveCache = object : LinkedHashMap<String, CachedResolveEntry>(
        resolveCacheMaxEntries.coerceAtLeast(1),
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, CachedResolveEntry>?,
        ): Boolean = size > resolveCacheMaxEntries.coerceAtLeast(1)
    }
    private val inFlightSources = ConcurrentHashMap<String, CompletableFuture<IkanbotResolveParseResult>>()

    private fun getCachedResolve(videoId: String): IkanbotResolveParseResult.Success? {
        val now = clockMs()
        return synchronized(resolveCacheLock) {
            val entry = resolveCache[videoId] ?: return@synchronized null
            if (now in entry.createdAtMs until entry.expiresAtMs) {
                // 命中时不延长 expiresAtMs
                entry.result
            } else {
                resolveCache.remove(videoId)
                null
            }
        }
    }

    private fun putCachedResolve(videoId: String, result: IkanbotResolveParseResult.Success) {
        if (resolveCacheTtlMs <= 0L) return
        val now = clockMs()
        synchronized(resolveCacheLock) {
            resolveCache[videoId] = CachedResolveEntry(
                result = result,
                createdAtMs = now,
                expiresAtMs = now + resolveCacheTtlMs,
            )
        }
    }
    fun loadPage(categoryId: String, page: Int, allowHalfOpenProbe: Boolean = false): VodPageResult {
        if (page < 1) return VodPageResult.PageError(page, VodLoadError.PARSE)
        val cursor = try {
            IkanbotParser.encodePageCursor(page)
        } catch (_: IllegalArgumentException) {
            return VodPageResult.PageError(page, VodLoadError.PARSE)
        }
        return toPageResult(loadCatalogPage(categoryId, cursor, page, allowHalfOpenProbe))
    }

    fun loadPage(
        categoryId: String,
        pageCursor: String?,
        allowHalfOpenProbe: Boolean = false,
    ): VodPageResult {
        val page = try {
            IkanbotParser.decodePageCursor(pageCursor)
        } catch (_: IllegalArgumentException) {
            return VodPageResult.PageError(1, VodLoadError.PARSE)
        }
        return toPageResult(loadCatalogPage(categoryId, pageCursor, page, allowHalfOpenProbe))
    }

    fun loadCatalogPage(
        categoryId: String,
        page: Int,
        allowHalfOpenProbe: Boolean = false,
    ): IkanbotCatalogLoadResult {
        if (page < 1) return IkanbotCatalogLoadResult.Failure(page, VodLoadError.PARSE)
        val cursor = try {
            IkanbotParser.encodePageCursor(page)
        } catch (_: IllegalArgumentException) {
            return IkanbotCatalogLoadResult.Failure(page, VodLoadError.PARSE)
        }
        return loadCatalogPage(categoryId, cursor, page, allowHalfOpenProbe)
    }

    fun loadCatalogPage(
        categoryId: String,
        pageCursor: String?,
        allowHalfOpenProbe: Boolean = false,
    ): IkanbotCatalogLoadResult {
        val page = try {
            IkanbotParser.decodePageCursor(pageCursor)
        } catch (_: IllegalArgumentException) {
            return IkanbotCatalogLoadResult.Failure(1, VodLoadError.PARSE)
        }
        return loadCatalogPage(categoryId, pageCursor, page, allowHalfOpenProbe)
    }

    private fun loadCatalogPage(
        categoryId: String,
        pageCursor: String?,
        pageNumber: Int,
        allowHalfOpenProbe: Boolean,
    ): IkanbotCatalogLoadResult {
        if (!IkanbotSiteProfile.isKnownCategory(categoryId)) {
            return IkanbotCatalogLoadResult.Failure(pageNumber, VodLoadError.PARSE)
        }
        val url = try {
            pageUrl(categoryId, pageCursor)
        } catch (_: IllegalArgumentException) {
            return IkanbotCatalogLoadResult.Failure(pageNumber, VodLoadError.PARSE)
        }
        return controlled(
            onBlocked = {
                IkanbotCatalogLoadResult.Failure(pageNumber, VodLoadError.UPSTREAM)
            },
            execute = {
                when (val result = client.execute(url, policies.catalog, endpoint)) {
                    is ControlHttpResult.Failure -> {
                        IkanbotCatalogLoadResult.Failure(
                            pageNumber = pageNumber,
                            error = result.error.toLoadError(),
                            siteError = result.error,
                        )
                    }
                    is ControlHttpResult.Success -> {
                        val page = IkanbotParser.parseCatalogPage(
                            html = result.response.body,
                            siteKey = IkanbotSiteProfile.SITE_KEY,
                            categoryId = categoryId,
                            pageCursor = pageCursor,
                            baseUrl = endpoint.baseUrl,
                        )
                        IkanbotCatalogLoadResult.Success(pageNumber, pageCursor, page)
                    }
                }
            },
            errorOf = { result ->
                when (result) {
                    is IkanbotCatalogLoadResult.Success -> null
                    is IkanbotCatalogLoadResult.Failure -> result.siteError
                }
            },
            allowHalfOpenProbe = allowHalfOpenProbe,
        )
    }

    fun searchPage(
        query: String,
        page: Int = 1,
        allowHalfOpenProbe: Boolean = false,
    ): VodSearchPageResult {
        if (page != 1 || query.isBlank()) {
            return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        }
        val url = endpoint.baseUrl.trimEnd('/') + IkanbotSiteProfile.SEARCH_PATH +
            "?" + IkanbotSiteProfile.SEARCH_QUERY_PARAM + "=" +
            URLEncoder.encode(query.trim(), Charsets.UTF_8.name())
        val result = controlled(
            onBlocked = { IkanbotSearchParseResult.Failure(VodSiteError.NetworkUnavailable) },
            execute = {
                when (val response = client.execute(url, policies.catalog, endpoint)) {
                    is ControlHttpResult.Failure ->
                        IkanbotSearchParseResult.Failure(response.error)
                    is ControlHttpResult.Success ->
                        IkanbotParser.parseSearchPage(
                            html = response.response.body,
                            baseUrl = endpoint.baseUrl,
                        )
                }
            },
            errorOf = { (it as? IkanbotSearchParseResult.Failure)?.error },
            allowHalfOpenProbe = allowHalfOpenProbe,
        )
        return when (result) {
            is IkanbotSearchParseResult.Failure ->
                VodSearchPageResult.PageError(1, result.error.toLoadError())
            is IkanbotSearchParseResult.Success ->
                VodSearchPageResult.Success(
                    page = 1,
                    works = result.page.works,
                    hasMore = false,
                )
        }
    }

    fun loadPlayDetail(
        videoId: String,
        allowHalfOpenProbe: Boolean = false,
    ): IkanbotDetailResult {
        if (!IkanbotSiteProfile.isValidVideoId(videoId)) {
            return IkanbotDetailResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "videoId"),
            )
        }
        val url = detailUrl(videoId)
        return controlled(
            onBlocked = {
                IkanbotDetailResult.Failure(
                    VodSiteError.NetworkUnavailable,
                )
            },
            execute = {
                when (val result = client.execute(url, policies.detail, endpoint)) {
                    is ControlHttpResult.Failure -> IkanbotDetailResult.Failure(result.error)
                    is ControlHttpResult.Success -> IkanbotParser.parsePlayDetail(
                        html = result.response.body,
                        requestedVideoId = videoId,
                    )
                }
            },
            errorOf = { result ->
                (result as? IkanbotDetailResult.Failure)?.error
            },
            allowHalfOpenProbe = allowHalfOpenProbe,
        )
    }

    /**
     * 供目录协调器消费的详情入口。
     *
     * 详情页先提供标题与 `mtype`，随后立即请求 `getResN` 并回填线路/选集。
     * `getResN` 失败时保留详情基础信息，以 [VodAsyncSourcesState.Failed] 显式暴露错误，
     * 避免停留在 Idle 的“正在准备播放来源”；详情页缺失 `mtype` 等契约错误按失败返回。
     */
    fun loadDetail(
        workId: String,
        @Suppress("UNUSED_PARAMETER") detailPageUrl: String,
        allowHalfOpenProbe: Boolean = false,
    ): VodDetailResult {
        return when (val result = loadPlayDetail(workId, allowHalfOpenProbe)) {
            is IkanbotDetailResult.Failure -> {
                val detailCode = when (val err = result.error) {
                    is VodSiteError.ContractMismatch -> "detail_missing_${err.missingField}"
                    is VodSiteError.Timeout -> "detail_timeout"
                    VodSiteError.NetworkUnavailable -> "detail_network"
                    is VodSiteError.HttpStatus -> "detail_http_${err.code}"
                    else -> "detail_blocked"
                }
                VodDetailResult.Failure(result.error.toLoadError(), detailCode = detailCode)
            }
            is IkanbotDetailResult.Success -> {
                val detail = result.detail
                when (
                    val resolved = loadResolveWithFallback(
                        videoId = detail.videoId,
                        parsedMType = detail.mType,
                        allowHalfOpenProbe = allowHalfOpenProbe,
                        stage = VodRequestStage.DETAIL,
                    )
                ) {
                    is IkanbotResolveParseResult.Failure -> VodDetailResult.Success(
                        VodWorkDetail(
                            siteKey = IkanbotSiteProfile.SITE_KEY,
                            workId = detail.videoId,
                            title = detail.title,
                            posterUrl = "",
                            synopsis = "",
                            seasons = emptyList(),
                            sourcesState = VodAsyncSourcesState.Failed(resolved.error),
                        ),
                    )

                    is IkanbotResolveParseResult.Success -> {
                        putCachedResolve(detail.videoId, resolved)
                        val groups = resolved.groups
                        val primaryEpisodes = groups.firstOrNull()?.episodes.orEmpty()
                        val seasons = if (primaryEpisodes.isEmpty()) {
                            emptyList()
                        } else {
                            listOf(VodSeason(seasonNumber = 1, title = "第 1 季", episodes = primaryEpisodes))
                        }
                        VodDetailResult.Success(
                            VodWorkDetail(
                                siteKey = IkanbotSiteProfile.SITE_KEY,
                                workId = detail.videoId,
                                title = detail.title,
                                posterUrl = "",
                                synopsis = "",
                                seasons = seasons,
                                sourcesState = resolved.sourcesState,
                            ),
                        )
                    }
                }
            }
        }
    }

    fun loadResolve(
        videoId: String,
        mType: Int,
        allowHalfOpenProbe: Boolean = false,
        stage: VodRequestStage = VodRequestStage.RESOLVE,
    ): IkanbotResolveParseResult {
        if (!IkanbotSiteProfile.isValidVideoId(videoId)) {
            return IkanbotResolveParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "videoId"),
            )
        }
        if (mType != 1 && mType != 2) {
            return IkanbotResolveParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "mtype"),
            )
        }
        val url = resolveUrl(videoId, mType)
        return controlled(
            onBlocked = {
                IkanbotResolveParseResult.Failure(VodSiteError.NetworkUnavailable)
            },
            execute = {
                when (val result = client.execute(url, policies.resolve.copy(stage = stage), endpoint)) {
                    is ControlHttpResult.Failure -> IkanbotResolveParseResult.Failure(result.error)
                    is ControlHttpResult.Success -> IkanbotParser.parseGetResN(
                        json = result.response.body,
                        requestedVideoId = videoId,
                        siteKey = IkanbotSiteProfile.SITE_KEY,
                        baseUrl = endpoint.baseUrl,
                    )
                }
            },
            errorOf = { result ->
                (result as? IkanbotResolveParseResult.Failure)?.error
            },
            allowHalfOpenProbe = allowHalfOpenProbe,
        )
    }

    /**
     * 先查进程内有界 LRU 缓存与单飞表；未命中或 `forceRefresh = true` 时才执行
     * `loadPlayDetail` + `loadResolve`，成功结果写入缓存，失败不缓存。
     */
    fun loadSources(
        videoId: String,
        allowHalfOpenProbe: Boolean = false,
        forceRefresh: Boolean = false,
    ): IkanbotResolveParseResult {
        if (!forceRefresh) {
            getCachedResolve(videoId)?.let { return it }
            inFlightSources[videoId]?.let { return it.get() }
        }
        val created = CompletableFuture<IkanbotResolveParseResult>()
        if (!forceRefresh) {
            val existing = inFlightSources.putIfAbsent(videoId, created)
            if (existing != null) return existing.get()
        } else {
            inFlightSources[videoId] = created
        }
        return try {
            val fresh = when (val detail = loadPlayDetail(videoId, allowHalfOpenProbe)) {
                is IkanbotDetailResult.Failure -> IkanbotResolveParseResult.Failure(detail.error)
                is IkanbotDetailResult.Success -> loadResolveWithFallback(videoId, detail.detail.mType, allowHalfOpenProbe)
            }
            if (fresh is IkanbotResolveParseResult.Success) {
                putCachedResolve(videoId, fresh)
            }
            created.complete(fresh)
            fresh
        } catch (t: Throwable) {
            created.completeExceptionally(t)
            throw t
        } finally {
            inFlightSources.remove(videoId, created)
        }
    }

    /**
     * 受限 mtype 探测：
     * - 页面已提取标准值 `1` 或 `2` 时仅发 1 次 `getResN`（零额外请求）；
     * - 缺失或非 `1/2` 正整数（如 `3`/`4`）时，最多按 `2 -> 1` 探测 2 次，且每次前检查取消信号。
     */
    private fun loadResolveWithFallback(
        videoId: String,
        parsedMType: Int?,
        allowHalfOpenProbe: Boolean,
        stage: VodRequestStage = VodRequestStage.RESOLVE,
    ): IkanbotResolveParseResult {
        if (parsedMType == 1 || parsedMType == 2) {
            return loadResolve(videoId, parsedMType, allowHalfOpenProbe, stage)
        }
        val candidates = listOf(2, 1)
        var lastResult: IkanbotResolveParseResult? = null
        for (candidate in candidates) {
            if (com.livetv.android.domain.vod.VodControlCancellation.isCancelled()) {
                return IkanbotResolveParseResult.Failure(VodSiteError.NetworkUnavailable)
            }
            val attempt = loadResolve(videoId, candidate, allowHalfOpenProbe, stage)
            if (attempt is IkanbotResolveParseResult.Success && attempt.groups.isNotEmpty()) {
                return attempt
            }
            lastResult = attempt
        }
        return lastResult ?: IkanbotResolveParseResult.Failure(
            VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "detail_resolve_empty_mtype_fallback"),
        )
    }

    private fun toPageResult(result: IkanbotCatalogLoadResult): VodPageResult =
        when (result) {
            is IkanbotCatalogLoadResult.Failure -> VodPageResult.PageError(result.pageNumber, result.error)
            is IkanbotCatalogLoadResult.Success -> VodPageResult.Success(
                page = result.pageNumber,
                works = result.page.works,
                hasMore = result.page.hasMore,
            )
        }

    private fun pageUrl(categoryId: String, pageCursor: String?): String {
        val categoryPath = endpoint.categoryPaths[categoryId]
            ?: throw IllegalArgumentException("unknown category")
        val page = IkanbotParser.decodePageCursor(pageCursor)
        val pagePath = if (page == 1) {
            categoryPath
        } else {
            require(categoryPath.endsWith(".html")) { "category path must end with .html" }
            categoryPath.removeSuffix(".html") + "-p-$page.html"
        }
        return endpoint.baseUrl.trimEnd('/') + pagePath
    }

    private fun detailUrl(videoId: String): String =
        endpoint.baseUrl.trimEnd('/') + IkanbotSiteProfile.detailPagePath(videoId)

    private fun resolveUrl(videoId: String, mType: Int): String =
        endpoint.baseUrl.trimEnd('/') + IkanbotSiteProfile.RESOLVE_PATH +
            "?videoId=" + URLEncoder.encode(videoId, Charsets.UTF_8.name()) + "&mtype=$mType"

    private fun <T> controlled(
        onBlocked: () -> T,
        execute: () -> T,
        errorOf: (T) -> VodSiteError?,
        allowHalfOpenProbe: Boolean,
    ): T {
        val activeBreaker = breaker ?: return execute()
        val key = IkanbotSiteProfile.SITE_KEY
        var probeGranted = false
        if (activeBreaker.isOpen(VodCircuitLayer.CATALOG_SITE, key)) {
            if (!allowHalfOpenProbe) return onBlocked()
            if (!activeBreaker.tryHalfOpenProbe(VodCircuitLayer.CATALOG_SITE, key)) {
                return onBlocked()
            }
            probeGranted = true
        }
        var recorded = false
        try {
            val result = execute()
            val error = errorOf(result)
            if (error == null) {
                activeBreaker.recordSuccess(VodCircuitLayer.CATALOG_SITE, key)
                recorded = true
            } else if (countsForCatalogBreaker(error)) {
                activeBreaker.recordFailure(VodCircuitLayer.CATALOG_SITE, key, error)
                recorded = true
            } else if (probeGranted) {
                activeBreaker.releaseHalfOpenProbe(VodCircuitLayer.CATALOG_SITE, key)
                recorded = true
            }
            return result
        } finally {
            if (probeGranted && !recorded) {
                activeBreaker.releaseHalfOpenProbe(VodCircuitLayer.CATALOG_SITE, key)
            }
        }
    }

    private fun countsForCatalogBreaker(error: VodSiteError): Boolean = when (error) {
        VodSiteError.NetworkUnavailable,
        is VodSiteError.Timeout,
        VodSiteError.GeoOrRoleBlocked,
        VodSiteError.SignedUrlExpired,
        VodSiteError.NoTrustedMatch,
        VodSiteError.EmptyPlayableSources,
        is VodSiteError.AmbiguousMatch -> false
        else -> true
    }

    private fun VodSiteError.toLoadError(): VodLoadError = when (this) {
        VodSiteError.NetworkUnavailable,
        is VodSiteError.TlsOrSafetyReject -> VodLoadError.NETWORK
        is VodSiteError.Timeout -> VodLoadError.TIMEOUT
        is VodSiteError.ContractMismatch -> VodLoadError.PARSE
        else -> VodLoadError.UPSTREAM
    }

    companion object {
        const val DEFAULT_RESOLVE_CACHE_TTL_MS: Long = 60_000L
        const val DEFAULT_RESOLVE_CACHE_MAX_ENTRIES: Int = 32
    }
}
