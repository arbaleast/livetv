package com.livetv.android.data.vod.lxyy

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.vod.VodAsyncSourcesState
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
import java.io.IOException
import java.net.SocketTimeoutException

/** lxyy 目录加载器：目录页本地拒绝，搜索单页聚合，详情串行拉取直连来源。 */
class LxyyCatalogLoader(
    private val fetcher: LxyyHttpFetcher = LxyyPinnedHttpFetcher(),
    private val logSink: LogSink = NoOpLogSink,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {

    @Suppress("UNUSED_PARAMETER")
    fun loadPage(categoryId: String, page: Int): VodPageResult =
        VodPageResult.PageError(page, VodLoadError.PARSE)

    @Suppress("UNUSED_PARAMETER")
    fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult {
        val key = LxyyProtocol.decodeWorkId(workId)
            ?: return VodDetailResult.Failure(VodLoadError.PARSE, "contract_mismatch")
        val searchUrl = LxyyProtocol.searchUrl(key.normalizedTitle, 1)
            ?: return VodDetailResult.Failure(VodLoadError.PARSE, "contract_mismatch")
        val budget = Budget(clockMs)
        val searchOutcome = fetchWithRetry(searchUrl, budget)
        if (searchOutcome is FetchOutcome.Failure) {
            logFailure("search", searchOutcome.failure)
            return VodDetailResult.Failure(searchOutcome.failure.error, searchOutcome.failure.detailCode)
        }
        val searchResponse = (searchOutcome as FetchOutcome.Response).response
        val searchParsed = LxyyPayloadParser.parseSearch(searchResponse.body)
        val allGroups = when (searchParsed) {
            is LxyyParseResult.Invalid ->
                return VodDetailResult.Failure(VodLoadError.PARSE, searchParsed.detailCode)
            is LxyyParseResult.Rejected -> {
                logFailure("search", FetchFailure(VodLoadError.UPSTREAM, searchParsed.detailCode, false))
                return VodDetailResult.Failure(VodLoadError.UPSTREAM, searchParsed.detailCode)
            }
            is LxyyParseResult.Success -> searchParsed.value
        }
        val group = allGroups.firstOrNull { it.key == key }
            ?: run {
                val failure = FetchFailure(VodLoadError.UPSTREAM, "work_not_found", stopAll = false)
                logFailure("search", failure)
                return VodDetailResult.Failure(failure.error, failure.detailCode)
            }
        val usableRows = group.usableRows()
        if (usableRows.isEmpty()) {
            return VodDetailResult.Success(baseDetailFromSearch(workId, group))
        }

        val successes = ArrayList<LxyyDetailRow>()
        val failures = ArrayList<FetchFailure>()
        var stopped = false
        for (searchRow in usableRows) {
            if (stopped) break
            val url = LxyyProtocol.detailUrl(searchRow.source, searchRow.upstreamId)
            if (url == null) {
                failures.add(FetchFailure(VodLoadError.PARSE, "contract_mismatch", false))
                continue
            }
            val outcome = fetchWithRetry(url, budget)
            if (outcome is FetchOutcome.Failure) {
                failures.add(outcome.failure)
                logFailure("detail", outcome.failure, searchRow.source)
                if (outcome.failure.stopAll) stopped = true
                continue
            }
            val response = (outcome as FetchOutcome.Response).response
            val parsed = LxyyPayloadParser.parseDetails(response.body, key.mediaType == LxyyMediaType.MOVIE)
            when (parsed) {
                is LxyyParseResult.Invalid -> {
                    failures.add(FetchFailure(VodLoadError.PARSE, parsed.detailCode, false, response.status))
                    logFailure("detail", failures.last(), searchRow.source)
                }
                is LxyyParseResult.Rejected -> {
                    val stop = parsed.detailCode == "need_captcha"
                    val failure = FetchFailure(
                        VodLoadError.UPSTREAM,
                        parsed.detailCode,
                        stop,
                        response.status,
                    )
                    failures.add(failure)
                    logFailure("detail", failure, searchRow.source)
                    if (stop) stopped = true
                }
                is LxyyParseResult.Success -> {
                    val row = parsed.value.firstOrNull {
                        it.source == searchRow.source && it.upstreamId == searchRow.upstreamId
                    }
                    if (row == null) {
                        val failure = FetchFailure(
                            VodLoadError.PARSE,
                            "parse_error",
                            false,
                            response.status,
                        )
                        failures.add(failure)
                        logFailure("detail", failure, searchRow.source)
                    } else {
                        successes.add(row)
                    }
                }
            }
        }

        if (successes.isEmpty()) {
            val failure = aggregateFailure(failures)
            logFailure("detail", failure)
            return VodDetailResult.Failure(failure.error, failure.detailCode)
        }
        return VodDetailResult.Success(buildDetailFromSuccess(workId, key, successes))
    }

    fun searchPage(query: String, page: Int): VodSearchPageResult {
        if (page > 1) {
            return VodSearchPageResult.Success(page, emptyList(), hasMore = false, totalCount = 0)
        }
        val trimmed = query.trim()
        if (page < 1 || trimmed.isEmpty()) {
            return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        }
        val url = LxyyProtocol.searchUrl(trimmed, 1)
            ?: return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        val outcome = fetchOnce(url)
        if (outcome is FetchOutcome.Failure) {
            logFailure("search", outcome.failure)
            return VodSearchPageResult.PageError(page, outcome.failure.error)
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
            is LxyyParseResult.Success -> body.value
        }
        val works = parsed.filter { it.isVisible() }.map { toSummary(it) }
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
    )

    private class Budget(private val clockMs: () -> Long) {
        val deadlineMs: Long = clockMs() + TOTAL_BUDGET_MS
        var attemptsLeft: Int = MAX_HTTP_ATTEMPTS
        fun remainingMs(): Long = deadlineMs - clockMs()
    }

    private fun fetchWithRetry(url: String, budget: Budget): FetchOutcome {
        var attempt = 0
        var last: FetchFailure? = null
        while (true) {
            if (budget.attemptsLeft <= 0 || budget.remainingMs() < MIN_REQUEST_MARGIN_MS) {
                return FetchOutcome.Failure(
                    last ?: FetchFailure(
                        VodLoadError.TIMEOUT,
                        "timeout",
                        stopAll = false,
                        retryable = false,
                    ),
                )
            }
            budget.attemptsLeft -= 1
            val outcome = executeOnce(url)
            if (outcome is FetchOutcome.Response) return outcome
            val failure = (outcome as FetchOutcome.Failure).failure
            last = failure
            attempt += 1
            if (attempt >= 2 || !failure.retryable) return outcome
            if (budget.remainingMs() < RETRY_MARGIN_MS) return outcome
        }
    }

    private fun fetchOnce(url: String): FetchOutcome = executeOnce(url)

    private fun executeOnce(url: String): FetchOutcome = try {
        val response = fetcher.get(url)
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
    } catch (e: InterruptedException) {
        throw e
    } catch (_: LxyyBodyTooLargeException) {
        FetchOutcome.Failure(FetchFailure(VodLoadError.PARSE, "body_too_large", stopAll = false))
    } catch (_: LxyyControlRejectedException) {
        FetchOutcome.Failure(FetchFailure(VodLoadError.UPSTREAM, "safety_rejected", stopAll = true))
    } catch (_: SocketTimeoutException) {
        FetchOutcome.Failure(FetchFailure(VodLoadError.TIMEOUT, "timeout", stopAll = false, retryable = true))
    } catch (_: IOException) {
        FetchOutcome.Failure(FetchFailure(VodLoadError.NETWORK, "network_error", stopAll = false, retryable = true))
    } catch (_: Exception) {
        FetchOutcome.Failure(FetchFailure(VodLoadError.PARSE, "parse_error", stopAll = false))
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
        private const val TOTAL_BUDGET_MS = 18_000L
        private const val MIN_REQUEST_MARGIN_MS = 1_000L
        private const val RETRY_MARGIN_MS = 2_000L
        private const val MAX_HTTP_ATTEMPTS = 6
    }
}
