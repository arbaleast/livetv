package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCircuitBreaker
import com.livetv.android.domain.vod.VodCircuitLayer
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodMatchCandidate
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteRequestPolicies
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodWorkDetail
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 栏目加载结果；同时保留脱敏站点错误供熔断/测试断言。 */
sealed interface PomoCatalogLoadResult {
    data class Success(val page: PomoCatalogPage) : PomoCatalogLoadResult
    data class Failure(
        val error: VodLoadError,
        val siteError: VodSiteError? = null,
    ) : PomoCatalogLoadResult
}

/** `fengbao` 直链解析结果；保留站点侧具体失败原因供适配器透传与诊断。 */
sealed interface PomoDirectMediaResult {
    data class Success(val mediaUrl: String) : PomoDirectMediaResult
    data class Failure(val error: VodSiteError) : PomoDirectMediaResult
}

/** 异步来源请求的取消句柄。 */
fun interface PomoSecondaryHandle {
    fun cancel()
}

/** 可取消的调度任务。 */
fun interface PomoCancellable {
    fun cancel()
}

/**
 * 二级来源加载的调度接口。
 *
 * 生产默认实现把防抖计时与网络任务分到独立守护线程；测试可注入确定性调度器。
 */
interface PomoSecondaryScheduler {
    fun schedule(delayMs: Long, task: () -> Unit): PomoCancellable
    fun execute(task: () -> Unit)
}

/**
 * 异步装载二级来源所需的全部基础元数据。
 *
 * `generation` 由详情页协调器递增；同一 `(siteKey, workId, generation)` 的重复浏览请求会
 * 合并为一次网络任务，旧世代结果在回调前丢弃。
 */
data class PomoSecondaryRequest(
    val siteKey: String = PomoSiteProfile.SITE_KEY,
    val workId: String,
    val title: String,
    val year: Int?,
    val area: String? = null,
    val genres: List<String> = emptyList(),
    val keyword: String = "",
    val generation: Long = 1L,
)

private class PomoPendingEntry(
    val key: String,
    val request: PomoSecondaryRequest,
) {
    val callbacks = ArrayList<(VodAsyncSourcesState) -> Unit>()
    var scheduled: PomoCancellable? = null
    var canceled: Boolean = false
    var started: Boolean = false
}

private data class PomoCachedSources(
    val generation: Long,
    val contents: List<PomoSourceContent>,
    val expiresAtMs: Long,
)

private class PomoDefaultSecondaryScheduler(maxConcurrent: Int) : PomoSecondaryScheduler {
    private val timer = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "pomo-secondary-timer").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val workers = Executors.newFixedThreadPool(maxConcurrent) { runnable ->
        Thread(runnable, "pomo-secondary-worker").apply { isDaemon = true }
    }

    override fun schedule(delayMs: Long, task: () -> Unit): PomoCancellable {
        val future = timer.schedule(
            { task() },
            delayMs.coerceAtLeast(0L),
            TimeUnit.MILLISECONDS,
        )
        return PomoCancellable { future.cancel(false) }
    }

    override fun execute(task: () -> Unit) {
        workers.execute(task)
    }
}

/**
 * pomo 控制面加载器（A3）。
 *
 * 首屏只取目录/详情基础元数据；聚合来源通过 `auto_search` + 逐来源 `auto_detail` 在详情
 * 之后异步加载。加载器不调用第三方 parse API，不执行页面脚本，也不访问媒体分片；
 * `fengbao` 直链只在内存索引中保留，不写入 `VodEpisodeRef`。
 */
