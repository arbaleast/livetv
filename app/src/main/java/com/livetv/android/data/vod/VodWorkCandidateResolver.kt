package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCancellationHandle
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodCrossSiteCandidate
import com.livetv.android.domain.vod.VodCrossSiteMatcher
import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodCrossSiteRequest
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeKey
import com.livetv.android.domain.vod.VodEpisodeNumberMatcher
import com.livetv.android.domain.vod.VodEpisodePlayableIndex
import com.livetv.android.domain.vod.VodEpisodeSourceStatus
import com.livetv.android.domain.vod.VodMatchStatus
import com.livetv.android.domain.vod.VodPlayCandidate
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSeasonAvailabilityResult
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodTraceContext
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodTraceStage
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.VodWorkLookupSummary
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** L3 后台按需反查站点的输入请求（纯逻辑元数据，不含流地址或凭据）。 */
data class VodWorkLookupRequest(
    val titleZh: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val mediaType: String = "movie",
    val seasonNumber: Int = 1,
    val episodeNumber: Int = 1,
    val workId: String = "",
    val siteGateVersion: String = "default",
    val forceRefresh: Boolean = false,
    val seriesYear: Int? = null,
    val verifiedAliases: List<String> = emptyList(),
    val seasonTitle: String? = null,
)

/** L2 后台按季播放源存在性检查请求（复用按作品反查，禁止逐集独立发网）。 */
data class VodSeasonAvailabilityRequest(
    val workId: String,
    val titleZh: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val mediaType: String = "tv",
    val seasonNumber: Int = 1,
    val expectedEpisodeNumbers: List<Int>,
    val expectedTitleByNumber: Map<Int, String> = emptyMap(),
    val siteGateVersion: String = "default",
    val forceRefresh: Boolean = false,
    val seriesYear: Int? = null,
    val verifiedAliases: List<String> = emptyList(),
    val seasonTitle: String? = null,
)

/** L3 后台反查已启用站点结果：严格区分确认无匹配 [NotFound] 与站点失败/超时 [Failed]。 */
sealed interface VodWorkLookupResult {
    data class Success(
        val playableIndex: VodEpisodePlayableIndex,
        val candidates: List<VodPlayCandidate>,
    ) : VodWorkLookupResult

    data class NotFound(val reason: String) : VodWorkLookupResult

    data class Failed(
        val reason: String,
        val failedSites: Set<String> = emptySet(),
    ) : VodWorkLookupResult
}

/**
 * L3 后台按需站点反查桥接（`data/vod/`）。
 *
 * 当 L3 起播请求来自元数据发现（`siteKey == "tmdb"`）时，按优先级顺序
 * （默认 `ikanbot → ncat22 → xingfan → xifang → jisuzhuiju`）向已启用站点执行按需搜索与 `EXACT_MATCH` 门禁匹配，
 * 将真实播放源组装为 [VodEpisodePlayableIndex] 与 [VodPlayCandidate] 列表，
 * 且向 UI 仅透出脱敏可读来源展示名（严禁暴露 `"tmdb"` 或裸 siteKey/providerId/sourceId）。
 */
