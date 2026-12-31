package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodMetadataSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/**
 * 豆瓣元数据网关实现：代理传输 + 并发闸门 + Single-flight + 熔断 + P1–P4 匹配。
 *
 * 本类不直接保存映射索引；映射与负缓存仍由协调层负责。仅当匹配器明确给出
 * `NotFound` / `Ambiguous`（且期间没有超时、429、403/封控、5xx 或熔断）时才向协调层返回负结果。
 */
class DoubanMetadataClient(
    private val configStore: VodMetadataConfigStore,
    private val transport: DoubanTransport,
    private val circuitBreaker: DoubanCircuitBreaker = DoubanCircuitBreaker(),
    private val logSink: ((String) -> Unit)? = null,
) : DoubanMetadataGateway {

    private val semaphore = Semaphore(MAX_CONCURRENT_REQUESTS, true)
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<DoubanGatewayResult>>()
    private val circuitRejected = ThreadLocal<Boolean>()

    init {
        configStore.addDoubanConfigChangedListener {
            circuitBreaker.reset()
            inFlight.clear()
        }
    }

    /**
     * 热路径 P0 详情请求：允许作为 HALF_OPEN 探针。
     * 404 映射为 [DoubanGatewayResult.SubjectRemoved]，不写负缓存。
     */
    override fun fetchByDoubanId(
        doubanId: String,
        mediaType: DoubanMediaType,
    ): DoubanGatewayResult = fetchByDoubanId(doubanId, mediaType, forceRefresh = false)

    override fun fetchByDoubanId(
        doubanId: String,
        mediaType: DoubanMediaType,
        forceRefresh: Boolean,
    ): DoubanGatewayResult {
        circuitRejected.remove()
        if (!isDoubanEnabled()) {
            return emitClientLog("hot", safeTargetId(doubanId), DoubanGatewayResult.Disabled)
        }
        if (!IS_DOUBAN_ID.matches(doubanId)) {
            return emitClientLog("hot", "invalid", DoubanGatewayResult.TransientFailure)
        }
        val result = singleFlight("subject:$doubanId", forceRefresh) {
            when (val result = executeWithCircuit(allowProbe = true) {
                transport.subject(doubanId, mediaType)
            }) {
                is DoubanTransportResult.SubjectSuccess -> DoubanGatewayResult.Success(
                    source = toMetadataSource(result.subject),
                    doubanId = result.subject.doubanId,
                    matchLevel = "P0",
                    cacheMaxAgeSec = result.maxAgeSeconds,
                )
                DoubanTransportResult.NotFound -> DoubanGatewayResult.SubjectRemoved
                is DoubanTransportResult.RateLimited -> DoubanGatewayResult.RateLimited
                is DoubanTransportResult.Blocked -> DoubanGatewayResult.Blocked
                is DoubanTransportResult.AuthError -> DoubanGatewayResult.Disabled
                DoubanTransportResult.InvalidRequest,
                DoubanTransportResult.ParseError,
                is DoubanTransportResult.TransientError,
                is DoubanTransportResult.SearchSuccess -> DoubanGatewayResult.TransientFailure
            }
        }
        return emitClientLog("hot", doubanId, result)
    }

    /**
     * 冷路径：先搜索，再由 [DoubanMatcher] 执行 P1–P4。冷搜索不可充当 HALF_OPEN 探针。
     */
    override fun matchAndFetch(anchor: DoubanMatchAnchor): DoubanGatewayResult =
        matchAndFetch(anchor, forceRefresh = false)

    override fun matchAndFetch(
        anchor: DoubanMatchAnchor,
        forceRefresh: Boolean,
    ): DoubanGatewayResult {
        circuitRejected.remove()
        val rawMediaType = anchor.mediaType.trim().lowercase()
        val targetLabel = when (rawMediaType) {
            "movie", "tv" -> rawMediaType
            else -> "other"
        }
        val preferredPath = if (
            transport.supportsImdbQuerySearch && !anchor.imdbId.isNullOrBlank()
        ) {
            "cold_imdb"
        } else {
            "cold_title"
        }
        if (!isDoubanEnabled()) {
            return emitClientLog(preferredPath, targetLabel, DoubanGatewayResult.Disabled)
        }
        val mediaType = when (rawMediaType) {
            "movie" -> DoubanMediaType.MOVIE
            "tv" -> DoubanMediaType.TV
            else -> return emitClientLog(
                preferredPath,
                targetLabel,
                DoubanGatewayResult.Disabled,
            )
        }
        val query = buildQuery(anchor)
        val imdbQuery = anchor.imdbId?.trim()?.takeIf { it.isNotEmpty() }
        val tryImdbFirst = transport.supportsImdbQuerySearch && imdbQuery != null
        if (!tryImdbFirst && query == null) {
            return emitClientLog(preferredPath, targetLabel, DoubanGatewayResult.Disabled)
        }
        var usedPath = preferredPath
        val result = singleFlight("match:${anchor.workKey}:${anchor.tmdbFingerprint}", forceRefresh) {
            if (tryImdbFirst && imdbQuery != null) {
                val imdbResult = executeWithCircuit(allowProbe = false) {
                    transport.search(imdbQuery, mediaType, year = null)
                }
                when (imdbResult) {
                    is DoubanTransportResult.SearchSuccess -> {
                        if (imdbResult.items.isNotEmpty()) {
                            when (val matched = handleSearchSuccess(
                                anchor = anchor,
                                mediaType = mediaType,
                                candidates = imdbResult.items,
                            )) {
                                is DoubanGatewayResult.NotFound,
                                is DoubanGatewayResult.Ambiguous,
                                is DoubanGatewayResult.SubjectRemoved -> Unit
                                // 命中或风控/瞬时/鉴权失败：立即收敛，绝不补发标题搜索。
                                else -> return@singleFlight matched
                            }
                        }
                        // Success(emptyList()) 或未命中 → 回退既有中文标题/原名搜索。
                    }
                    // Blocked / RateLimited / TransientError / AuthError / ParseError 等：
                    // 立即中止并透传失败态，绝不继续发起第二次标题搜索。
                    else -> return@singleFlight mapTransportFailureToGateway(imdbResult)
                }
            }
            usedPath = "cold_title"
            if (query == null) return@singleFlight DoubanGatewayResult.Disabled
            val searchResult = executeWithCircuit(allowProbe = false) {
                transport.search(query, mediaType, anchor.year)
            }
            when (searchResult) {
                is DoubanTransportResult.SearchSuccess ->
                    handleSearchSuccess(anchor, mediaType, searchResult.items)
                else -> mapTransportFailureToGateway(searchResult)
            }
        }
        return emitClientLog(usedPath, targetLabel, result)
    }

    private fun handleSearchSuccess(
        anchor: DoubanMatchAnchor,
        mediaType: DoubanMediaType,
        candidates: List<DoubanSearchCandidate>,
    ): DoubanGatewayResult {
        val match = DoubanMatcher.match(anchor, candidates) { candidateId ->
            if (transport.prefersDetailWithoutHtmlImdb) {
                // 直连模式：不默认用桌面 HTML 补查 IMDb，让匹配器直接进入本地 P2/P3 判定。
                DoubanTransportResult.NotFound
            } else {
                executeWithCircuit(allowProbe = false) {
                    // P1 补查 Top 2 候选详情校验 imdb_id：代理模式保持既有 HTML/代理路径。
                    transport.subject(candidateId, mediaType, requireImdbId = true)
                }
            }
        }
        return when (match) {
            is DoubanMatchResult.Matched -> {
                var fetchedMaxAge: Long? = null
                val subject = match.subject ?: run {
                    when (
                        val detail = executeWithCircuit(allowProbe = false) {
                            transport.subject(
                                match.candidate.doubanId,
                                mediaType,
                                requireImdbId = false,
                            )
                        }
                    ) {
                        is DoubanTransportResult.SubjectSuccess -> {
                            fetchedMaxAge = detail.maxAgeSeconds
                            detail.subject
                        }
                        DoubanTransportResult.NotFound -> return DoubanGatewayResult.SubjectRemoved
                        DoubanTransportResult.InvalidRequest -> return DoubanGatewayResult.TransientFailure
                        is DoubanTransportResult.AuthError -> return DoubanGatewayResult.Disabled
                        is DoubanTransportResult.RateLimited -> return DoubanGatewayResult.RateLimited
                        is DoubanTransportResult.Blocked -> return DoubanGatewayResult.Blocked
                        DoubanTransportResult.ParseError,
                        is DoubanTransportResult.TransientError,
                        is DoubanTransportResult.SearchSuccess -> return DoubanGatewayResult.TransientFailure
                    }
                }
                DoubanGatewayResult.Success(
                    source = toMetadataSource(subject),
                    doubanId = subject.doubanId,
                    matchLevel = match.matchLevel,
                    cacheMaxAgeSec = match.cacheMaxAgeSec ?: fetchedMaxAge,
                )
            }
            is DoubanMatchResult.Ambiguous -> DoubanGatewayResult.Ambiguous
            is DoubanMatchResult.Failed -> mapTransportFailureToGateway(match.result)
            DoubanMatchResult.NotFound -> DoubanGatewayResult.NotFound
        }
    }

    private fun mapTransportFailureToGateway(result: DoubanTransportResult): DoubanGatewayResult =
        when (result) {
            is DoubanTransportResult.RateLimited -> DoubanGatewayResult.RateLimited
            is DoubanTransportResult.Blocked -> DoubanGatewayResult.Blocked
            is DoubanTransportResult.AuthError -> DoubanGatewayResult.Disabled
            DoubanTransportResult.ParseError,
            DoubanTransportResult.InvalidRequest,
            DoubanTransportResult.NotFound,
            is DoubanTransportResult.TransientError,
            is DoubanTransportResult.SearchSuccess,
            is DoubanTransportResult.SubjectSuccess -> DoubanGatewayResult.TransientFailure
        }

    private fun executeWithCircuit(
        allowProbe: Boolean,
        block: () -> DoubanTransportResult,
    ): DoubanTransportResult {
        val permit = circuitBreaker.tryAcquire(allowProbe)
        if (permit == DoubanCircuitPermit.Rejected) {
            circuitRejected.set(true)
            return rejectionAsTransportResult()
        }
        val acquired = try {
            semaphore.acquire()
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) {
            val result = DoubanTransportResult.TransientError(
                DoubanProxyErrorCode.UPSTREAM_UNAVAILABLE,
            )
            circuitBreaker.record(result, permit)
            return result
        }
        val result = try {
            runCatching { block() }.getOrElse {
                DoubanTransportResult.TransientError(DoubanProxyErrorCode.UPSTREAM_UNAVAILABLE)
            }
        } finally {
            semaphore.release()
        }
        circuitBreaker.record(result, permit)
        return result
    }

    private fun rejectionAsTransportResult(): DoubanTransportResult = when {
        circuitBreaker.isAuthLocked() -> DoubanTransportResult.AuthError()
        circuitBreaker.currentState() == DoubanCircuitState.OPEN_RATE_LIMITED ->
            DoubanTransportResult.RateLimited()
        circuitBreaker.currentState() == DoubanCircuitState.OPEN_BLOCKED ->
            DoubanTransportResult.Blocked()
        else -> DoubanTransportResult.TransientError(
            DoubanProxyErrorCode.UPSTREAM_UNAVAILABLE,
        )
    }

    private fun singleFlight(
        key: String,
        forceRefresh: Boolean = false,
        block: () -> DoubanGatewayResult,
    ): DoubanGatewayResult {
        val effectiveKey = if (forceRefresh) "$key|force" else key
        val future = CompletableFuture<DoubanGatewayResult>()
        val existing = inFlight.putIfAbsent(effectiveKey, future)
        if (existing != null) {
            return try {
                existing.get()
            } catch (_: Exception) {
                DoubanGatewayResult.TransientFailure
            }
        }
        return try {
            val result = block()
            future.complete(result)
            result
        } catch (_: Throwable) {
            future.completeExceptionally(IllegalStateException("douban gateway failure"))
            DoubanGatewayResult.TransientFailure
        } finally {
            inFlight.remove(effectiveKey, future)
        }
    }

    private fun buildQuery(anchor: DoubanMatchAnchor): String? =
        (listOfNotNull(
            anchor.titleZh,
            anchor.zhTitles.firstOrNull(),
            anchor.originalTitle,
        ) + anchor.zhTitles)
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }

    private fun isDoubanEnabled(): Boolean = when (configStore.getDoubanTransportMode()) {
        DoubanTransportMode.OFF -> false
        DoubanTransportMode.DIRECT -> true
        DoubanTransportMode.PROXY -> configStore.getDoubanProxyBaseUrl().isNotEmpty()
    }

    private fun safeTargetId(raw: String): String =
        raw.takeIf { IS_DOUBAN_ID.matches(it) } ?: "invalid"

    private fun emitClientLog(
        path: String,
        target: String,
        result: DoubanGatewayResult,
    ): DoubanGatewayResult {
        val circuitOpen = circuitRejected.get() == true
        circuitRejected.remove()
        val sink = logSink ?: return result
        val outcome = if (circuitOpen) {
            "circuit_open"
        } else {
            when (result) {
                is DoubanGatewayResult.Success -> "ok"
                DoubanGatewayResult.NotFound -> "not_found"
                DoubanGatewayResult.Ambiguous -> "ambiguous"
                DoubanGatewayResult.SubjectRemoved -> "subject_removed"
                DoubanGatewayResult.Blocked -> "blocked"
                DoubanGatewayResult.RateLimited -> "rate_limited"
                DoubanGatewayResult.TransientFailure -> "transient"
                DoubanGatewayResult.Disabled -> "disabled"
            }
        }
        val match = (result as? DoubanGatewayResult.Success)?.matchLevel ?: "none"
        runCatching {
            sink("douban.client path=$path target=$target result=$outcome match=$match")
        }
        return result
    }

    private fun toMetadataSource(subject: DoubanRawSubject): VodMetadataSource = VodMetadataSource(
        titleZh = subject.title.takeIf { it.isNotBlank() },
        originalTitle = subject.originalTitle?.takeIf { it.isNotBlank() },
        posterUrl = null,
        backdropUrl = null,
        releaseDate = subject.releaseDate?.takeIf { it.isNotBlank() }
            ?: subject.year?.toString(),
        region = subject.countries
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("/")
            .takeIf { it.isNotEmpty() },
        castAndCrew = (subject.directors + subject.actors)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct(),
        synopsis = subject.summary?.takeIf { it.isNotBlank() },
        rating = subject.rating,
        titleLogoUrl = null,
        ratingCount = subject.ratingCount,
        doubanId = subject.doubanId,
    )

    companion object {
        const val MAX_CONCURRENT_REQUESTS: Int = 2
        private val IS_DOUBAN_ID = Regex("^\\d{4,12}$")
    }
}