class PomoCatalogLoader(
    private val client: PinnedHttp1ControlClient = PinnedHttp1ControlClient(),
    private val endpoint: VodSiteEndpointConfig = PomoSiteProfile.ENDPOINT,
    private val policies: VodSiteRequestPolicies = PomoSiteProfile.requestPolicies(),
    private val breaker: VodCircuitBreaker? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
    scheduler: PomoSecondaryScheduler? = null,
    private val sourceCacheTtlMs: Long = DEFAULT_SOURCE_CACHE_TTL_MS,
    private val sourceCacheMaxEntries: Int = DEFAULT_SOURCE_CACHE_MAX_ENTRIES,
) {
    init {
        require(debounceMs >= 0L) { "debounceMs must not be negative" }
        require(maxConcurrent > 0) { "maxConcurrent must be positive" }
        require(sourceCacheTtlMs > 0L) { "sourceCacheTtlMs must be positive" }
        require(sourceCacheMaxEntries > 0) { "sourceCacheMaxEntries must be positive" }
    }

    private val scheduler: PomoSecondaryScheduler =
        scheduler ?: PomoDefaultSecondaryScheduler(maxConcurrent)
    private val lock = Any()
    private val generationByWork = mutableMapOf<String, Long>()
    private val entriesByKey = LinkedHashMap<String, PomoPendingEntry>()
    private val readyQueue = ArrayDeque<PomoPendingEntry>()
    private val sourceCache = LinkedHashMap<String, PomoCachedSources>()
    private val cooldownUntilMs = mutableMapOf<String, Long>()
    private var activeCount = 0

    /** 栏目单页加载，游标在进入网络前校验；非法游标不会变成首页请求。 */
    fun loadCatalogPage(
        categoryId: String,
        pageCursor: String? = null,
        allowHalfOpenProbe: Boolean = false,
    ): PomoCatalogLoadResult {
        if (!PomoSiteProfile.isKnownCategory(categoryId)) {
            return PomoCatalogLoadResult.Failure(
                error = VodLoadError.PARSE,
                siteError = VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "category"),
            )
        }
        val page = try {
            PomoSiteProfile.decodePageCursor(pageCursor)
        } catch (_: IllegalArgumentException) {
            return PomoCatalogLoadResult.Failure(
                error = VodLoadError.PARSE,
                siteError = VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "pageCursor"),
            )
        }
        val path = PomoSiteProfile.categoryPagePath(categoryId, PomoSiteProfile.encodePageCursor(page))
        val url = endpoint.baseUrl.trimEnd('/') + path
        return controlled(
            layer = VodCircuitLayer.CATALOG_SITE,
            key = PomoSiteProfile.SITE_KEY,
            allowHalfOpenProbe = allowHalfOpenProbe,
            onBlocked = { PomoCatalogLoadResult.Failure(VodLoadError.UPSTREAM) },
            errorOf = { (it as? PomoCatalogLoadResult.Failure)?.siteError },
        ) {
            when (val response = client.execute(url, policies.catalog, endpoint)) {
                is ControlHttpResult.Failure -> PomoCatalogLoadResult.Failure(
                    error = response.error.toLoadError(),
                    siteError = response.error,
                )
                is ControlHttpResult.Success -> when (
                    val parsed = PomoParser.parseCatalogPage(
                        html = response.response.body,
                        categoryId = categoryId,
                        baseUrl = endpoint.baseUrl,
                        currentCursor = pageCursor,
                    )
                ) {
                    is PomoCatalogParseResult.Failure -> PomoCatalogLoadResult.Failure(
                        error = parsed.error.toLoadError(),
                        siteError = parsed.error,
                    )
                    is PomoCatalogParseResult.Success -> PomoCatalogLoadResult.Success(parsed.page)
                }
            }
        }
    }

    fun loadPage(
        categoryId: String,
        pageCursor: String? = null,
        allowHalfOpenProbe: Boolean = false,
    ): VodPageResult {
        val pageNumber = try {
            PomoSiteProfile.decodePageCursor(pageCursor)
        } catch (_: IllegalArgumentException) {
            return VodPageResult.PageError(0, VodLoadError.PARSE)
        }
        return when (val result = loadCatalogPage(categoryId, pageCursor, allowHalfOpenProbe)) {
            is PomoCatalogLoadResult.Failure ->
                VodPageResult.PageError(pageNumber, result.error)
            is PomoCatalogLoadResult.Success ->
                VodPageResult.Success(pageNumber, result.page.works, result.page.hasMore)
        }
    }

    fun searchPage(
        query: String,
        page: Int = 1,
        allowHalfOpenProbe: Boolean = false,
    ): VodSearchPageResult {
        if (page != 1 || query.isBlank()) {
            return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        }
        val url = withEndpoint(PomoSiteProfile.searchUrl(query))
        val result = controlled(
            layer = VodCircuitLayer.CATALOG_SITE,
            key = PomoSiteProfile.SITE_KEY,
            allowHalfOpenProbe = allowHalfOpenProbe,
            onBlocked = { PomoSearchParseResult.Failure(VodSiteError.NetworkUnavailable) },
            errorOf = { (it as? PomoSearchParseResult.Failure)?.error },
        ) {
            when (val response = client.execute(url, policies.catalog, endpoint)) {
                is ControlHttpResult.Failure -> PomoSearchParseResult.Failure(response.error)
                is ControlHttpResult.Success -> PomoParser.parseSearchPage(
                    html = response.response.body,
                    baseUrl = endpoint.baseUrl,
                )
            }
        }
        return when (result) {
            is PomoSearchParseResult.Failure ->
                VodSearchPageResult.PageError(1, result.error.toLoadError())
            is PomoSearchParseResult.Success ->
                VodSearchPageResult.Success(1, result.page.works, hasMore = false)
        }
    }

    /** 详情基础元数据；永不触发聚合来源或播放页请求。 */
    fun loadBaseDetail(
        workId: String,
        allowHalfOpenProbe: Boolean = false,
    ): PomoDetailParseResult {
        if (!PomoSiteProfile.isValidId(workId)) {
            return PomoDetailParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "workId"),
            )
        }
        val url = endpoint.baseUrl.trimEnd('/') + PomoSiteProfile.detailPagePath(workId)
        return controlled(
            layer = VodCircuitLayer.CATALOG_SITE,
            key = PomoSiteProfile.SITE_KEY,
            allowHalfOpenProbe = allowHalfOpenProbe,
            onBlocked = { PomoDetailParseResult.Failure(VodSiteError.NetworkUnavailable) },
            errorOf = { (it as? PomoDetailParseResult.Failure)?.error },
        ) {
            when (val response = client.execute(url, policies.detail, endpoint)) {
                is ControlHttpResult.Failure -> PomoDetailParseResult.Failure(response.error)
                is ControlHttpResult.Success -> PomoParser.parseDetailPage(
                    html = response.response.body,
                    requestedGid = workId,
                    baseUrl = endpoint.baseUrl,
                )
            }
        }
    }

    /**
     * 供详情协调器消费的 L2 结果。
     *
     * 这里只返回基础元数据，`sourcesState` 固定为 [VodAsyncSourcesState.Idle]，由调用方
     * 再以 [requestSecondarySources] 触发二级来源；二级来源失败不会覆盖本结果。
     */
    fun loadDetail(
        workId: String,
        @Suppress("UNUSED_PARAMETER") detailPageUrl: String = "",
        allowHalfOpenProbe: Boolean = false,
    ): VodDetailResult = when (val result = loadBaseDetail(workId, allowHalfOpenProbe)) {
        is PomoDetailParseResult.Failure ->
            VodDetailResult.Failure(result.error.toLoadError())
        is PomoDetailParseResult.Success -> {
            val metadata = result.metadata
            val detail = VodWorkDetail(
                siteKey = PomoSiteProfile.SITE_KEY,
                workId = metadata.workId,
                title = metadata.title,
                posterUrl = metadata.posterUrl,
                synopsis = metadata.synopsis,
                seasons = emptyList(),
                metaTags = buildList {
                    metadata.year?.let { add(it.toString()) }
                    metadata.area?.takeIf { it.isNotBlank() }?.let { add(it) }
                    addAll(metadata.genres.filter { it.isNotBlank() })
                },
                year = metadata.year,
                area = metadata.area,
                genres = metadata.genres,
                sourcesState = VodAsyncSourcesState.Idle,
            )
            VodDetailResult.Success(detail)
        }
    }

    /**
     * 同步执行二级来源加载，供单测、预热与无调度器的调用方使用。
     *
     * 生产 UI 应使用 [requestSecondarySources] 以获得防抖、合并和世代丢弃。
     */
    fun loadSecondarySourcesNow(
        request: PomoSecondaryRequest,
        allowHalfOpenProbe: Boolean = false,
    ): VodAsyncSourcesState {
        if (request.siteKey != PomoSiteProfile.SITE_KEY) {
            return VodAsyncSourcesState.Failed(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "siteKey"),
            )
        }
        if (!PomoSiteProfile.isValidId(request.workId)) {
            return VodAsyncSourcesState.Failed(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "workId"),
            )
        }
        if (isStale(request)) return VodAsyncSourcesState.Idle

        val keyword = request.keyword.trim().ifEmpty { request.title.trim() }
        if (keyword.isEmpty() || request.title.isBlank() || request.year == null || request.year <= 0) {
            return VodAsyncSourcesState.NoMatch
        }

        val search = loadAutoSearch(keyword, allowHalfOpenProbe)
        val entries = when (search) {
            is PomoAutoSearchParseResult.Failure ->
                return VodAsyncSourcesState.Failed(search.error)
            is PomoAutoSearchParseResult.Success -> search.page.entries
        }
        val match = PomoMatcher.match(
            target = VodMatchCandidate(
                title = request.title,
                year = request.year,
                area = request.area,
                genres = request.genres,
            ),
            candidates = entries,
        )
        when (match.status) {
            VodMatchStatus.INSUFFICIENT_METADATA,
            VodMatchStatus.NOT_FOUND,
            -> return VodAsyncSourcesState.NoMatch
            VodMatchStatus.AMBIGUOUS -> return VodAsyncSourcesState.Ambiguous(match.candidates)
            VodMatchStatus.EXACT_MATCH -> Unit
        }

        val selected = match.selectedSources.ifEmpty { listOfNotNull(match.selected) }
        val contents = mutableListOf<PomoSourceContent>()
        selected.forEach { source ->
            if (isStale(request)) return VodAsyncSourcesState.Idle
            if (source.providerId == PomoSiteProfile.PROVIDER_TIANTANG &&
                isProviderCoolingDown(source.providerId)
            ) {
                return@forEach
            }
            when (
                val detail = loadAutoDetailInternal(
                    workId = request.workId,
                    sourceName = source.sourceName,
                    recordId = source.sourceRecordId,
                    providerId = source.providerId,
                    allowHalfOpenProbe = allowHalfOpenProbe,
                )
            ) {
                is PomoAutoDetailParseResult.Failure -> Unit
                is PomoAutoDetailParseResult.Success -> contents += detail.page.sources
            }
        }

        val groups = contents
            .flatMap { it.groups }
            .distinctBy { it.sourceId }
        val playable = groups.any {
            it.availability == VodSourceAvailability.AVAILABLE ||
                it.availability == VodSourceAvailability.DEGRADED
        }
        val state = if (groups.isEmpty() || !playable) {
            VodAsyncSourcesState.Failed(VodSiteError.EmptyPlayableSources)
        } else {
            VodAsyncSourcesState.Loaded(groups)
        }
        if (state is VodAsyncSourcesState.Loaded) {
            synchronized(lock) {
                if (!isStaleLocked(request)) {
                    sourceCache[request.workId] = PomoCachedSources(
                        generation = request.generation,
                        contents = contents,
                        expiresAtMs = clockMs() + sourceCacheTtlMs,
                    )
                    pruneSourceCacheLocked(clockMs())
                }
            }
        }
        return state
    }

    fun loadSecondarySources(
        request: PomoSecondaryRequest,
        allowHalfOpenProbe: Boolean = false,
    ): VodAsyncSourcesState = loadSecondarySourcesNow(request, allowHalfOpenProbe)

    /**
     * 异步二级来源入口。
     *
     * - 同一 `(siteKey, workId, generation)` 的重复调用合并回调；
     * - 同一作品的新世代与其它作品的请求会取消未开始/在途旧任务，旧回调不触达 UI；
     * - 实际网络调用在防抖后执行，受 [maxConcurrent] 限制。
     */
    fun requestSecondarySources(
        request: PomoSecondaryRequest,
        onState: (VodAsyncSourcesState) -> Unit,
    ): PomoSecondaryHandle {
        if (request.siteKey != PomoSiteProfile.SITE_KEY) {
            onState(
                VodAsyncSourcesState.Failed(
                    VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "siteKey"),
                ),
            )
            return PomoSecondaryHandle { }
        }
        if (!PomoSiteProfile.isValidId(request.workId)) {
            onState(
                VodAsyncSourcesState.Failed(
                    VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "workId"),
                ),
            )
            return PomoSecondaryHandle { }
        }

        val key = PomoMatcher.cacheKey(
            siteKey = request.siteKey,
            workId = request.workId,
            policyStamp = request.generation.toString(),
        )
        val entry: PomoPendingEntry
        synchronized(lock) {
            val latest = generationByWork[request.workId]
            if (latest != null && request.generation < latest) return PomoSecondaryHandle { }
            if (latest == null || request.generation > latest) {
                generationByWork[request.workId] = request.generation
                cancelEntriesForWorkLocked(request.workId)
                sourceCache.remove(request.workId)
            }

            val otherWorks = entriesByKey.values
                .filter { it.request.workId != request.workId }
                .toList()
            otherWorks.forEach { cancelEntryLocked(it) }

            val existing = entriesByKey[key]
            if (existing != null && !existing.canceled) {
                existing.callbacks += onState
                return PomoSecondaryHandle { cancelEntry(existing) }
            }

            entry = PomoPendingEntry(key, request)
            entry.callbacks += onState
            entriesByKey[key] = entry
        }
        entry.scheduled = scheduler.schedule(debounceMs) { onEntryReady(entry) }
        return PomoSecondaryHandle { cancelEntry(entry) }
    }

    /** 取消指定作品或全部二级来源任务；已发出的网络请求结果会被世代/取消状态丢弃。 */
    fun cancelSecondarySources(workId: String? = null) {
        synchronized(lock) {
            val targets = entriesByKey.values.filter {
                workId == null || it.request.workId == workId
            }
            targets.forEach { cancelEntryLocked(it) }
            if (workId == null) {
                sourceCache.clear()
            } else {
                sourceCache.remove(workId)
            }
        }
    }

    /** 站点失效时清空该站的内存直链索引、冷却与在途任务；不触碰其他站点状态。 */
    fun invalidateSite(siteKey: String) {
        if (siteKey != PomoSiteProfile.SITE_KEY) return
        synchronized(lock) {
            entriesByKey.values.toList().forEach { cancelEntryLocked(it) }
            readyQueue.clear()
            generationByWork.clear()
            sourceCache.clear()
            cooldownUntilMs.clear()
        }
    }

    /** 读取 provider 级冷却截止时间（相对当前注入时钟）。 */
    fun providerCooldownRemainingMs(providerId: String): Long {
        val normalized = PomoSiteProfile.normalizeProvider(providerId) ?: return 0L
        val until = synchronized(lock) { cooldownUntilMs[normalized] ?: 0L }
        return (until - clockMs()).coerceAtLeast(0L)
    }

    fun isProviderCoolingDown(providerId: String): Boolean =
        providerCooldownRemainingMs(providerId) > 0L

    fun clearProviderCooldown(providerId: String) {
        val normalized = PomoSiteProfile.normalizeProvider(providerId) ?: return
        synchronized(lock) { cooldownUntilMs.remove(normalized) }
    }

    /**
     * `fengbao` 的直链只从此加载器的内存索引读取；索引缺失时按引用里的稳定句柄重取一次
     * `auto_detail`，绝不把直链写回逻辑引用。
     */
    fun resolveDirectMedia(ref: VodEpisodeRef): PomoDirectMediaResult {
        if (ref.siteKey != PomoSiteProfile.SITE_KEY) {
            return PomoDirectMediaResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "site"),
            )
        }
        if (ref.playPageUrl != null) {
            return PomoDirectMediaResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "directMedia"),
            )
        }
        val handle = PomoParser.parseSourceId(ref.sourceId)
            ?: return PomoDirectMediaResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "sourceId"),
            )
        if (handle.providerId != PomoSiteProfile.PROVIDER_FENGBAO) {
            return PomoDirectMediaResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "provider"),
            )
        }
        val key = PomoParser.mediaKey(ref.sourceId, ref.episodeId)
        val cached = synchronized(lock) {
            val now = clockMs()
            val entry = sourceCache[ref.workId]
            if (entry != null && entry.expiresAtMs <= now) {
                sourceCache.remove(ref.workId)
                null
            } else {
                entry?.contents
            }
        }
        val cachedMedia = cached
            ?.asSequence()
            ?.mapNotNull { it.directMediaByEpisode[key] }
            ?.firstOrNull()
        if (cachedMedia != null) {
            return if (PomoSiteProfile.isDirectHlsUrl(cachedMedia)) {
                PomoDirectMediaResult.Success(cachedMedia)
            } else {
                PomoDirectMediaResult.Failure(
                    VodSiteError.TlsOrSafetyReject("direct media"),
                )
            }
        }

        val result = loadAutoDetailInternal(
            workId = ref.workId,
            sourceName = handle.sourceName,
            recordId = handle.recordId,
            providerId = handle.providerId,
            allowHalfOpenProbe = false,
        )
        if (result !is PomoAutoDetailParseResult.Success) {
            return PomoDirectMediaResult.Failure(
                (result as PomoAutoDetailParseResult.Failure).error,
            )
        }
        val mediaUrl = result.page.sources
            .asSequence()
            .mapNotNull { it.directMediaByEpisode[key] }
            .firstOrNull()
            ?: return PomoDirectMediaResult.Failure(VodSiteError.EmptyPlayableSources)
        if (!PomoSiteProfile.isDirectHlsUrl(mediaUrl)) {
            return PomoDirectMediaResult.Failure(VodSiteError.TlsOrSafetyReject("direct media"))
        }
        return PomoDirectMediaResult.Success(mediaUrl)
    }

    /** 静态解析播放页；xigua 的内联媒体由适配器二次提取再返回会话。 */
    fun loadPlaybackPage(
        gid: String,
        playPageUrl: String,
        providerId: String = PomoSiteProfile.PROVIDER_XIGUA,
        allowHalfOpenProbe: Boolean = false,
    ): PomoPlaybackParseResult {
        if (!PomoSiteProfile.isValidId(gid)) {
            return PomoPlaybackParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.PLAYBACK_PAGE, "gid"),
            )
        }
        if (!isAllowedPomoPlaybackPageUrl(playPageUrl)) {
            return PomoPlaybackParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.PLAYBACK_PAGE, "playPageUrl"),
            )
        }
        val normalizedProvider = PomoSiteProfile.normalizeProvider(providerId)
            ?: PomoSiteProfile.PROVIDER_XIGUA
        return controlled(
            layer = VodCircuitLayer.PLAYBACK_PROVIDER,
            key = normalizedProvider,
            allowHalfOpenProbe = allowHalfOpenProbe,
            onBlocked = { PomoPlaybackParseResult.Failure(VodSiteError.NetworkUnavailable) },
            errorOf = { (it as? PomoPlaybackParseResult.Failure)?.error },
        ) {
            when (val response = client.execute(playPageUrl, policies.playbackPage, endpoint)) {
                is ControlHttpResult.Failure -> PomoPlaybackParseResult.Failure(response.error)
                is ControlHttpResult.Success -> {
                    if (!isAllowedPomoPlaybackPageUrl(response.response.finalUrl) &&
                        !isPomoSiteUrl(response.response.finalUrl)
                    ) {
                        PomoPlaybackParseResult.Failure(
                            VodSiteError.TlsOrSafetyReject("playback redirect host"),
                        )
                    } else {
                        PomoParser.parsePlaybackPage(response.response.body, gid)
                    }
                }
            }
        }
    }

    /** 仅用于测试/诊断的聚合搜索请求；站点搜索能力仍由 Capabilities 控制。 */
    fun loadAutoSearch(        keyword: String,
        allowHalfOpenProbe: Boolean = false,
    ): PomoAutoSearchParseResult {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) {
            return PomoAutoSearchParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "wd"),
            )
        }
        val url = withEndpoint(PomoSiteProfile.autoSearchUrl(trimmed))
        return controlled(
            layer = VodCircuitLayer.CATALOG_SITE,
            key = PomoSiteProfile.SITE_KEY,
            allowHalfOpenProbe = allowHalfOpenProbe,
            onBlocked = { PomoAutoSearchParseResult.Failure(VodSiteError.NetworkUnavailable) },
            errorOf = { (it as? PomoAutoSearchParseResult.Failure)?.error },
        ) {
            when (val response = client.execute(url, policies.resolve, endpoint)) {
                is ControlHttpResult.Failure -> PomoAutoSearchParseResult.Failure(response.error)
                is ControlHttpResult.Success -> PomoParser.parseAutoSearch(response.response.body)
            }
        }
    }

    /**
     * 解析单个聚合来源二次详情。`tiantang` 的 403 会转为地区拒绝并进入 Provider 级冷却，
     * 不增加 CATALOG_SITE 计数。
     */
    fun loadAutoDetail(
        workId: String,
        sourceName: String,
        recordId: String,
        providerId: String = PomoSiteProfile.normalizeProvider(sourceName).orEmpty(),
        allowHalfOpenProbe: Boolean = false,
    ): PomoAutoDetailParseResult = loadAutoDetailInternal(
        workId = workId,
        sourceName = sourceName,
        recordId = recordId,
        providerId = providerId,
        allowHalfOpenProbe = allowHalfOpenProbe,
    )

    private fun loadAutoDetailInternal(
        workId: String,
        sourceName: String,
        recordId: String,
        providerId: String,
        allowHalfOpenProbe: Boolean,
    ): PomoAutoDetailParseResult {
        if (!PomoSiteProfile.isValidId(workId) ||
            !PomoSiteProfile.isValidId(sourceName) ||
            recordId.isBlank()
        ) {
            return PomoAutoDetailParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "autoDetail"),
            )
        }
        val normalizedProvider = PomoSiteProfile.normalizeProvider(providerId)
            ?: PomoSiteProfile.normalizeProvider(sourceName)
            ?: return PomoAutoDetailParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "provider"),
            )
        if (normalizedProvider == PomoSiteProfile.PROVIDER_TIANTANG &&
            isProviderCoolingDown(normalizedProvider)
        ) {
            return PomoAutoDetailParseResult.Failure(VodSiteError.GeoOrRoleBlocked)
        }
        val url = withEndpoint(PomoSiteProfile.autoDetailUrl(sourceName, recordId))
        return controlled(
            layer = VodCircuitLayer.PLAYBACK_PROVIDER,
            key = normalizedProvider,
            allowHalfOpenProbe = allowHalfOpenProbe,
            onBlocked = { PomoAutoDetailParseResult.Failure(VodSiteError.NetworkUnavailable) },
            errorOf = { (it as? PomoAutoDetailParseResult.Failure)?.error },
        ) {
            when (val response = client.execute(url, policies.resolve, endpoint)) {
                is ControlHttpResult.Failure -> {
                    val mapped = mapAutoDetailFailure(normalizedProvider, response.error)
                    PomoAutoDetailParseResult.Failure(mapped)
                }
                is ControlHttpResult.Success -> when (
                    val parsed = PomoParser.parseAutoDetail(
                        json = response.response.body,
                        workId = workId,
                        requestedSource = sourceName,
                        requestedId = recordId,
                    )
                ) {
                    is PomoAutoDetailParseResult.Failure -> PomoAutoDetailParseResult.Failure(
                        mapAutoDetailFailure(normalizedProvider, parsed.error),
                    )
                    is PomoAutoDetailParseResult.Success -> {
                        if (parsed.page.sources.any {
                                it.providerId == PomoSiteProfile.PROVIDER_TIANTANG &&
                                    it.error is VodSiteError.GeoOrRoleBlocked
                            }
                        ) {
                            markProviderCooldown(PomoSiteProfile.PROVIDER_TIANTANG)
                        }
                        parsed
                    }
                }
            }
        }
    }

    private fun mapAutoDetailFailure(providerId: String, error: VodSiteError): VodSiteError {
        val mapped = if (providerId == PomoSiteProfile.PROVIDER_TIANTANG &&
            error is VodSiteError.HttpStatus &&
            error.code == 403
        ) {
            VodSiteError.GeoOrRoleBlocked
        } else {
            error
        }
        if (providerId == PomoSiteProfile.PROVIDER_TIANTANG &&
            mapped is VodSiteError.GeoOrRoleBlocked
        ) {
            markProviderCooldown(providerId)
        }
        return mapped
    }

    private fun markProviderCooldown(providerId: String) {
        synchronized(lock) {
            cooldownUntilMs[providerId] = clockMs() + PROVIDER_COOLDOWN_MS
        }
    }

    private fun onEntryReady(entry: PomoPendingEntry) {
        synchronized(lock) {
            if (entry.canceled || entry.started) return
            readyQueue.addLast(entry)
        }
        drainQueue()
    }

    private fun drainQueue() {
        val starts = mutableListOf<PomoPendingEntry>()
        synchronized(lock) {
            while (activeCount < maxConcurrent && readyQueue.isNotEmpty()) {
                val entry = readyQueue.removeFirst()
                if (entry.canceled || entry.started) continue
                if (isStaleLocked(entry.request)) {
                    cancelEntryLocked(entry)
                    continue
                }
                entry.started = true
                activeCount += 1
                starts += entry
            }
        }
        starts.forEach { entry ->
            try {
                scheduler.execute { executeEntry(entry) }
            } catch (_: RuntimeException) {
                synchronized(lock) {
                    activeCount = (activeCount - 1).coerceAtLeast(0)
                    entriesByKey.remove(entry.key, entry)
                }
            }
        }
    }

    private fun executeEntry(entry: PomoPendingEntry) {
        var state: VodAsyncSourcesState? = null
        try {
            if (!isStale(entry.request)) {
                state = loadSecondarySourcesNow(entry.request)
            }
        } catch (_: Exception) {
            state = VodAsyncSourcesState.Failed(VodSiteError.NetworkUnavailable)
        }
        val callbacks: List<(VodAsyncSourcesState) -> Unit>
        val delivered: VodAsyncSourcesState?
        synchronized(lock) {
            activeCount = (activeCount - 1).coerceAtLeast(0)
            entriesByKey.remove(entry.key, entry)
            val current = !entry.canceled && state != null && !isStaleLocked(entry.request)
            delivered = if (current) state else null
            callbacks = if (delivered != null) entry.callbacks.toList() else emptyList()
        }
        if (delivered != null) {
            callbacks.forEach { it(delivered) }
        }
        drainQueue()
    }

    private fun cancelEntry(entry: PomoPendingEntry) {
        synchronized(lock) { cancelEntryLocked(entry) }
    }

    private fun cancelEntriesForWorkLocked(workId: String) {
        entriesByKey.values
            .filter { it.request.workId == workId }
            .toList()
            .forEach { cancelEntryLocked(it) }
    }

    private fun cancelEntryLocked(entry: PomoPendingEntry) {
        entry.canceled = true
        entry.scheduled?.cancel()
        entriesByKey.remove(entry.key, entry)
    }

    private fun isStale(request: PomoSecondaryRequest): Boolean =
        synchronized(lock) { isStaleLocked(request) }

    private fun isStaleLocked(request: PomoSecondaryRequest): Boolean {
        val latest = generationByWork[request.workId]
        return latest != null && request.generation < latest
    }

    /** 调用方必须持有 [lock]；先清理 TTL 过期项，再按插入顺序淘汰最旧项。 */
    private fun pruneSourceCacheLocked(nowMs: Long) {
        sourceCache.entries
            .filter { it.value.expiresAtMs <= nowMs }
            .map { it.key }
            .forEach { sourceCache.remove(it) }
        while (sourceCache.size > sourceCacheMaxEntries) {
            val oldest = sourceCache.keys.firstOrNull() ?: break
            sourceCache.remove(oldest)
        }
    }

    private fun isAllowedPomoPlaybackPageUrl(raw: String): Boolean {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.host?.equals(PomoSiteProfile.SITE_HOST, ignoreCase = true) != true) return false
        if (uri.port != -1 && uri.port != 443) return false
        if (uri.rawUserInfo != null || uri.rawFragment != null) return false
        return PomoSiteProfile.isNonSignedPlaybackPageUrl(raw)
    }

    private fun isPomoSiteUrl(raw: String): Boolean {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        return "https".equals(uri.scheme, ignoreCase = true) &&
            uri.host?.equals(PomoSiteProfile.SITE_HOST, ignoreCase = true) == true &&
            (uri.port == -1 || uri.port == 443) &&
            uri.rawUserInfo == null
    }

    private fun withEndpoint(profileUrl: String): String {
        if (profileUrl.startsWith(PomoSiteProfile.BASE_URL)) {
            return endpoint.baseUrl.trimEnd('/') + profileUrl.removePrefix(PomoSiteProfile.BASE_URL)
        }
        return profileUrl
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

    companion object {
        const val DEFAULT_DEBOUNCE_MS: Long = 250L
        const val DEFAULT_MAX_CONCURRENT: Int = 2
        const val PROVIDER_COOLDOWN_MS: Long = 5 * 60_000L
        const val DEFAULT_SOURCE_CACHE_TTL_MS: Long = 60_000L
        const val DEFAULT_SOURCE_CACHE_MAX_ENTRIES: Int = 64
    }
}
