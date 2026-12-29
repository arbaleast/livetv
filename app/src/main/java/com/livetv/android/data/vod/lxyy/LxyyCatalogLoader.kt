package com.livetv.android.data.vod.lxyy

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodCancellationHandle
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodCrossSiteMatcher
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodRequestStage
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionService
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** lxyy 目录加载器：目录页本地拒绝，搜索单页聚合，详情有界并发拉取直连来源。 */
class LxyyCatalogLoader(
    private val fetcher: LxyyHttpFetcher = LxyyPinnedHttpFetcher(),
    private val logSink: LogSink = NoOpLogSink,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val detailExecutor: ExecutorService = SHARED_DETAIL_EXECUTOR,
) {

    private data class CachedSearch(val groups: List<LxyySearchGroup>, val storedAtMs: Long)
    private data class CachedDetail(val detail: VodWorkDetail, val storedAtMs: Long)

    private val cacheLock = Any()
    private val searchCache = LinkedHashMap<String, CachedSearch>()
    private val detailCache = LinkedHashMap<String, CachedDetail>()

    @Suppress("UNUSED_PARAMETER")
    fun loadPage(categoryId: String, page: Int): VodPageResult =
        VodPageResult.PageError(page, VodLoadError.PARSE)

    @Suppress("UNUSED_PARAMETER")
    fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult {
        if (cancellationRequested()) return cancelledDetail()
        val key = LxyyProtocol.decodeWorkId(workId)
            ?: return VodDetailResult.Failure(VodLoadError.PARSE, "contract_mismatch")
        val searchUrl = LxyyProtocol.searchUrl(key.normalizedTitle, 1)
            ?: return VodDetailResult.Failure(VodLoadError.PARSE, "contract_mismatch")
        val budget = Budget(clockMs)
        val now = clockMs()
        getCachedDetail(workId, now)?.let {
            return if (cancellationRequested()) cancelledDetail() else VodDetailResult.Success(it)
        }

        val searchKey = normalizedSearchKey(key.normalizedTitle)
        var searchPartial = false
        val allGroups: List<LxyySearchGroup>
        val cachedGroups = getCachedSearch(searchKey, now)
        if (cachedGroups != null) {
            allGroups = cachedGroups
        } else {
            val searchOutcome = fetchWithRetry(searchUrl, budget, VodRequestStage.CATALOG)
            if (searchOutcome is FetchOutcome.Failure) {
                val failure = searchOutcome.failure
                if (!failure.cancelled) logFailure("search", failure)
                return failure.asDetailResult()
            }
            val searchResponse = (searchOutcome as FetchOutcome.Response).response
            when (val parsed = LxyyPayloadParser.parseSearch(searchResponse.body)) {
                is LxyyParseResult.Invalid ->
                    return VodDetailResult.Failure(VodLoadError.PARSE, parsed.detailCode)
                is LxyyParseResult.Rejected -> {
                    logFailure("search", FetchFailure(VodLoadError.UPSTREAM, parsed.detailCode, false))
                    return VodDetailResult.Failure(VodLoadError.UPSTREAM, parsed.detailCode)
                }
                is LxyyParseResult.Success -> {
                    allGroups = parsed.value
                    searchPartial = parsed.partial
                }
            }
            if (cancellationRequested()) return cancelledDetail()
            if (!searchPartial) cacheSearch(searchKey, allGroups, clockMs())
        }
        if (cancellationRequested()) return cancelledDetail()

        val group = allGroups.firstOrNull { it.key == key }
            ?: run {
                val failure = FetchFailure(VodLoadError.UPSTREAM, "work_not_found", stopAll = false)
                logFailure("search", failure)
                return VodDetailResult.Failure(failure.error, failure.detailCode)
            }
        val usableRows = group.usableRows()
        if (usableRows.isEmpty()) {
            if (cancellationRequested()) return cancelledDetail()
            return VodDetailResult.Success(baseDetailFromSearch(workId, group))
        }

        val batch = fetchDetailRows(key, usableRows, budget)
        if (batch.cancelled || cancellationRequested()) return cancelledDetail()
        if (batch.successes.isEmpty()) {
            val failure = aggregateFailure(batch.failures)
            if (failure.cancelled) return cancelledDetail()
            logFailure("detail", failure)
            return VodDetailResult.Failure(failure.error, failure.detailCode)
        }
        val detail = buildDetailFromSuccess(workId, key, batch.successes)
        if (!searchPartial && !batch.stopped && !batch.timedOut && !cancellationRequested()) {
            cacheDetail(workId, detail, clockMs())
        }
        if (cancellationRequested()) return cancelledDetail()
        return VodDetailResult.Success(detail)
    }

    fun searchPage(query: String, page: Int): VodSearchPageResult {
        if (cancellationRequested()) {
            return VodSearchPageResult.PageError(page, VodLoadError.NETWORK)
        }
        if (page > 1) {
            return VodSearchPageResult.Success(page, emptyList(), hasMore = false, totalCount = 0)
        }
        val trimmed = query.trim()
        if (page < 1 || trimmed.isEmpty()) {
            return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        }
        val url = LxyyProtocol.searchUrl(trimmed, 1)
            ?: return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        val cacheKey = normalizedSearchKey(trimmed)
        getCachedSearch(cacheKey, clockMs())?.let {
            return if (cancellationRequested()) {
                VodSearchPageResult.PageError(page, VodLoadError.NETWORK)
            } else {
                searchResult(page, it)
            }
        }
        val outcome = fetchOnce(url, VodRequestStage.CATALOG)
        if (outcome is FetchOutcome.Failure) {
            if (!outcome.failure.cancelled) logFailure("search", outcome.failure)
            return VodSearchPageResult.PageError(
                page,
                if (outcome.failure.cancelled) VodLoadError.NETWORK else outcome.failure.error,
            )
        }
        val response = (outcome as FetchOutcome.Response).response
        val parsed = when (val body = LxyyPayloadParser.parseSearch(response.body)) {
            is LxyyParseResult.Invalid -> {
                logFailure("search", FetchFailure(VodLoadError.PARSE, body.detailCode, false, response.status))
                return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
            }
            is LxyyParseResult.Rejected -> {
                logFailure("search", FetchFailure(VodLoadError.UPSTREAM, body.detailCode, false, response.status))
                return VodSearchPageResult.PageError(page, VodLoadError.UPSTREAM)
            }
            is LxyyParseResult.Success -> body
        }
        if (cancellationRequested()) {
            return VodSearchPageResult.PageError(page, VodLoadError.NETWORK)
        }
        if (!parsed.partial) {
            cacheSearch(cacheKey, parsed.value, clockMs())
        }
        if (cancellationRequested()) {
            return VodSearchPageResult.PageError(page, VodLoadError.NETWORK)
        }
        return searchResult(page, parsed.value)
    }

    private fun searchResult(page: Int, groups: List<LxyySearchGroup>): VodSearchPageResult {
        val works = groups.filter { it.isVisible() }.map { toSummary(it) }
        return VodSearchPageResult.Success(
            page = page,
            works = works,
            hasMore = false,
            totalCount = works.size,
        )
    }

    private fun toSummary(group: LxyySearchGroup): VodWorkSummary {
        val rows = group.orderedRows()
        val categoryId = when (group.key.mediaType) {
            LxyyMediaType.MOVIE -> "movie"
            LxyyMediaType.SERIES -> "tv"
            LxyyMediaType.UNKNOWN -> ""
        }
        return VodWorkSummary(
            siteKey = LxyySiteProfile.SITE_KEY,
            workId = group.workId,
            categoryId = categoryId,
            title = rows.firstNotNullOfOrNull { it.rawTitle.takeIf(String::isNotBlank) }.orEmpty(),
            posterUrl = rows.firstNotNullOfOrNull {
                LxyyProtocol.normalizePosterUrl(it.posterUrl)
            }.orEmpty(),
            detailPageUrl = "",
            badgeText = rows.firstNotNullOfOrNull { it.remarks.takeIf(String::isNotBlank) }.orEmpty(),
            subtitle = rows.firstNotNullOfOrNull { it.typeRaw.takeIf(String::isNotBlank) }.orEmpty(),
            year = group.key.year,
            area = rows.firstNotNullOfOrNull { it.area.takeIf(String::isNotBlank) },
        )
    }

    private fun baseDetailFromSearch(workId: String, group: LxyySearchGroup): VodWorkDetail {
        val rows = group.orderedRows()
        val title = rows.firstNotNullOfOrNull { it.rawTitle.takeIf(String::isNotBlank) }.orEmpty()
        val poster = rows.firstNotNullOfOrNull {
            LxyyProtocol.normalizePosterUrl(it.posterUrl)
        }.orEmpty()
        val area = rows.firstNotNullOfOrNull { it.area.takeIf(String::isNotBlank) }
        val typeRaw = rows.firstNotNullOfOrNull { it.typeRaw.takeIf(String::isNotBlank) }
        val genres = splitGenres(typeRaw)
        val metaTags = LinkedHashSet<String>().apply {
            group.key.year?.let { add(it.toString()) }
            area?.let { add(it) }
            addAll(genres)
        }.toList()
        return VodWorkDetail(
            siteKey = LxyySiteProfile.SITE_KEY,
            workId = workId,
            title = title,
            posterUrl = poster,
            synopsis = "",
            seasons = emptyList(),
            metaTags = metaTags,
            year = group.key.year,
            area = area,
            genres = genres,
            sourcesState = VodAsyncSourcesState.Failed(VodSiteError.EmptyPlayableSources),
        )
    }

    private fun buildDetailFromSuccess(
        workId: String,
        key: LxyyWorkKey,
        successes: List<LxyyDetailRow>,
    ): VodWorkDetail {
        val baseTitle = successes.firstNotNullOfOrNull { it.name.takeIf(String::isNotBlank) }.orEmpty()
        val poster = successes.firstNotNullOfOrNull { it.posterUrl.takeIf(String::isNotBlank) }.orEmpty()
        val synopsis = successes.firstNotNullOfOrNull { it.synopsis.takeIf(String::isNotBlank) }.orEmpty()
        val area = successes.firstNotNullOfOrNull { it.area?.takeIf(String::isNotBlank) }
        val typeRaw = successes.firstNotNullOfOrNull { it.typeRaw.takeIf(String::isNotBlank) }
        val year = successes.firstNotNullOfOrNull { it.year } ?: key.year
        val genres = splitGenres(typeRaw)

        val sourceGroups = ArrayList<VodSourceGroup>()
        for (row in successes) {
            val validGroups = row.groups.filter { it.episodes.isNotEmpty() }
            val baseName = row.sourceName.trim().ifEmpty { row.source }
            val appendGroup = validGroups.size > 1
            for (episodeGroup in validGroups) {
                val sourceId = LxyyProtocol.encodeSourceId(
                    row.source,
                    episodeGroup.group,
                    row.upstreamId,
                ) ?: continue
                val episodes = episodeGroup.episodes.mapNotNull { episode ->
                    val episodeId = LxyyProtocol.encodeEpisodeId(
                        row.source,
                        episodeGroup.group,
                        episode.name,
                    ) ?: return@mapNotNull null
                    VodEpisode(
                        title = episode.name,
                        ref = VodEpisodeRef(
                            siteKey = LxyySiteProfile.SITE_KEY,
                            workId = workId,
                            sourceId = sourceId,
                            episodeId = episodeId,
                            playPageUrl = null,
                            providerId = row.source,
                        ),
                    )
                }
                if (episodes.isEmpty()) continue
                val displayName = if (appendGroup) "$baseName · ${episodeGroup.group}" else baseName
                sourceGroups.add(
                    VodSourceGroup(
                        sourceId = sourceId,
                        providerId = row.source,
                        displayName = displayName,
                        availability = VodSourceAvailability.AVAILABLE,
                        episodes = episodes,
                    ),
                )
            }
        }
        val best = sourceGroups.firstOrNull { candidate ->
            sourceGroups.none { it.episodes.size > candidate.episodes.size }
        }
        val seasons = best?.let { group ->
            listOf(
                VodSeason(
                    seasonNumber = 1,
                    title = "第 1 季",
                    posterUrl = poster,
                    episodes = group.episodes,
                    airYear = year,
                ),
            )
        }.orEmpty()
        val metaTags = LinkedHashSet<String>().apply {
            year?.let { add(it.toString()) }
            area?.let { add(it) }
            addAll(genres)
        }.toList()
        return VodWorkDetail(
            siteKey = LxyySiteProfile.SITE_KEY,
            workId = workId,
            title = baseTitle,
            posterUrl = poster,
            synopsis = synopsis,
            seasons = seasons,
            metaTags = metaTags,
            year = year,
            area = area,
            genres = genres,
            sourcesState = if (sourceGroups.isEmpty()) {
                VodAsyncSourcesState.Failed(VodSiteError.EmptyPlayableSources)
            } else {
                VodAsyncSourcesState.Loaded(sourceGroups)
            },
        )
    }

    private fun splitGenres(typeRaw: String?): List<String> =
        typeRaw.orEmpty()
            .split(',', '，', '、')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun cancellationRequested(): Boolean =
        VodControlCancellation.isCancelled() || Thread.currentThread().isInterrupted

    private fun cancelledFailure(): FetchFailure =
        FetchFailure(VodLoadError.NETWORK, "cancelled", stopAll = false, cancelled = true)

    private fun cancelledDetail(): VodDetailResult =
        VodDetailResult.Failure(VodLoadError.NETWORK, "cancelled")

    private fun FetchFailure.asDetailResult(): VodDetailResult =
        if (cancelled) cancelledDetail() else VodDetailResult.Failure(error, detailCode)

    private fun normalizedSearchKey(query: String): String =
        VodCrossSiteMatcher.normalizeTitle(query)

    private fun getCachedSearch(key: String, now: Long): List<LxyySearchGroup>? = synchronized(cacheLock) {
        val entry = searchCache[key]
        when {
            entry == null -> null
            now - entry.storedAtMs >= SEARCH_CACHE_TTL_MS -> {
                searchCache.remove(key)
                null
            }
            else -> entry.groups
        }
    }

    private fun cacheSearch(key: String, groups: List<LxyySearchGroup>, now: Long) {
        synchronized(cacheLock) {
            searchCache.remove(key)
            searchCache[key] = CachedSearch(groups, now)
            if (searchCache.size > CACHE_MAX_ENTRIES) {
                searchCache.keys.firstOrNull()?.let(searchCache::remove)
            }
        }
    }

    private fun getCachedDetail(workId: String, now: Long): VodWorkDetail? = synchronized(cacheLock) {
        val entry = detailCache[workId]
        when {
            entry == null -> null
            now - entry.storedAtMs >= DETAIL_CACHE_TTL_MS -> {
                detailCache.remove(workId)
                null
            }
            else -> entry.detail
        }
    }

    private fun cacheDetail(workId: String, detail: VodWorkDetail, now: Long) {
        synchronized(cacheLock) {
            detailCache.remove(workId)
            detailCache[workId] = CachedDetail(detail, now)
            if (detailCache.size > CACHE_MAX_ENTRIES) {
                detailCache.keys.firstOrNull()?.let(detailCache::remove)
            }
        }
    }

    private fun fetchDetailRows(
        key: LxyyWorkKey,
        rows: List<LxyySearchRow>,
        budget: Budget,
    ): DetailBatch {
        val outcomes = arrayOfNulls<DetailOutcome>(rows.size)
        val tasks = arrayOfNulls<DetailTask>(rows.size)
        val parentScope = VodControlCancellation.current()
        val completion: CompletionService<IndexedDetail> = ExecutorCompletionService(detailExecutor)
        var pending = 0
        var callerCancelled = false
        for ((index, searchRow) in rows.withIndex()) {
            if (cancellationRequested()) {
                callerCancelled = true
                break
            }
            val url = LxyyProtocol.detailUrl(searchRow.source, searchRow.upstreamId)
            if (url == null) {
                outcomes[index] = DetailOutcome.Failure(
                    FetchFailure(VodLoadError.PARSE, "contract_mismatch", stopAll = false),
                )
                continue
            }
            val token = LinkedCancellationToken(parentScope?.token)
            val future = completion.submit(Callable {
                val scope = VodControlCancellation.Scope(
                    token = token,
                    trace = parentScope?.trace,
                )
                VodControlCancellation.withScope(scope) {
                    val outcome = try {
                        val fetched = if (cancellationRequested()) {
                            FetchOutcome.Failure(cancelledFailure())
                        } else {
                            fetchWithRetry(url, budget, VodRequestStage.DETAIL)
                        }
                        when (fetched) {
                            is FetchOutcome.Failure -> DetailOutcome.Failure(fetched.failure)
                            is FetchOutcome.Response ->
                                parseDetailResponse(fetched.response, key, searchRow)
                        }
                    } catch (_: InterruptedException) {
                        DetailOutcome.Failure(cancelledFailure())
                    } catch (_: Exception) {
                        DetailOutcome.Failure(
                            FetchFailure(VodLoadError.PARSE, "parse_error", stopAll = false),
                        )
                    } finally {
                        token.dispose()
                    }
                    IndexedDetail(index, outcome)
                }
            })
            tasks[index] = DetailTask(future, token)
            pending += 1
        }

        var timedOut = false
        var stopped = false
        while (pending > 0) {
            if (cancellationRequested()) {
                callerCancelled = true
                cancelTasks(tasks)
                break
            }
            if (budget.remainingMs() <= 0) {
                timedOut = true
                cancelTasks(tasks)
                break
            }
            val done = try {
                completion.poll(POLL_SLICE_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                callerCancelled = true
                cancelTasks(tasks)
                break
            } ?: continue
            pending -= 1
            val item = try {
                done.get()
            } catch (_: CancellationException) {
                continue
            } catch (_: ExecutionException) {
                continue
            }
            outcomes[item.index] = item.outcome
            if (item.outcome is DetailOutcome.Failure && item.outcome.failure.stopAll) {
                stopped = true
                cancelTasks(tasks)
                break
            }
        }
        drainCompleted(completion, outcomes)
        for (task in tasks) task?.token?.dispose()

        val successes = ArrayList<LxyyDetailRow>()
        val failures = ArrayList<FetchFailure>()
        for (index in rows.indices) {
            val outcome = outcomes[index] ?: continue
            val searchRow = rows[index]
            when (outcome) {
                is DetailOutcome.Failure -> {
                    val failure = outcome.failure
                    if (failure.cancelled) continue
                    failures.add(failure)
                    logFailure("detail", failure, searchRow.source)
                    if (failure.stopAll) stopped = true
                }
                is DetailOutcome.Row -> successes.add(outcome.row)
            }
        }
        if (timedOut && failures.none { it.error == VodLoadError.TIMEOUT }) {
            failures.add(FetchFailure(VodLoadError.TIMEOUT, "timeout", stopAll = false))
        }
        if (failures.any { it.stopAll }) stopped = true
        return DetailBatch(
            successes = successes,
            failures = failures,
            stopped = stopped,
            timedOut = timedOut,
            cancelled = callerCancelled || cancellationRequested(),
        )
    }

    private fun parseDetailResponse(
        response: LxyyHttpResult,
        key: LxyyWorkKey,
        searchRow: LxyySearchRow,
    ): DetailOutcome = when (
        val parsed = LxyyPayloadParser.parseDetails(
            response.body,
            key.mediaType == LxyyMediaType.MOVIE,
        )
    ) {
        is LxyyParseResult.Invalid -> DetailOutcome.Failure(
            FetchFailure(
                VodLoadError.PARSE,
                parsed.detailCode,
                stopAll = false,
                httpCode = response.status,
            ),
        )
        is LxyyParseResult.Rejected -> DetailOutcome.Failure(
            FetchFailure(
                VodLoadError.UPSTREAM,
                parsed.detailCode,
                stopAll = parsed.detailCode == "need_captcha",
                httpCode = response.status,
            ),
        )
        is LxyyParseResult.Success -> {
            val row = parsed.value.firstOrNull {
                it.source == searchRow.source && it.upstreamId == searchRow.upstreamId
            }
            if (row == null) {
                DetailOutcome.Failure(
                    FetchFailure(
                        VodLoadError.PARSE,
                        "parse_error",
                        stopAll = false,
                        httpCode = response.status,
                    ),
                )
            } else {
                DetailOutcome.Row(row)
            }
        }
    }

    private fun cancelTasks(tasks: Array<DetailTask?>) {
        for (task in tasks) {
            if (task == null || task.future.isDone) continue
            task.token.cancel()
            task.future.cancel(true)
        }
    }

    private fun drainCompleted(
        completion: CompletionService<IndexedDetail>,
        outcomes: Array<DetailOutcome?>,
    ) {
        while (true) {
            val done = completion.poll() ?: return
            try {
                val item = done.get()
                outcomes[item.index] = item.outcome
            } catch (_: CancellationException) {
                // Canceled tasks have no outcome to merge.
            } catch (_: ExecutionException) {
                // An unexpected worker failure is converted by the missing outcome path.
            }
        }
    }

    private fun aggregateFailure(failures: List<FetchFailure>): FetchFailure {
        if (failures.isEmpty()) return FetchFailure(VodLoadError.UPSTREAM, "upstream_rejected", false)
        val rank = mapOf(
            VodLoadError.UPSTREAM to 0,
            VodLoadError.PARSE to 1,
            VodLoadError.TIMEOUT to 2,
            VodLoadError.NETWORK to 3,
        )
        return failures.minByOrNull { rank[it.error] ?: 4 } ?: failures.first()
    }

    private sealed interface FetchOutcome {
        data class Response(val response: LxyyHttpResult) : FetchOutcome
        data class Failure(val failure: FetchFailure) : FetchOutcome
    }

    private data class FetchFailure(
        val error: VodLoadError,
        val detailCode: String,
        val stopAll: Boolean,
        val httpCode: Int? = null,
        val retryable: Boolean = false,
        val cancelled: Boolean = false,
    )

    private data class IndexedDetail(val index: Int, val outcome: DetailOutcome)

    private sealed interface DetailOutcome {
        data class Row(val row: LxyyDetailRow) : DetailOutcome
        data class Failure(val failure: FetchFailure) : DetailOutcome
    }

    private class DetailTask(
        val future: Future<IndexedDetail>,
        val token: LinkedCancellationToken,
    )

    private data class DetailBatch(
        val successes: List<LxyyDetailRow>,
        val failures: List<FetchFailure>,
        val stopped: Boolean,
        val timedOut: Boolean,
        val cancelled: Boolean,
    )

    private class LinkedCancellationToken(parent: VodCancellationHandle?) : VodCancellationHandle {
        private val token = VodPreparationToken()
        private val parentRef = parent
        private val disposed = AtomicBoolean(false)
        private val parentHandler: (() -> Unit)? = if (parent != null) {
            val handler: () -> Unit = { token.cancel() }
            parent.registerClose(handler)
            handler
        } else {
            null
        }

        init {
            if (parent?.isCancelled == true) token.cancel()
        }

        override val isCancelled: Boolean
            get() = token.isCancelled

        override fun registerClose(handler: () -> Unit) = token.registerClose(handler)

        override fun unregisterClose(handler: () -> Unit) = token.unregisterClose(handler)

        fun cancel() = token.cancel()

        fun dispose() {
            if (!disposed.compareAndSet(false, true)) return
            val handler = parentHandler ?: return
            parentRef?.unregisterClose(handler)
        }
    }

    private class Budget(private val clockMs: () -> Long) {
        private val deadlineMs: Long = clockMs() + TOTAL_BUDGET_MS
        private var attemptsLeft: Int = MAX_HTTP_ATTEMPTS
        fun remainingMs(): Long = deadlineMs - clockMs()

        @Synchronized
        fun tryAcquireAttempt(): Boolean {
            if (attemptsLeft <= 0 || remainingMs() <= MIN_REQUEST_MARGIN_MS) return false
            attemptsLeft -= 1
            return true
        }
    }

    private fun fetchWithRetry(
        url: String,
        budget: Budget,
        stage: VodRequestStage,
    ): FetchOutcome {
        var attempt = 0
        var last: FetchFailure? = null
        while (true) {
            if (cancellationRequested()) return FetchOutcome.Failure(cancelledFailure())
            if (!budget.tryAcquireAttempt()) {
                return FetchOutcome.Failure(
                    last ?: FetchFailure(
                        VodLoadError.TIMEOUT,
                        "timeout",
                        stopAll = false,
                        retryable = false,
                    ),
                )
            }
            val remaining = budget.remainingMs()
            if (remaining <= 0) {
                return FetchOutcome.Failure(
                    last ?: FetchFailure(
                        VodLoadError.TIMEOUT,
                        "timeout",
                        stopAll = false,
                        retryable = false,
                    ),
                )
            }
            val outcome = executeOnce(url, remaining, stage)
            if (outcome is FetchOutcome.Response) return outcome
            val failure = (outcome as FetchOutcome.Failure).failure
            if (failure.cancelled) return outcome
            last = failure
            attempt += 1
            if (attempt >= 2 || !failure.retryable) return outcome
            if (cancellationRequested()) return FetchOutcome.Failure(cancelledFailure())
            if (budget.remainingMs() < RETRY_MARGIN_MS) return outcome
        }
    }

    private fun fetchOnce(url: String, stage: VodRequestStage): FetchOutcome =
        executeOnce(url, null, stage)

    private fun executeOnce(
        url: String,
        remainingBudgetMs: Long?,
        stage: VodRequestStage,
    ): FetchOutcome {
        if (cancellationRequested()) return FetchOutcome.Failure(cancelledFailure())
        return try {
            val response = fetcher.get(url, stage, remainingBudgetMs)
            if (cancellationRequested()) return FetchOutcome.Failure(cancelledFailure())
            when {
                response.status !in 200..299 -> FetchOutcome.Failure(
                    FetchFailure(
                        VodLoadError.UPSTREAM,
                        httpDetailCode(response.status),
                        stopAll = response.status == 403 || response.status == 429,
                        httpCode = response.status,
                    ),
                )
                LxyyProtocol.isChallenge(response.headers, response.body) -> FetchOutcome.Failure(
                    FetchFailure(
                        VodLoadError.UPSTREAM,
                        "safety_rejected",
                        stopAll = true,
                        httpCode = response.status,
                    ),
                )
                else -> FetchOutcome.Response(response)
            }
        } catch (_: LxyyRequestCancelledException) {
            FetchOutcome.Failure(cancelledFailure())
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            FetchOutcome.Failure(cancelledFailure())
        } catch (_: LxyyBodyTooLargeException) {
            FetchOutcome.Failure(FetchFailure(VodLoadError.PARSE, "body_too_large", stopAll = false))
        } catch (_: LxyyControlRejectedException) {
            FetchOutcome.Failure(FetchFailure(VodLoadError.UPSTREAM, "safety_rejected", stopAll = true))
        } catch (_: SocketTimeoutException) {
            if (cancellationRequested()) {
                FetchOutcome.Failure(cancelledFailure())
            } else {
                FetchOutcome.Failure(
                    FetchFailure(VodLoadError.TIMEOUT, "timeout", stopAll = false, retryable = true),
                )
            }
        } catch (_: IOException) {
            if (cancellationRequested()) {
                FetchOutcome.Failure(cancelledFailure())
            } else {
                FetchOutcome.Failure(
                    FetchFailure(VodLoadError.NETWORK, "network_error", stopAll = false, retryable = true),
                )
            }
        } catch (_: Exception) {
            if (cancellationRequested()) {
                FetchOutcome.Failure(cancelledFailure())
            } else {
                FetchOutcome.Failure(
                    FetchFailure(VodLoadError.PARSE, "parse_error", stopAll = false),
                )
            }
        }
    }

    private fun httpDetailCode(status: Int): String = when (status) {
        401 -> "http_401"
        403 -> "http_forbidden"
        404, 410 -> "http_404"
        429 -> "http_429"
        else -> "http_$status"
    }

    private fun logFailure(stage: String, failure: FetchFailure, source: String? = null) {
        val sourcePart = source?.let { " source=$it" }.orEmpty()
        logSink.w(TAG) {
            "lxyy $stage failed$sourcePart detail=${failure.detailCode} status=${failure.httpCode ?: 0}"
        }
    }

    companion object {
        private val TAG = LogTag.HTTP
        private const val TOTAL_BUDGET_MS = 12_000L
        private const val MIN_REQUEST_MARGIN_MS = 1_000L
        private const val RETRY_MARGIN_MS = 2_000L
        private const val MAX_HTTP_ATTEMPTS = 6
        private const val MAX_DETAIL_CONCURRENCY = 4
        private const val POLL_SLICE_MS = 25L
        private const val SEARCH_CACHE_TTL_MS = 90_000L
        private const val DETAIL_CACHE_TTL_MS = 60_000L
        private const val CACHE_MAX_ENTRIES = 32
        private val SHARED_DETAIL_EXECUTOR: ExecutorService = Executors.newFixedThreadPool(
            MAX_DETAIL_CONCURRENCY,
        ) { runnable ->
            Thread(runnable, "lxyy-detail").apply { isDaemon = true }
        }
    }
}