class VodWorkCandidateResolver(
    private val sitePriority: List<String> = DEFAULT_SITE_PRIORITY,
    private val catalogLoaderProvider: (String) -> VodCatalogLoader?,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val seasonCacheTtlMs: Long = DEFAULT_SEASON_CACHE_TTL_MS,
    private val stageBTimeoutMs: Long = DEFAULT_STAGE_B_TIMEOUT_MS,
) {
    private data class SeasonCacheKey(
        val workKey: String,
        val seasonNumber: Int,
        val siteGateVersion: String,
    )

    private data class SeasonProgressSnapshot(
        val availableEpisodes: Set<Int>,
        val completedSites: Set<String>,
        val failedSites: Set<String>,
        val hasUnmappedSourceEntries: Boolean,
        val isComplete: Boolean,
    )

    private data class SeasonQueryOutcome(
        val playableIndex: VodEpisodePlayableIndex,
        val snapshot: SeasonProgressSnapshot,
        val siteDroppedReasons: Map<String, String> = emptyMap(),
    )

    private data class SeasonCacheEntry(
        val outcome: SeasonQueryOutcome,
        val savedAtMs: Long,
    )

    private class InFlightSeasonQuery(
        val cacheKey: SeasonCacheKey,
        val trace: VodTraceContext?,
    ) {
        val lock = Any()
        val future: CompletableFuture<SeasonQueryOutcome> = CompletableFuture()
        val controlToken = VodPreparationToken()
        val controlScope = VodControlCancellation.Scope(token = controlToken, trace = trace)
        val waiters = ArrayList<SeasonQueryWaiter>()
        val siteFutures = CopyOnWriteArrayList<Future<*>>()
        val listeners = CopyOnWriteArrayList<(SeasonProgressSnapshot) -> Unit>()
        val subscribers = CopyOnWriteArrayList<CandidateSubscriber>()
        val siteResults = ArrayList<SiteQueryResult>()
        @Volatile
        var latestSnapshot: SeasonProgressSnapshot? = null
        /** 仅在 [lock] 内读写；用于拒绝慢 worker 的旧快照倒退覆盖。 */
        var snapshotSeq: Long = 0L
        var latestSnapshotSeq: Long = 0L
        @Volatile
        var finished: Boolean = false
        @Volatile
        var cancelled: Boolean = false
    }

    private class SeasonQueryWaiter(
        val trace: VodTraceContext?,
    ) {
        val completion: CompletableFuture<SeasonQueryOutcome> = CompletableFuture()
        val detachOnce = AtomicBoolean(false)
    }

    private class CandidateSubscriber(
        val targetKey: VodEpisodeKey,
        val fallbackKey: VodEpisodeKey?,
        val onCandidate: (VodPlayCandidate, Boolean) -> Unit,
    ) {
        val seenKeys = HashSet<String>()
        var deliveredAny: Boolean = false
    }

    private sealed interface ExactWorkLookup {
        val searchResultCount: Int
        val matchedCount: Int
        data class Found(
            val work: VodWorkSummary,
            override val searchResultCount: Int = 0,
            override val matchedCount: Int = 1,
            val prefetchedDetail: com.livetv.android.domain.vod.VodWorkDetail? = null,
        ) : ExactWorkLookup
        data class NoMatch(
            val reason: String,
            override val searchResultCount: Int = 0,
            override val matchedCount: Int = 0,
        ) : ExactWorkLookup
        data class Failed(
            val reason: String,
            override val searchResultCount: Int = 0,
            override val matchedCount: Int = 0,
        ) : ExactWorkLookup
    }

    private data class SiteQueryResult(
        val siteKey: String,
        val succeeded: Boolean,
        val availableEpisodes: Set<Int> = emptySet(),
        val entries: List<Pair<VodEpisodeKey, VodPlayCandidate>> = emptyList(),
        val hasUnmappedSourceEntries: Boolean = false,
        val droppedReason: String? = null,
        val searchResultCount: Int? = null,
        val matchedCount: Int? = null,
        val episodeCount: Int? = null,
    )

    private val seasonCache = ConcurrentHashMap<SeasonCacheKey, SeasonCacheEntry>()
    private val inFlightQueries = ConcurrentHashMap<SeasonCacheKey, InFlightSeasonQuery>()
    private val siteExecutor = java.util.concurrent.ThreadPoolExecutor(
        9,
        9,
        30L,
        java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(),
        ThreadFactory { runnable ->
            Thread(runnable, "vod-site-resolver-${THREAD_SEQ.incrementAndGet()}").apply {
                isDaemon = true
            }
        },
    ).apply { allowCoreThreadTimeOut(true) }

    private val timeoutScheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "vod-stageb-timeout").apply { isDaemon = true }
    }

    private inline fun <T> runCatchingNonCancellation(block: () -> T): T? =
        try {
            block()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    private fun buildEffectiveAliases(
        titleZh: String,
        originalTitle: String?,
        verifiedAliases: List<String>,
    ): List<String> {
        val primary = titleZh.trim()
        val orig = originalTitle?.trim()?.takeIf { it.isNotEmpty() && !it.equals(primary, ignoreCase = true) }
        return if (orig == null) verifiedAliases else (verifiedAliases + orig).distinct()
    }

    internal fun buildLookupQueries(
        titleZh: String,
        originalTitle: String?,
        seasonTitle: String?,
        verifiedAliases: List<String> = emptyList(),
    ): List<String> {
        val primary = titleZh.trim().takeIf { it.isNotEmpty() }
        val orig = originalTitle?.trim()?.takeIf { it.isNotEmpty() }
        val mainNormalized = buildSet {
            primary?.let { add(VodCrossSiteMatcher.normalizeTitle(it)) }
            orig?.let { add(VodCrossSiteMatcher.normalizeTitle(it)) }
            verifiedAliases.forEach { alias ->
                val norm = VodCrossSiteMatcher.normalizeTitle(alias)
                if (norm.isNotEmpty()) add(norm)
            }
        }
        val subtitle = VodCrossSiteMatcher.distinctSeasonSubtitle(mainNormalized, seasonTitle)
            ?.takeIf { VodCrossSiteMatcher.normalizeTitle(it).length > 2 }
        val primaryFullWidthColon = primary
            ?.takeIf { it.contains(':') || it.contains('：') }
            ?.let { COLON_WITH_SPACES_REGEX.replace(it, "：") }
            ?.takeIf { it != primary }
        return listOfNotNull(subtitle, primary, primaryFullWidthColon, orig).distinct()
    }

    private fun effectiveWorkKey(workId: String, titleZh: String, year: Int?): String {
        val trimmed = workId.trim()
        if (trimmed.isNotEmpty()) return trimmed
        return "title:${titleZh.trim().lowercase()}:${year ?: 0}"
    }

    private fun parseMediaType(raw: String): VodCrossSiteMediaType = when (raw.trim().lowercase()) {
        "movie" -> VodCrossSiteMediaType.MOVIE
        "tv", "anime", "variety" -> VodCrossSiteMediaType.SERIES
        else -> VodCrossSiteMediaType.UNKNOWN
    }

    private fun getCachedOutcome(key: SeasonCacheKey): SeasonQueryOutcome? {
        val cached = seasonCache[key] ?: return null
        return if ((clockMs() - cached.savedAtMs) in 0L until seasonCacheTtlMs) {
            cached.outcome
        } else {
            null
        }
    }

    /** 完整快照：全部适用站点成功完成且无网络失败，才可对任意目标集判为最终结论。 */
    private fun isCompleteOutcome(outcome: SeasonQueryOutcome): Boolean =
        outcome.snapshot.isComplete && outcome.snapshot.failedSites.isEmpty()

    private fun buildAvailabilityResult(
        snapshot: SeasonProgressSnapshot,
        seasonNumber: Int,
        expectedEps: List<Int>,
        isFinal: Boolean,
    ): VodSeasonAvailabilityResult {
        val statuses = expectedEps.associateWith { ep ->
            when {
                ep in snapshot.availableEpisodes -> VodEpisodeSourceStatus.AVAILABLE
                !isFinal -> VodEpisodeSourceStatus.CHECKING
                snapshot.isComplete && !snapshot.hasUnmappedSourceEntries -> VodEpisodeSourceStatus.NO_MATCH
                else -> VodEpisodeSourceStatus.UNKNOWN
            }
        }
        return VodSeasonAvailabilityResult(
            seasonNumber = seasonNumber,
            episodeStatuses = statuses,
            completedSites = snapshot.completedSites,
            failedSites = snapshot.failedSites,
            isComplete = snapshot.isComplete,
        )
    }

    private fun candidateKey(candidate: VodPlayCandidate): String =
        listOf(
            candidate.siteKey,
            candidate.providerId,
            candidate.sourceId,
            candidate.episodeRef.episodeId,
        ).joinToString("|")

    private fun candidatesForEntries(
        entries: List<Pair<VodEpisodeKey, VodPlayCandidate>>,
        targetKey: VodEpisodeKey,
        fallbackKey: VodEpisodeKey?,
    ): List<VodPlayCandidate> {
        val direct = entries.filter { it.first == targetKey }.map { it.second }
        if (direct.isNotEmpty() || fallbackKey == null || fallbackKey == targetKey) return direct
        return entries.filter { it.first == fallbackKey }.map { it.second }
    }

    private fun candidatesForIndex(
        index: VodEpisodePlayableIndex,
        targetKey: VodEpisodeKey,
        fallbackKey: VodEpisodeKey?,
    ): List<VodPlayCandidate> {
        val direct = index.candidatesFor(targetKey)
        if (direct.isNotEmpty() || fallbackKey == null || fallbackKey == targetKey) return direct
        return index.candidatesFor(fallbackKey)
    }

    /** 必须在持 [InFlightSeasonQuery.lock] 时调用，保证候选回调顺序与先去重。 */
    private fun collectDeliveries(
        query: InFlightSeasonQuery,
        siteResult: SiteQueryResult,
    ) {
        for (subscriber in query.subscribers) {
            val candidates = candidatesForEntries(siteResult.entries, subscriber.targetKey, subscriber.fallbackKey)
            for (candidate in candidates) {
                if (subscriber.seenKeys.add(candidateKey(candidate))) {
                    val isFirst = !subscriber.deliveredAny
                    subscriber.deliveredAny = true
                    runCatching { subscriber.onCandidate(candidate, isFirst) }
                }
            }
        }
    }

    private fun attachSubscriber(query: InFlightSeasonQuery, subscriber: CandidateSubscriber) {
        synchronized(query.lock) {
            for (result in query.siteResults) {
                val candidates = candidatesForEntries(result.entries, subscriber.targetKey, subscriber.fallbackKey)
                for (candidate in candidates) {
                    if (subscriber.seenKeys.add(candidateKey(candidate))) {
                        val isFirst = !subscriber.deliveredAny
                        subscriber.deliveredAny = true
                        runCatching { subscriber.onCandidate(candidate, isFirst) }
                    }
                }
            }
            query.subscribers += subscriber
        }
    }

    /**
     * 为单个等待方登记共享查询。等待方取消只清理自己；无等待方时才取消底层查询。
     */
    private fun attachWaiter(
        query: InFlightSeasonQuery,
        callerToken: VodCancellationHandle?,
        trace: VodTraceContext? = null,
    ): SeasonQueryWaiter {
        val waiter = SeasonQueryWaiter(trace)
        val attached = synchronized(query.lock) {
            if (query.finished || query.cancelled) {
                false
            } else {
                query.waiters += waiter
                true
            }
        }
        if (!attached) {
            query.future.whenComplete { outcome, error ->
                if (error != null) {
                    waiter.completion.completeExceptionally(error)
                } else if (outcome != null) {
                    waiter.completion.complete(outcome)
                }
            }
        }
        callerToken?.registerClose { detachWaiter(query, waiter) }
        return waiter
    }

    /**
     * 共享查询的事件只归属于仍在场的 waiter；旧 L3 waiter 离场后，
     * 同一查询上的 L2 等待方不得再继承旧会话的 trace。
     */
    private fun recordingTraces(query: InFlightSeasonQuery): List<VodTraceContext> {
        synchronized(query.lock) {
            if (query.waiters.isEmpty()) {
                val trace = query.trace ?: return emptyList()
                return if (trace.sessionId != null) listOf(trace) else emptyList()
            }
            val unique = LinkedHashMap<String, VodTraceContext>()
            query.waiters.forEach { waiter ->
                val trace = waiter.trace ?: return@forEach
                val sessionId = trace.sessionId ?: return@forEach
                unique.putIfAbsent("$sessionId:${trace.generation ?: -1}", trace)
            }
            return unique.values.toList()
        }
    }

    private fun detachWaiter(query: InFlightSeasonQuery, waiter: SeasonQueryWaiter) {
        if (!waiter.detachOnce.compareAndSet(false, true)) return
        var cancelNow = false
        synchronized(query.lock) {
            query.waiters.remove(waiter)
            if (!query.finished && !query.cancelled && query.waiters.isEmpty()) {
                query.cancelled = true
                query.finished = true
                cancelNow = true
            }
        }
        waiter.completion.completeExceptionally(CancellationException("waiter_cancelled"))
        if (cancelNow) cancelQueryResources(query)
    }

    private fun cancelQueryResources(query: InFlightSeasonQuery) {
        query.controlToken.cancel()
        query.siteFutures.forEach { runCatching { it.cancel(true) } }
        inFlightQueries.remove(query.cacheKey, query)
        query.future.completeExceptionally(CancellationException("in_flight_cancelled"))
    }

    private fun completeSeasonQuery(
        query: InFlightSeasonQuery,
        outcome: SeasonQueryOutcome,
        cacheable: Boolean,
    ) {
        val waiters: List<SeasonQueryWaiter>
        synchronized(query.lock) {
            if (query.finished) return
            query.finished = true
            waiters = query.waiters.toList()
            query.waiters.clear()
        }
        try {
            if (cacheable && !query.cancelled && inFlightQueries[query.cacheKey] === query) {
                seasonCache[query.cacheKey] = SeasonCacheEntry(outcome, clockMs())
            }
        } finally {
            inFlightQueries.remove(query.cacheKey, query)
            waiters.forEach { it.completion.complete(outcome) }
            query.future.complete(outcome)
        }
    }

    /**
     * L2 独立整季播放源存在性检查入口（三源并行 + 部分成功优先 + 与 L3 共享在途查询与缓存）。
     *
     * - 复用按作品反查，禁止逐集独立发网；
     * - 任一源精确匹配某集即标 `AVAILABLE`，其他源失败/超时不得抹掉已有 `AVAILABLE`；
     * - 仅当全部适用站点成功完成且集数映射可靠、仍无匹配时标 `NO_MATCH`，否则标 `UNKNOWN`；
     * - 按 `(workId, seasonNumber, siteGateVersion)` 共享在途查询与缓存，严禁缓存失败/不完整结果。
     */
    fun inspectSeasonAvailability(
        request: VodSeasonAvailabilityRequest,
        isCancelled: () -> Boolean = { false },
        onProgress: ((VodSeasonAvailabilityResult) -> Unit)? = null,
    ): VodSeasonAvailabilityResult {
        val seasonNum = request.seasonNumber.coerceAtLeast(1)
        val expectedEps = request.expectedEpisodeNumbers.filter { it > 0 }.distinct()
        val cacheKey = SeasonCacheKey(
            workKey = effectiveWorkKey(request.workId, request.titleZh, request.year),
            seasonNumber = seasonNum,
            siteGateVersion = request.siteGateVersion,
        )
        if (!request.forceRefresh) {
            getCachedOutcome(cacheKey)?.let { cached ->
                val allExpectedAvailable = expectedEps.all { ep ->
                    ep in cached.snapshot.availableEpisodes
                }
                // 完整快照可作最终结论；含 failedSites 的残缺快照只允许“已命中的健康剧集”复用，
                // 目标集未全部命中时必须放行网络重新补抓，不能把残缺结果当 isFinal=true 锁死。
                if (isCompleteOutcome(cached) ||
                    (expectedEps.isNotEmpty() &&
                        cached.snapshot.failedSites.isNotEmpty() &&
                        allExpectedAvailable)
                ) {
                    val result = buildAvailabilityResult(
                        cached.snapshot,
                        seasonNum,
                        expectedEps,
                        isFinal = true,
                    )
                    if (!isCancelled()) onProgress?.invoke(result)
                    return result
                }
            }
        }

        val effectiveAliases = buildEffectiveAliases(request.titleZh, request.originalTitle, request.verifiedAliases)
        val queries = buildLookupQueries(
            titleZh = request.titleZh,
            originalTitle = request.originalTitle,
            seasonTitle = request.seasonTitle,
            verifiedAliases = effectiveAliases,
        )
        if (queries.isEmpty() || expectedEps.isEmpty()) {
            val emptyResult = VodSeasonAvailabilityResult(
                seasonNumber = seasonNum,
                episodeStatuses = expectedEps.associateWith { VodEpisodeSourceStatus.UNKNOWN },
                completedSites = emptySet(),
                failedSites = emptySet(),
                isComplete = false,
            )
            if (!isCancelled()) onProgress?.invoke(emptyResult)
            return emptyResult
        }

        val callerToken = VodControlCancellation.current()?.token
        if (callerToken?.isCancelled == true) {
            val cancelledResult = VodSeasonAvailabilityResult(
                seasonNumber = seasonNum,
                episodeStatuses = expectedEps.associateWith { VodEpisodeSourceStatus.UNKNOWN },
                completedSites = emptySet(),
                failedSites = emptySet(),
                isComplete = false,
            )
            if (!isCancelled()) onProgress?.invoke(cancelledResult)
            return cancelledResult
        }

        val mediaType = parseMediaType(request.mediaType)
        val inFlight = getOrStartSeasonQuery(
            cacheKey = cacheKey,
            primaryTitle = request.titleZh.trim().ifEmpty { request.originalTitle?.trim().orEmpty() },
            queries = queries,
            year = request.year,
            seriesYear = request.seriesYear,
            verifiedAliases = effectiveAliases,
            seasonTitle = request.seasonTitle,
            mediaType = mediaType,
            seasonNumber = seasonNum,
            expectedTitleByNumber = request.expectedTitleByNumber,
            forceRefresh = request.forceRefresh,
            trace = VodControlCancellation.currentTrace(),
        )
        val waiter = attachWaiter(inFlight, callerToken, VodControlCancellation.currentTrace())

        val listener: (SeasonProgressSnapshot) -> Unit = { snap ->
            if (!isCancelled() && onProgress != null) {
                onProgress(buildAvailabilityResult(snap, seasonNum, expectedEps, isFinal = false))
            }
        }
        if (onProgress != null) {
            inFlight.listeners += listener
            inFlight.latestSnapshot?.let(listener)
        }

        var outcome: SeasonQueryOutcome? = null
        var waiterTerminated = false
        try {
            while (!waiterTerminated) {
                if (isCancelled() || callerToken?.isCancelled == true) break
                try {
                    outcome = waiter.completion.get(INSPECT_WAIT_POLL_MS, TimeUnit.MILLISECONDS)
                    break
                } catch (_: TimeoutException) {
                    continue
                } catch (_: CancellationException) {
                    waiterTerminated = true
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    waiterTerminated = true
                }
            }
        } finally {
            if (onProgress != null) {
                inFlight.listeners -= listener
            }
            detachWaiter(inFlight, waiter)
        }

        val finalResult = if (outcome != null) {
            buildAvailabilityResult(outcome.snapshot, seasonNum, expectedEps, isFinal = true)
        } else {
            val partial = inFlight.latestSnapshot ?: SeasonProgressSnapshot(
                availableEpisodes = emptySet(),
                completedSites = emptySet(),
                failedSites = emptySet(),
                hasUnmappedSourceEntries = false,
                isComplete = false,
            )
            buildAvailabilityResult(partial, seasonNum, expectedEps, isFinal = false)
        }
        if (!isCancelled() && callerToken?.isCancelled != true) {
            onProgress?.invoke(finalResult)
        }
        return finalResult
    }

    private fun getOrStartSeasonQuery(
        cacheKey: SeasonCacheKey,
        primaryTitle: String,
        queries: List<String>,
        year: Int?,
        seriesYear: Int? = null,
        verifiedAliases: List<String> = emptyList(),
        seasonTitle: String? = null,
        mediaType: VodCrossSiteMediaType,
        seasonNumber: Int,
        expectedTitleByNumber: Map<Int, String>,
        forceRefresh: Boolean,
        trace: VodTraceContext? = null,
    ): InFlightSeasonQuery {
        if (!forceRefresh) {
            inFlightQueries[cacheKey]?.let { return it }
        }
        val created = InFlightSeasonQuery(cacheKey, trace)
        val existing = if (forceRefresh) {
            inFlightQueries[cacheKey] = created
            null
        } else {
            inFlightQueries.putIfAbsent(cacheKey, created)
        }
        if (existing != null) return existing

        val applicableSites = sitePriority.mapIndexedNotNull { idx, key ->
            catalogLoaderProvider(key)?.let { loader -> Triple(idx, key, loader) }
        }
        if (applicableSites.isEmpty()) {
            val emptyOutcome = SeasonQueryOutcome(
                playableIndex = VodEpisodePlayableIndex.build(emptyList(), sitePriority),
                snapshot = SeasonProgressSnapshot(
                    availableEpisodes = emptySet(),
                    completedSites = emptySet(),
                    failedSites = emptySet(),
                    hasUnmappedSourceEntries = false,
                    isComplete = false,
                ),
            )
            completeSeasonQuery(created, emptyOutcome, cacheable = false)
            return created
        }

        val lock = created.lock
        val availableEpisodes = LinkedHashSet<Int>()
        val completedSites = LinkedHashSet<String>()
        val failedSites = LinkedHashSet<String>()
        val allEntries = ArrayList<Pair<VodEpisodeKey, VodPlayCandidate>>()
        var hasUnmapped = false
        var remaining = applicableSites.size

        for ((siteIdx, siteKey, loader) in applicableSites) {
            val scope = created.controlScope
            val siteFuture: Future<*> = siteExecutor.submit(Runnable {
                VodControlCancellation.withScope(scope) {
                    val siteStartedMs = clockMs()
                    var siteCancelled = scope.isCancelled == true
                    val siteResult = if (siteCancelled) {
                        null
                    } else {
                        try {
                            querySingleSite(
                                siteIdx = siteIdx,
                                siteKey = siteKey,
                                loader = loader,
                                primaryTitle = primaryTitle,
                                queries = queries,
                                year = year,
                                seriesYear = seriesYear,
                                verifiedAliases = verifiedAliases,
                                seasonTitle = seasonTitle,
                                mediaType = mediaType,
                                seasonNumber = seasonNumber,
                                expectedTitleByNumber = expectedTitleByNumber,
                            )
                        } catch (e: InterruptedException) {
                            Thread.currentThread().interrupt()
                            siteCancelled = true
                            null
                        } catch (_: java.util.concurrent.CancellationException) {
                            siteCancelled = true
                            null
                        } catch (_: Throwable) {
                            SiteQueryResult(siteKey = siteKey, succeeded = false, droppedReason = "exception")
                        }
                    }
                    if (created.cancelled || scope.isCancelled) return@withScope
                    if (!siteCancelled && siteResult != null) {
                        recordingTraces(created).forEach { target ->
                            VodTraceRecorder.record(
                                stage = VodTraceStage.B,
                                siteKey = siteKey,
                                durationMs = (clockMs() - siteStartedMs).coerceAtLeast(0L),
                                droppedReason = siteResult.droppedReason
                                    ?: if (siteResult.succeeded) "lookup_ok" else "lookup_failed",
                                count = siteResult.episodeCount ?: siteResult.searchResultCount,
                                matchedCount = siteResult.matchedCount,
                                sessionId = target.sessionId,
                                generation = target.generation,
                            )
                        }
                    }
                    var progressToEmit: SeasonProgressSnapshot? = null
                    var finalSnapshot: SeasonProgressSnapshot? = null
                    var finalEntries: List<Pair<VodEpisodeKey, VodPlayCandidate>>? = null
                    var finalReasons: Map<String, String>? = null

                    synchronized(lock) {
                        if (created.cancelled) return@withScope
                        if (!siteCancelled && siteResult != null) {
                            if (siteResult.succeeded) {
                                completedSites += siteResult.siteKey
                                availableEpisodes.addAll(siteResult.availableEpisodes)
                                allEntries.addAll(siteResult.entries)
                                if (siteResult.hasUnmappedSourceEntries) {
                                    hasUnmapped = true
                                }
                            } else {
                                failedSites += siteResult.siteKey
                            }
                            created.siteResults.add(siteResult)
                            collectDeliveries(created, siteResult)
                        }
                        remaining -= 1
                        val isComplete = remaining == 0 && failedSites.isEmpty()
                        val snapshot = SeasonProgressSnapshot(
                            availableEpisodes = availableEpisodes.toSet(),
                            completedSites = completedSites.toSet(),
                            failedSites = failedSites.toSet(),
                            hasUnmappedSourceEntries = hasUnmapped,
                            isComplete = isComplete,
                        )
                        val nextSeq = created.snapshotSeq + 1L
                        created.snapshotSeq = nextSeq
                        if (nextSeq > created.latestSnapshotSeq) {
                            created.latestSnapshotSeq = nextSeq
                            created.latestSnapshot = snapshot
                        }
                        if (remaining > 0) {
                            progressToEmit = snapshot
                        } else {
                            // siteResults/allEntries 的锁内不可变拷贝；锁外只做纯索引构建。
                            finalSnapshot = snapshot
                            finalEntries = allEntries.toList()
                            val siteResultsSnapshot = created.siteResults.toList()
                            finalReasons = siteResultsSnapshot.associate { r ->
                                r.siteKey to (r.droppedReason ?: if (r.succeeded) "lookup_ok" else "lookup_failed")
                            }
                        }
                    }
                    if (created.cancelled) return@withScope

                    progressToEmit?.let { snap ->
                        if (created.cancelled) return@withScope
                        for (listener in created.listeners) {
                            runCatching { listener(snap) }
                        }
                    }
                    val snapshotForFinal = finalSnapshot
                    if (snapshotForFinal != null) {
                        val index = VodEpisodePlayableIndex.build(finalEntries.orEmpty(), sitePriority)
                        val outcome = SeasonQueryOutcome(
                            playableIndex = index,
                            snapshot = snapshotForFinal,
                            siteDroppedReasons = finalReasons.orEmpty(),
                        )
                        completeSeasonQuery(
                            query = created,
                            outcome = outcome,
                            cacheable = outcome.snapshot.isComplete || outcome.snapshot.availableEpisodes.isNotEmpty(),
                        )
                    }
                }
            })
            created.siteFutures += siteFuture
            if (created.cancelled) siteFuture.cancel(true)
        }
        return created
    }

    private fun querySingleSite(
        siteIdx: Int,
        siteKey: String,
        loader: VodCatalogLoader,
        primaryTitle: String,
        queries: List<String>,
        year: Int?,
        seriesYear: Int?,
        verifiedAliases: List<String>,
        seasonTitle: String?,
        mediaType: VodCrossSiteMediaType,
        seasonNumber: Int,
        expectedTitleByNumber: Map<Int, String>,
    ): SiteQueryResult {
        return when (val lookup = findExactWorkDetailed(loader, primaryTitle, queries, year, mediaType, seasonNumber, seriesYear, verifiedAliases, seasonTitle)) {
            is ExactWorkLookup.Failed -> SiteQueryResult(
                siteKey = siteKey,
                succeeded = false,
                droppedReason = lookup.reason,
                searchResultCount = lookup.searchResultCount,
                matchedCount = lookup.matchedCount,
            )
            is ExactWorkLookup.NoMatch -> SiteQueryResult(
                siteKey = siteKey,
                succeeded = true,
                droppedReason = lookup.reason,
                searchResultCount = lookup.searchResultCount,
                matchedCount = lookup.matchedCount,
            )
            is ExactWorkLookup.Found -> {
                val detail = lookup.prefetchedDetail ?: run {
                    val detailResult = runCatchingNonCancellation {
                        loader.loadDetail(lookup.work.workId, lookup.work.detailPageUrl)
                    }
                    if (detailResult !is VodDetailResult.Success) {
                        val failureCode = (detailResult as? VodDetailResult.Failure)?.detailCode ?: "detail_failed"
                        return SiteQueryResult(
                            siteKey = siteKey,
                            succeeded = false,
                            droppedReason = failureCode,
                            searchResultCount = lookup.searchResultCount,
                            matchedCount = lookup.matchedCount,
                        )
                    }
                    detailResult.detail
                }
                val rawGroups = (detail.sourcesState as? VodAsyncSourcesState.Loaded)?.groups.orEmpty()
                val groups = rawGroups.filter { it.availability != VodSourceAvailability.UNAVAILABLE }

                val available = LinkedHashSet<Int>()
                val entries = ArrayList<Pair<VodEpisodeKey, VodPlayCandidate>>()
                var hasUnmapped = false
                var sawEpisodeRows = false

                if (groups.isNotEmpty()) {
                    groups.forEachIndexed { groupIdx, group ->
                        val displayName = readableSourceDisplayName(siteKey, group.displayName)
                        val priority = (sitePriority.size - siteIdx) * 100 - groupIdx
                        val singleMovieFallback = mediaType == VodCrossSiteMediaType.MOVIE && group.episodes.size == 1
                        for (episode in group.episodes) {
                            sawEpisodeRows = true
                            val resolvedNum = VodEpisodeNumberMatcher.resolveEpisodeNumber(
                                rawTitle = episode.title,
                                expectedSeasonNumber = seasonNumber,
                                expectedTitleByNumber = expectedTitleByNumber,
                            ) ?: if (singleMovieFallback) 1 else null
                            if (resolvedNum != null) {
                                available += resolvedNum
                                entries += VodEpisodeKey(seasonNumber, resolvedNum) to VodPlayCandidate(
                                    siteKey = siteKey,
                                    providerId = group.providerId.trim().ifBlank { siteKey },
                                    sourceId = group.sourceId.trim().ifBlank { "src-${groupIdx + 1}" },
                                    episodeRef = episode.ref,
                                    displayName = displayName,
                                    priority = priority,
                                )
                            } else {
                                hasUnmapped = true
                            }
                        }
                    }
                } else {
                    // 严禁跨季静默回退：请求 S2+ 时若来源仅有 S1 或未标明对应季号，直接拒绝映射
                    val matchedSeason = detail.seasons.firstOrNull { it.seasonNumber == seasonNumber }
                    val flatSingleSeason = detail.seasons.singleOrNull()?.takeIf { it.seasonNumber == 1 }
                    val seasonEpisodes: List<VodEpisode> = when {
                        matchedSeason != null -> matchedSeason.episodes
                        seasonNumber == 1 -> detail.seasons.firstOrNull { it.seasonNumber <= 1 }?.episodes.orEmpty()
                        !seasonTitle.isNullOrBlank() && flatSingleSeason != null -> flatSingleSeason.episodes
                        else -> emptyList()
                    }
                    val displayName = readableSourceDisplayName(siteKey, null)
                    val priority = (sitePriority.size - siteIdx) * 100
                    val singleMovieFallback = mediaType == VodCrossSiteMediaType.MOVIE && seasonEpisodes.size == 1
                    for (episode in seasonEpisodes) {
                        sawEpisodeRows = true
                        val resolvedNum = VodEpisodeNumberMatcher.resolveEpisodeNumber(
                            rawTitle = episode.title,
                            expectedSeasonNumber = seasonNumber,
                            expectedTitleByNumber = expectedTitleByNumber,
                        ) ?: if (singleMovieFallback) 1 else null
                        if (resolvedNum != null) {
                            available += resolvedNum
                            entries += VodEpisodeKey(seasonNumber, resolvedNum) to VodPlayCandidate(
                                siteKey = siteKey,
                                providerId = episode.ref.providerId.trim().ifBlank { siteKey },
                                sourceId = episode.ref.sourceId.trim().ifBlank { "default" },
                                episodeRef = episode.ref,
                                displayName = displayName,
                                priority = priority,
                            )
                        } else {
                            hasUnmapped = true
                        }
                    }
                }

                SiteQueryResult(
                    siteKey = siteKey,
                    succeeded = true,
                    availableEpisodes = available,
                    entries = entries,
                    hasUnmappedSourceEntries = hasUnmapped,
                    searchResultCount = lookup.searchResultCount,
                    matchedCount = lookup.matchedCount,
                    episodeCount = available.size,
                    droppedReason = when {
                        entries.isNotEmpty() && hasUnmapped -> "partial_unmapped"
                        entries.isNotEmpty() -> null
                        hasUnmapped -> "unmapped_episode"
                        groups.isEmpty() && !sawEpisodeRows && rawGroups.isNotEmpty() -> "empty_source_unavailable"
                        groups.isEmpty() && !sawEpisodeRows && detail.seasons.isNotEmpty() -> "season_not_found"
                        groups.isEmpty() && !sawEpisodeRows -> "empty_source"
                        !sawEpisodeRows -> "empty_episode"
                        else -> "no_candidates"
                    },
                )
            }
        }
    }

    private fun findExactWorkDetailed(
        loader: VodCatalogLoader,
        primaryTitle: String,
        queries: List<String>,
        year: Int?,
        mediaType: VodCrossSiteMediaType,
        seasonNumber: Int,
        seriesYear: Int? = null,
        verifiedAliases: List<String> = emptyList(),
        seasonTitle: String? = null,
    ): ExactWorkLookup {
        var anyFailed = false
        var sawWorks = false
        var sawAmbiguous = false
        var totalWorks = 0
        var lastRejectReason: String? = null
        val targetSeason = if (mediaType == VodCrossSiteMediaType.SERIES && seasonNumber > 0) {
            seasonNumber
        } else {
            null
        }
        for (query in queries) {
            val searchResult = runCatchingNonCancellation { loader.searchPage(query, 1) }
            if (searchResult !is VodSearchPageResult.Success) {
                anyFailed = true
                continue
            }
            val works = searchResult.works
            totalWorks += works.size
            if (works.isEmpty()) continue
            sawWorks = true
            val candidates = works.map { work ->
                VodCrossSiteCandidate(
                    siteKey = work.siteKey,
                    workId = work.workId,
                    title = work.title,
                    year = work.year,
                    mediaType = parseMediaType(work.categoryId),
                    area = work.area,
                    genres = work.genres,
                    posterUrl = work.posterUrl.takeIf { it.isNotBlank() },
                    payload = work,
                )
            }
            val matchRequest = VodCrossSiteRequest(
                title = primaryTitle.ifBlank { query },
                year = year,
                mediaType = mediaType,
                season = targetSeason,
                seriesYear = seriesYear,
                verifiedAliases = verifiedAliases,
                seasonTitle = seasonTitle,
            )
            val decision = VodCrossSiteMatcher.match(
                request = matchRequest,
                candidates = candidates,
            )
            if (decision.status == VodMatchStatus.EXACT_MATCH && decision.selected != null) {
                return ExactWorkLookup.Found(
                    work = decision.selected.payload,
                    searchResultCount = totalWorks,
                    matchedCount = 1,
                )
            }
            if (decision.status == VodMatchStatus.AMBIGUOUS ||
                (decision.status == VodMatchStatus.EXACT_MATCH && decision.selected == null)
            ) {
                sawAmbiguous = true
                continue
            }
            lastRejectReason = decision.rejectReason ?: lastRejectReason
            // 仅当存在“仅缺年份”且其余字段严格匹配的候选时，最多查前 2 条详情补全年份并重新复核
            val missingYearCandidates = candidates
                .filter { VodCrossSiteMatcher.isExactCandidateExceptMissingYear(matchRequest, it) }
                .take(MAX_DETAIL_YEAR_HYDRATE_CANDIDATES)
            for (missing in missingYearCandidates) {
                val detailResult = runCatchingNonCancellation {
                    loader.loadDetail(missing.payload.workId, missing.payload.detailPageUrl)
                } as? VodDetailResult.Success ?: continue
                val detail = detailResult.detail
                val hydratedYear = detail.year ?: continue
                val hydratedCandidate = missing.copy(
                    year = hydratedYear,
                    area = detail.area ?: missing.area,
                    genres = detail.genres.ifEmpty { missing.genres },
                    payload = missing.payload.copy(year = hydratedYear),
                )
                val recheck = VodCrossSiteMatcher.match(matchRequest, listOf(hydratedCandidate))
                if (recheck.status == VodMatchStatus.EXACT_MATCH && recheck.selected != null) {
                    return ExactWorkLookup.Found(
                        work = recheck.selected.payload,
                        searchResultCount = totalWorks,
                        matchedCount = 1,
                        prefetchedDetail = detail,
                    )
                }
                lastRejectReason = recheck.rejectReason ?: lastRejectReason
            }
        }
        return when {
            anyFailed -> ExactWorkLookup.Failed("lookup_failed", searchResultCount = totalWorks)
            sawAmbiguous -> ExactWorkLookup.NoMatch("ambiguous_match", searchResultCount = totalWorks)
            sawWorks -> ExactWorkLookup.NoMatch(lastRejectReason ?: "title_mismatch", searchResultCount = totalWorks)
            else -> ExactWorkLookup.NoMatch("no_results", searchResultCount = totalWorks)
        }
    }

    fun resolve(request: VodWorkLookupRequest): VodWorkLookupResult {
        val effectiveAliases = buildEffectiveAliases(request.titleZh, request.originalTitle, request.verifiedAliases)
        val queries = buildLookupQueries(
            titleZh = request.titleZh,
            originalTitle = request.originalTitle,
            seasonTitle = request.seasonTitle,
            verifiedAliases = effectiveAliases,
        )
        if (queries.isEmpty()) {
            return VodWorkLookupResult.NotFound(NO_PLAYABLE_SOURCE_REASON)
        }

        val seasonNum = request.seasonNumber.coerceAtLeast(1)
        val mediaType = parseMediaType(request.mediaType)
        val targetKey = VodEpisodeKey(
            seasonNumber = seasonNum,
            episodeNumber = request.episodeNumber.coerceAtLeast(1),
        )
        val fallbackKey = if (mediaType == VodCrossSiteMediaType.MOVIE) VodEpisodeKey(1, 1) else null
        val cacheKey = SeasonCacheKey(
            workKey = effectiveWorkKey(request.workId, request.titleZh, request.year),
            seasonNumber = seasonNum,
            siteGateVersion = request.siteGateVersion,
        )

        if (request.forceRefresh) {
            seasonCache.remove(cacheKey)
        }

        val callerToken = VodControlCancellation.current()?.token
        if (callerToken?.isCancelled == true) {
            return VodWorkLookupResult.Failed(LOOKUP_FAILED_REASON)
        }
        val cached = if (request.forceRefresh) null else getCachedOutcome(cacheKey)
        val cachedCandidates = cached?.let {
            candidatesForIndex(it.playableIndex, targetKey, fallbackKey)
        }.orEmpty()
        // 命中目标候选可直接复用；只有完整快照才允许用“无候选”的缓存直接判终态。
        val useCachedOutcome = cached != null &&
            (cachedCandidates.isNotEmpty() || isCompleteOutcome(cached))
        val outcome = if (useCachedOutcome && cached != null) {
            cached
        } else {
            val inFlight = getOrStartSeasonQuery(
                cacheKey = cacheKey,
                primaryTitle = request.titleZh.trim().ifEmpty { request.originalTitle?.trim().orEmpty() },
                queries = queries,
                year = request.year,
                seriesYear = request.seriesYear,
                verifiedAliases = effectiveAliases,
                seasonTitle = request.seasonTitle,
                mediaType = mediaType,
                seasonNumber = seasonNum,
                expectedTitleByNumber = emptyMap(),
                forceRefresh = request.forceRefresh,
            )
            val waiter = attachWaiter(inFlight, callerToken, VodControlCancellation.currentTrace())
            try {
                waiter.completion.get(stageBTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                return VodWorkLookupResult.Failed(LOOKUP_TIMEOUT_REASON)
            } catch (_: CancellationException) {
                return VodWorkLookupResult.Failed(LOOKUP_FAILED_REASON)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            } finally {
                detachWaiter(inFlight, waiter)
            }
        }

        val index = outcome.playableIndex
        val candidates = if (useCachedOutcome) {
            cachedCandidates
        } else {
            candidatesForIndex(index, targetKey, fallbackKey)
        }
        return when {
            candidates.isNotEmpty() ->
                VodWorkLookupResult.Success(playableIndex = index, candidates = candidates)
            !outcome.snapshot.isComplete || outcome.snapshot.failedSites.isNotEmpty() ->
                VodWorkLookupResult.Failed(LOOKUP_FAILED_REASON, outcome.snapshot.failedSites)
            else ->
                VodWorkLookupResult.NotFound(NO_PLAYABLE_SOURCE_REASON)
        }
    }

    /**
     * 多站并发流式入口（并发上限 3，首个有效候选立即回调，不等待慢源/超时源）。
     *
     * - [onCandidateReady]：任意站点产出目标集有效候选即按优先级回调，[isFirst] 仅全局首个候选为 true；
     * - [onFirstCandidateMeta]：全局首个候选回调前触发，携带来源候选与是否缓存命中；
     * - [onAllCompleted]：全部适用站点结束（成功/失败）后触发，供调用方判定“全部完成且候选池耗尽”才报错；
     * - 有效候选缓存命中时先同步回调缓存候选并立即触发后台 SWR 刷新（不阻塞首个候选回调）；
     * - 未命中时按 `(workId, seasonNumber, siteGateVersion)` 复用 L2/L3 共享在途查询（Single-Flight）。
     * - 仅缓存剧集候选引用，不缓存任何带签名媒体地址。
     */
    fun resolveProgressive(
        request: VodWorkLookupRequest,
        onCandidateReady: (candidate: VodPlayCandidate, isFirst: Boolean) -> Unit,
        onAllCompleted: (summary: VodWorkLookupSummary) -> Unit = {},
        onFirstCandidateMeta: ((candidate: VodPlayCandidate, fromCache: Boolean) -> Unit)? = null,
        generation: Long = 0L,
        onStartupEvent: ((com.livetv.android.domain.vod.ui.VodStartupEvent) -> Unit)? = null,
        trace: VodTraceContext? = null,
    ) {
        val lookupStartMs = clockMs()
        val effectiveAliases = buildEffectiveAliases(request.titleZh, request.originalTitle, request.verifiedAliases)
        val queries = buildLookupQueries(
            titleZh = request.titleZh,
            originalTitle = request.originalTitle,
            seasonTitle = request.seasonTitle,
            verifiedAliases = effectiveAliases,
        )
        val primaryTitle = request.titleZh.trim().ifEmpty { request.originalTitle?.trim().orEmpty() }

        val seasonNum = request.seasonNumber.coerceAtLeast(1)
        val mediaType = parseMediaType(request.mediaType)
        val targetKey = VodEpisodeKey(
            seasonNumber = seasonNum,
            episodeNumber = request.episodeNumber.coerceAtLeast(1),
        )
        val fallbackKey = if (mediaType == VodCrossSiteMediaType.MOVIE) VodEpisodeKey(1, 1) else null

        if (queries.isEmpty()) {
            val emptyIndex = VodEpisodePlayableIndex.build(emptyList(), sitePriority)
            onAllCompleted(
                VodWorkLookupSummary(
                    candidates = emptyList(),
                    playableIndex = emptyIndex,
                    completedSites = emptySet(),
                    failedSites = emptySet(),
                    isComplete = true,
                ),
            )
            return
        }

        val cacheKey = SeasonCacheKey(
            workKey = effectiveWorkKey(request.workId, request.titleZh, request.year),
            seasonNumber = seasonNum,
            siteGateVersion = request.siteGateVersion,
        )

        val deliveryLock = Any()
        val deliveredKeys = HashSet<String>()
        var firstDelivered = false

        val activeSites = sitePriority.filter { catalogLoaderProvider(it) != null }
        if (generation > 0L) {
            for (skippedSite in sitePriority.filterNot { it in activeSites }) {
                VodTraceRecorder.record(
                    stage = VodTraceStage.A,
                    sessionId = trace?.sessionId,
                    generation = trace?.generation,
                    siteKey = skippedSite,
                    droppedReason = "site_skipped",
                )
            }
        }
        if (onStartupEvent != null && generation > 0L) {
            runCatching {
                onStartupEvent(
                    com.livetv.android.domain.vod.ui.VodStartupEvent.LookupStarted(
                        generation = generation,
                        sites = activeSites.map { readableSourceDisplayName(it, null) },
                    ),
                )
            }
        }

        fun emit(candidate: VodPlayCandidate, fromCache: Boolean) {
            synchronized(deliveryLock) {
                if (!deliveredKeys.add(candidateKey(candidate))) return
                val isFirst = !firstDelivered
                firstDelivered = true
                if (isFirst) {
                    runCatching { onFirstCandidateMeta?.invoke(candidate, fromCache) }
                    if (onStartupEvent != null && generation > 0L) {
                        val elapsed = (clockMs() - lookupStartMs).coerceAtLeast(0L)
                        runCatching {
                            onStartupEvent(
                                com.livetv.android.domain.vod.ui.VodStartupEvent.CandidateFound(
                                    generation = generation,
                                    siteLabel = readableSourceDisplayName(candidate.siteKey, null),
                                    sourceLabel = candidate.displayName.ifBlank {
                                        readableSourceDisplayName(candidate.siteKey, null)
                                    },
                                    elapsedMs = elapsed,
                                    candidateCacheHit = fromCache,
                                ),
                            )
                        }
                    }
                }
                runCatching { onCandidateReady(candidate, isFirst) }
            }
        }

        fun summaryFor(
            outcome: SeasonQueryOutcome,
            candidates: List<VodPlayCandidate>,
            cacheHit: Boolean,
        ): VodWorkLookupSummary = VodWorkLookupSummary(
            candidates = candidates,
            playableIndex = outcome.playableIndex,
            completedSites = outcome.snapshot.completedSites,
            failedSites = outcome.snapshot.failedSites,
            isComplete = outcome.snapshot.isComplete,
            cacheHit = cacheHit,
        )

        val callerToken = VodControlCancellation.current()?.token
        if (callerToken?.isCancelled == true) return

        if (!request.forceRefresh) {
            getCachedOutcome(cacheKey)?.let { cached ->
                val cachedCandidates = candidatesForIndex(cached.playableIndex, targetKey, fallbackKey)
                if (cachedCandidates.isNotEmpty()) {
                    // 回放缓存中各站点的淘汰/命中摘要到当前 L3 诊断会话，避免诊断面板缺失。
                    cached.siteDroppedReasons.forEach { (siteKey, reason) ->
                        VodTraceRecorder.record(
                            stage = VodTraceStage.B,
                            siteKey = siteKey,
                            durationMs = 0L,
                            droppedReason = "${reason}_cache_hit",
                            sessionId = trace?.sessionId,
                            generation = trace?.generation,
                        )
                    }
                    // 命中有效候选缓存：同步回调缓存候选立即起播。
                    cachedCandidates.forEach { emit(it, fromCache = true) }
                    val summary = summaryFor(cached, cachedCandidates, cacheHit = true)

                    // 后台 SWR 刷新：不阻塞首个候选回调；复用共享在途查询并补充新候选。
                    val refreshQuery = getOrStartSeasonQuery(
                        cacheKey = cacheKey,
                        primaryTitle = primaryTitle,
                        queries = queries,
                        year = request.year,
                        seriesYear = request.seriesYear,
                        verifiedAliases = effectiveAliases,
                        seasonTitle = request.seasonTitle,
                        mediaType = mediaType,
                        seasonNumber = seasonNum,
                        expectedTitleByNumber = emptyMap(),
                        forceRefresh = false,
                        trace = trace,
                    )
                    attachWaiter(refreshQuery, callerToken, trace)
                    attachSubscriber(
                        refreshQuery,
                        CandidateSubscriber(targetKey, fallbackKey) { candidate, _ ->
                            emit(candidate, fromCache = false)
                        },
                    )
                    onAllCompleted(summary)
                    return
                } else if (isCompleteOutcome(cached)) {
                    // 完整且无失败的空结果缓存：300s 内直接给出终态摘要，不重复打满全部站点。
                    onAllCompleted(summaryFor(cached, emptyList(), cacheHit = true))
                    return
                }
            }
        }

        val inFlight = getOrStartSeasonQuery(
            cacheKey = cacheKey,
            primaryTitle = primaryTitle,
            queries = queries,
            year = request.year,
            seriesYear = request.seriesYear,
            verifiedAliases = effectiveAliases,
            seasonTitle = request.seasonTitle,
            mediaType = mediaType,
            seasonNumber = seasonNum,
            expectedTitleByNumber = emptyMap(),
            forceRefresh = request.forceRefresh,
            trace = trace,
        )
        val waiter = attachWaiter(inFlight, callerToken, trace)
        if (callerToken?.isCancelled == true) return
        // 必须先挂候选订阅（含已完成站点回放），再挂完成监听：保证候选回调总在 onAllCompleted 之前。
        attachSubscriber(
            inFlight,
            CandidateSubscriber(targetKey, fallbackKey) { candidate, _ ->
                emit(candidate, fromCache = false)
            },
        )
        val completedOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val timeoutTask = timeoutScheduler.schedule(
            {
                val (snap, siteResultsSnapshot) = synchronized(inFlight.lock) {
                    if (!completedOnce.compareAndSet(false, true)) return@schedule
                    inFlight.latestSnapshot to ArrayList(inFlight.siteResults)
                }
                detachWaiter(inFlight, waiter)
                val completedSites = snap?.completedSites.orEmpty()
                val fallbackSummary = VodWorkLookupSummary(
                    candidates = emptyList(),
                    playableIndex = VodEpisodePlayableIndex.build(emptyList(), sitePriority),
                    completedSites = completedSites,
                    failedSites = snap?.failedSites.orEmpty() +
                        sitePriority.filter { it !in completedSites && catalogLoaderProvider(it) != null },
                    isComplete = false,
                    cacheHit = false,
                )
                val summary = try {
                    val partialEntries = siteResultsSnapshot.flatMap { it.entries }
                    val partialIndex = VodEpisodePlayableIndex.build(partialEntries, sitePriority)
                    val partialCandidates = candidatesForIndex(partialIndex, targetKey, fallbackKey)
                    fallbackSummary.copy(
                        candidates = partialCandidates,
                        playableIndex = partialIndex,
                    )
                } catch (_: Throwable) {
                    fallbackSummary
                }
                runCatching { onAllCompleted(summary) }
            },
            stageBTimeoutMs.coerceAtLeast(1L),
            java.util.concurrent.TimeUnit.MILLISECONDS,
        )
        inFlight.future.whenComplete { outcome, error ->
            if (!completedOnce.compareAndSet(false, true)) return@whenComplete
            timeoutTask.cancel(false)
            detachWaiter(inFlight, waiter)
            if (callerToken?.isCancelled == true) return@whenComplete
            if (outcome != null) {
                val candidates = candidatesForIndex(outcome.playableIndex, targetKey, fallbackKey)
                runCatching { onAllCompleted(summaryFor(outcome, candidates, cacheHit = false)) }
            } else if (error is CancellationException) {
                return@whenComplete
            } else {
                val emptyIndex = VodEpisodePlayableIndex.build(emptyList(), sitePriority)
                runCatching {
                    onAllCompleted(
                        VodWorkLookupSummary(
                            candidates = emptyList(),
                            playableIndex = emptyIndex,
                            completedSites = emptySet(),
                            failedSites = emptySet(),
                            isComplete = false,
                        ),
                    )
                }
                error?.let { throw it }
            }
        }
    }

    companion object {
        private val THREAD_SEQ = AtomicInteger(0)
        private val COLON_WITH_SPACES_REGEX = Regex("\\s*[:：]\\s*")
        const val MAX_DETAIL_YEAR_HYDRATE_CANDIDATES: Int = 2
        val DEFAULT_SITE_PRIORITY: List<String> =
            listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju", "lxyy")
        const val NO_PLAYABLE_SOURCE_REASON: String = "暂无可用播放源，请稍后重试"
        const val LOOKUP_FAILED_REASON: String = "播放源检索失败，请稍后重试"
        const val LOOKUP_TIMEOUT_REASON: String = "播放源检索超时，请稍后重试"
        const val DEFAULT_SEASON_CACHE_TTL_MS: Long = 300_000L
        const val DEFAULT_STAGE_B_TIMEOUT_MS: Long = 20_000L
        private const val INSPECT_WAIT_POLL_MS: Long = 25L

        /** 将底层站点与线路名归一为面向用户的脱敏可读展示名（绝不透出 siteKey/tmdb/URL）。 */
        fun readableSourceDisplayName(siteKey: String, rawGroupName: String?): String {
            val siteLabel = when (siteKey.trim().lowercase()) {
                "ikanbot" -> "优选线路"
                "ncat22" -> "高速线路"
                "xingfan" -> "星帆线路"
                "xifang" -> "稀饭线路"
                "jisuzhuiju" -> "极速线路"
                "lxyy" -> "洛雪线路"
                else -> "自动线路"
            }
            val cleanedGroup = rawGroupName?.trim().orEmpty()
            val groupSafe = cleanedGroup.isNotEmpty() &&
                !cleanedGroup.contains("://") &&
                !cleanedGroup.contains('?') &&
                !cleanedGroup.contains('&') &&
                !cleanedGroup.equals(siteKey, ignoreCase = true) &&
                !cleanedGroup.contains("tmdb", ignoreCase = true) &&
                !cleanedGroup.contains(siteKey, ignoreCase = true) &&
                cleanedGroup.length <= 12
            return if (groupSafe) "$siteLabel · $cleanedGroup" else siteLabel
        }
    }
}
