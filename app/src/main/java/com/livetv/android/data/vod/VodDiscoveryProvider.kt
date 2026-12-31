package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodMetadata
import com.livetv.android.domain.vod.VodMetadataMerger
import com.livetv.android.domain.vod.VodMetadataSource
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** 发现层作品摘要（数据层输出，不绑定底层播放源流地址）。 */
data class VodDiscoveryItem(
    val canonicalId: String,
    val mediaType: String,
    val metadata: VodMetadata,
    val tmdbId: String? = null,
    val doubanId: String? = null,
)

/** 发现层作品详情（含分季列表与归并后的元数据）。 */
data class VodDiscoveryDetail(
    val canonicalId: String,
    val mediaType: String,
    val metadata: VodMetadata,
    val seasons: List<VodSeason> = emptyList(),
    val tmdbId: String? = null,
    val doubanId: String? = null,
    val imdbId: String? = null,
    val verifiedAliases: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
)

sealed interface VodDiscoveryResult<out T> {
    data class Success<T>(
        val data: T,
        val fromCache: Boolean = false,
        val isStale: Boolean = false,
        val refreshFailed: Boolean = false,
    ) : VodDiscoveryResult<T>

    data class Failure(val error: VodSiteError) : VodDiscoveryResult<Nothing>
}

/** 统一元数据发现接口：负责目录、搜索、详情与分季拉取（支持持久化 SWR 与强制刷新），不解析播放流。 */
interface VodDiscoveryProvider {
    fun isConfigured(): Boolean

    fun discover(
        mediaType: String,
        page: Int = 1,
        forceRefresh: Boolean = false,
        onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)? = null,
    ): VodDiscoveryResult<List<VodDiscoveryItem>>

    /** 华语热播剧集：独立缓存键，复用 SWR 与单飞合并。 */
    fun discoverZhHotTv(
        forceRefresh: Boolean = false,
        onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)? = null,
    ): VodDiscoveryResult<List<VodDiscoveryItem>>

    /** TMDB 周趋势：过滤 person 与空标题，独立缓存键，复用 SWR 与单飞合并。 */
    fun discoverTrending(
        forceRefresh: Boolean = false,
        onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)? = null,
    ): VodDiscoveryResult<List<VodDiscoveryItem>>

    fun search(
        query: String,
        page: Int = 1,
        forceRefresh: Boolean = false,
        onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)? = null,
    ): VodDiscoveryResult<List<VodDiscoveryItem>>

    fun loadDetail(
        mediaType: String,
        tmdbId: String,
        forceRefresh: Boolean = false,
        onBackgroundRefresh: ((VodDiscoveryResult<VodDiscoveryDetail>) -> Unit)? = null,
    ): VodDiscoveryResult<VodDiscoveryDetail>

    fun loadSeason(
        tmdbId: String,
        seasonNumber: Int,
        forceRefresh: Boolean = false,
        onBackgroundRefresh: ((VodDiscoveryResult<VodSeason>) -> Unit)? = null,
    ): VodDiscoveryResult<VodSeason>

    /**
     * 只读本地详情缓存窥探：不触发网络，也不启动 SWR 后台刷新。
     *
     * 返回 null 表示没有可解析缓存；命中 fresh / stale 时返回 `fromCache = true`，
     * 并通过 `isStale` 标记新鲜度，供 L2 阶段一立即展示使用。
     */
    fun peekDetailCache(
        mediaType: String,
        tmdbId: String,
    ): VodDiscoveryResult<VodDiscoveryDetail>? = null
}

/**
 * 基于 [PinnedHttp1ControlClient] 的 TMDB 元数据客户端（支持持久化 SWR 与并发刷新合并）。
 *
 * - `Authorization: Bearer` 仅发往经 [VodMetadataConfigStore] 校验的 TMDB API 精确主机；
 * - 响应缓存于 [VodMetadataDiskCache]（`filesDir/vod_metadata/`），绝不落盘 Token 或流地址；
 * - 命中 fresh 直接返回不发网；命中 stale 立即返回旧值并合并同 key 后台静默刷新，失败保留旧值；
 * - `forceRefresh = true` 绕过 fresh 窗口强制拉取，网络失败时仍回退保留本地快照。
 */
class TmdbMetadataClient(
    private val configStore: VodMetadataConfigStore,
    private val diskCache: VodMetadataDiskCache? = null,
    private val httpClient: PinnedHttp1ControlClient = PinnedHttp1ControlClient(),
    private val backgroundExecutor: Executor = DEFAULT_REFRESH_EXECUTOR,
    private val logSink: LogSink = NoOpLogSink,
) : VodDiscoveryProvider {

    private val inFlightLock = Any()
    private val inFlightCallbacks = HashMap<String, MutableList<(ControlHttpResult) -> Unit>>()
    /** 同步 cache-miss 的 single-flight：同一 cacheKey 仅一个领航请求真正发网。 */
    private val syncFlights = HashMap<String, SyncFlight>()
    private val requestIdSeq = AtomicLong(0L)

    private class SyncFlight {
        val latch = CountDownLatch(1)

        @Volatile
        var result: ControlHttpResult? = null

        @Volatile
        var attempts: Int = 0
    }

    private data class FlightOutcome(val result: ControlHttpResult, val attempts: Int)

    private data class NetworkFetchResult(val result: ControlHttpResult, val attempts: Int)

    private enum class TmdbPayloadKind {
        LIST,
        DETAIL,
        SEASON,
    }

    private data class ParsedTmdbPayload<T>(
        val value: T,
        val cacheable: Boolean,
    )

    override fun isConfigured(): Boolean = configStore.isConfigured()

    override fun discover(
        mediaType: String,
        page: Int,
        forceRefresh: Boolean,
        onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
    ): VodDiscoveryResult<List<VodDiscoveryItem>> {
        val safePage = page.coerceAtLeast(1)
        val normalized = mediaType.trim().lowercase()
        val (endpointType, extraQuery) = when (normalized) {
            "movie" -> "movie" to ""
            "tv" -> "tv" to ""
            "anime" -> "tv" to "&with_genres=16"
            // java.net.URI 拒绝未编码的 '|'，必须使用 %7C。
            "variety" -> "tv" to "&with_genres=10764%7C10767"
            else -> return VodDiscoveryResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "mediaType"),
            )
        }
        val cacheKey = "tmdb:discover:$normalized:$safePage"
        return fetchJsonSwr(
            pathAndQuery = "/discover/$endpointType?language=zh-CN&sort_by=popularity.desc&page=$safePage$extraQuery",
            stage = VodRequestStage.CATALOG,
            cacheKey = cacheKey,
            categoryId = normalized,
            page = safePage,
            freshTtlMs = VodMetadataDiskCache.CATALOG_FRESH_TTL_MS,
            forceRefresh = forceRefresh,
            onBackgroundRefresh = onBackgroundRefresh,
            payloadKind = TmdbPayloadKind.LIST,
        ) { json ->
            parseListItems(json.optJSONArray("results"), endpointType)
        }
    }

    override fun discoverZhHotTv(
        forceRefresh: Boolean,
        onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
    ): VodDiscoveryResult<List<VodDiscoveryItem>> = fetchJsonSwr(
        pathAndQuery = "/discover/tv?language=zh-CN&with_original_language=zh&sort_by=popularity.desc&page=1",
        stage = VodRequestStage.CATALOG,
        cacheKey = "tmdb_hot_zh_tv",
        categoryId = "tv",
        page = 1,
        freshTtlMs = VodMetadataDiskCache.CATALOG_FRESH_TTL_MS,
        forceRefresh = forceRefresh,
        onBackgroundRefresh = onBackgroundRefresh,
        payloadKind = TmdbPayloadKind.LIST,
    ) { json ->
        parseListItems(json.optJSONArray("results"), "tv")
    }

    override fun discoverTrending(
        forceRefresh: Boolean,
        onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
    ): VodDiscoveryResult<List<VodDiscoveryItem>> = fetchJsonSwr(
        pathAndQuery = "/trending/all/week?language=zh-CN",
        stage = VodRequestStage.CATALOG,
        cacheKey = "tmdb_hot_trending",
        categoryId = "trending",
        page = 1,
        freshTtlMs = VodMetadataDiskCache.CATALOG_FRESH_TTL_MS,
        forceRefresh = forceRefresh,
        onBackgroundRefresh = onBackgroundRefresh,
        payloadKind = TmdbPayloadKind.LIST,
    ) { json ->
        parseListItems(json.optJSONArray("results"), fallbackMediaType = null)
    }

    override fun search(
        query: String,
        page: Int,
        forceRefresh: Boolean,
        onBackgroundRefresh: ((VodDiscoveryResult<List<VodDiscoveryItem>>) -> Unit)?,
    ): VodDiscoveryResult<List<VodDiscoveryItem>> {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) return VodDiscoveryResult.Success(emptyList())
        val safePage = page.coerceAtLeast(1)
        val encoded = URLEncoder.encode(cleaned, Charsets.UTF_8.name())
        val cacheKey = "tmdb:search:$cleaned:$safePage"
        return fetchJsonSwr(
            pathAndQuery = "/search/multi?language=zh-CN&query=$encoded&page=$safePage",
            stage = VodRequestStage.CATALOG,
            cacheKey = cacheKey,
            categoryId = "search",
            page = safePage,
            freshTtlMs = VodMetadataDiskCache.CATALOG_FRESH_TTL_MS,
            forceRefresh = forceRefresh,
            onBackgroundRefresh = onBackgroundRefresh,
            payloadKind = TmdbPayloadKind.LIST,
        ) { json ->
            parseListItems(json.optJSONArray("results"), fallbackMediaType = null)
        }
    }

    override fun loadDetail(
        mediaType: String,
        tmdbId: String,
        forceRefresh: Boolean,
        onBackgroundRefresh: ((VodDiscoveryResult<VodDiscoveryDetail>) -> Unit)?,
    ): VodDiscoveryResult<VodDiscoveryDetail> {
        val type = normalizeMediaType(mediaType) ?: return VodDiscoveryResult.Failure(
            VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "mediaType"),
        )
        val id = normalizeNumericTmdbId(tmdbId) ?: return VodDiscoveryResult.Failure(
            VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "tmdbId"),
        )
        val cacheKey = "tmdb:detail:v2:$type:$id"
        return fetchJsonSwr(
            pathAndQuery = "/$type/$id?language=zh-CN&append_to_response=external_ids,credits,images,alternative_titles,translations&include_image_language=zh,null",
            stage = VodRequestStage.DETAIL,
            cacheKey = cacheKey,
            categoryId = type,
            page = 1,
            freshTtlMs = VodMetadataDiskCache.DETAIL_FRESH_TTL_MS,
            forceRefresh = forceRefresh,
            onBackgroundRefresh = onBackgroundRefresh,
            payloadKind = TmdbPayloadKind.DETAIL,
        ) { json ->
            parseDetail(json, type, id)
        }
    }

    override fun loadSeason(
        tmdbId: String,
        seasonNumber: Int,
        forceRefresh: Boolean,
        onBackgroundRefresh: ((VodDiscoveryResult<VodSeason>) -> Unit)?,
    ): VodDiscoveryResult<VodSeason> {
        val id = normalizeNumericTmdbId(tmdbId)
        if (id == null || seasonNumber < 0) {
            return VodDiscoveryResult.Failure(VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "season"))
        }
        val cacheKey = "tmdb:season:$id:$seasonNumber"
        return fetchJsonSwr(
            pathAndQuery = "/tv/$id/season/$seasonNumber?language=zh-CN",
            stage = VodRequestStage.DETAIL,
            cacheKey = cacheKey,
            categoryId = "tv",
            page = seasonNumber,
            freshTtlMs = VodMetadataDiskCache.DETAIL_FRESH_TTL_MS,
            forceRefresh = forceRefresh,
            onBackgroundRefresh = onBackgroundRefresh,
            payloadKind = TmdbPayloadKind.SEASON,
        ) { json ->
            parseSeason(json, id, seasonNumber)
        }
    }

    override fun peekDetailCache(
        mediaType: String,
        tmdbId: String,
    ): VodDiscoveryResult<VodDiscoveryDetail>? {
        val type = normalizeMediaType(mediaType) ?: return null
        val id = normalizeNumericTmdbId(tmdbId) ?: return null
        val cache = diskCache ?: return null
        val cacheKey = "tmdb:detail:v2:$type:$id"
        val entry = cache.getEntry(
            cacheKey,
            freshTtlMs = VodMetadataDiskCache.DETAIL_FRESH_TTL_MS,
        ) ?: return null
        val parsed = parseTmdbPayload(
            payloadKind = TmdbPayloadKind.DETAIL,
            parser = { json -> parseDetail(json, type, id) },
            body = entry.payload,
        )?.takeIf { it.cacheable }?.value
        if (parsed == null) {
            cache.remove(cacheKey)
            return null
        }
        return VodDiscoveryResult.Success(
            data = parsed,
            fromCache = true,
            isStale = entry.freshness == VodMetadataCacheFreshness.STALE,
        )
    }

    private fun <T> fetchJsonSwr(
        pathAndQuery: String,
        stage: VodRequestStage,
        cacheKey: String,
        categoryId: String,
        page: Int,
        freshTtlMs: Long,
        forceRefresh: Boolean,
        onBackgroundRefresh: ((VodDiscoveryResult<T>) -> Unit)?,
        payloadKind: TmdbPayloadKind,
        parser: (JSONObject) -> T,
    ): VodDiscoveryResult<T> {
        val startNs = System.nanoTime()
        val requestId = nextRequestId()
        val token = configStore.getTmdbReadAccessToken()
        if (token == null) {
            logRequest(requestId, categoryId, page, "miss", 1, 0, startNs, "failure-no-token")
            return VodDiscoveryResult.Failure(VodSiteError.GeoOrRoleBlocked)
        }

        val cachedEntry = diskCache?.getEntry(cacheKey, freshTtlMs = freshTtlMs)
        val parsedCache: T? = if (cachedEntry != null) {
            val parsed = parseTmdbPayload(payloadKind, parser, cachedEntry.payload)
                ?.takeIf { it.cacheable }
                ?.value
            if (parsed == null) diskCache?.remove(cacheKey)
            parsed
        } else {
            null
        }

        // 1. 非强制刷新且命中 fresh：直接返回，零网络请求。
        if (!forceRefresh && cachedEntry != null && parsedCache != null &&
            cachedEntry.freshness == VodMetadataCacheFreshness.FRESH
        ) {
            logRequest(requestId, categoryId, page, "fresh", 1, 0, startNs, "success-cache-hit")
            return VodDiscoveryResult.Success(parsedCache, fromCache = true, isStale = false)
        }

        // 2. 非强制刷新且命中 stale：立即返回旧值，并在后台执行 single-flight 静默刷新。
        if (!forceRefresh && cachedEntry != null && parsedCache != null &&
            cachedEntry.freshness == VodMetadataCacheFreshness.STALE
        ) {
            triggerBackgroundRefresh(
                cacheKey = cacheKey,
                pathAndQuery = pathAndQuery,
                stage = stage,
                token = token,
                staleFallback = parsedCache,
                parser = parser,
                payloadKind = payloadKind,
                onBackgroundRefresh = onBackgroundRefresh,
                requestId = requestId,
                categoryId = categoryId,
                page = page,
            )
            logRequest(requestId, categoryId, page, "stale", 1, 0, startNs, "success-cache-hit")
            return VodDiscoveryResult.Success(parsedCache, fromCache = true, isStale = true)
        }

        // 3. 无缓存或主动强制刷新：同步请求网络；若网络失败且有旧快照，则保留旧值并标 refreshFailed=true。
        val flight = executeCoalescedNetworkFetch(cacheKey, pathAndQuery, stage, token)
        return when (val networkResult = flight.result) {
            is ControlHttpResult.Failure -> {
                if (parsedCache != null) {
                    logRequest(
                        requestId, categoryId, page, "miss", 1, flight.attempts, startNs,
                        "failure-stale-fallback",
                    )
                    VodDiscoveryResult.Success(
                        data = parsedCache,
                        fromCache = true,
                        isStale = true,
                        refreshFailed = true,
                    )
                } else {
                    logRequest(
                        requestId, categoryId, page, "miss", 1, flight.attempts, startNs, "failure",
                    )
                    VodDiscoveryResult.Failure(networkResult.error)
                }
            }
            is ControlHttpResult.Success -> {
                val body = networkResult.response.body
                val parsedPayload = parseTmdbPayload(payloadKind, parser, body)
                if (parsedPayload == null) {
                    logRequest(
                        requestId, categoryId, page, "miss", 1, flight.attempts, startNs,
                        "failure-parse",
                    )
                    return if (parsedCache != null) {
                        VodDiscoveryResult.Success(
                            data = parsedCache,
                            fromCache = true,
                            isStale = true,
                            refreshFailed = true,
                        )
                    } else {
                        VodDiscoveryResult.Failure(VodSiteError.ContractMismatch(stage, "json"))
                    }
                }
                // 结构合法但列表结果为空（网关降级/空数组）不写入 6 小时长缓存；
                // 结构非法已在上面拒绝。已有旧缓存不主动删除，避免强制刷新失败把有效快照清空。
                if (parsedPayload.cacheable) {
                    diskCache?.put(cacheKey, body)
                }
                logRequest(
                    requestId, categoryId, page, "miss", 1, flight.attempts, startNs, "success",
                )
                VodDiscoveryResult.Success(parsedPayload.value, fromCache = false, isStale = false)
            }
        }
    }

    /** 业务级响应准入：拒绝 TMDB 错误信封、缺失分页/标识/结果数组的降级响应。 */
    private fun isValidTmdbPayload(payloadKind: TmdbPayloadKind, json: JSONObject): Boolean {
        if (json.has("error") && !json.isNull("error")) return false
        if (json.has("success") && !json.optBoolean("success", true)) return false
        if (json.has("status_code") && json.optInt("status_code", 0) != 0) return false
        if (optCleanString(json, "status_message") != null) return false
        return when (payloadKind) {
            TmdbPayloadKind.LIST -> {
                json.optJSONArray("results") != null &&
                    json.has("page") &&
                    json.optInt("page", -1) >= 1 &&
                    json.has("total_results") &&
                    json.optInt("total_results", -1) >= 0
            }

            TmdbPayloadKind.DETAIL -> {
                json.optInt("id", -1) > 0 &&
                    (optCleanString(json, "title") != null || optCleanString(json, "name") != null)
            }

            TmdbPayloadKind.SEASON -> json.optJSONArray("episodes") != null
        }
    }

    private fun <T> parseTmdbPayload(
        payloadKind: TmdbPayloadKind,
        parser: (JSONObject) -> T,
        body: String,
    ): ParsedTmdbPayload<T>? {
        val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (!isValidTmdbPayload(payloadKind, json)) return null
        val parsed = runCatching { parser(json) }.getOrNull() ?: return null
        val emptyList = payloadKind == TmdbPayloadKind.LIST &&
            (json.optJSONArray("results")?.length() ?: 0) == 0
        // 分季正常但 episodes 为空可能是上游降级/未播占位，同样不写入 7 天详情长缓存。
        val emptySeason = payloadKind == TmdbPayloadKind.SEASON &&
            (json.optJSONArray("episodes")?.length() ?: 0) == 0
        val cacheable = !emptyList && !emptySeason
        return ParsedTmdbPayload(parsed, cacheable)
    }

    private fun nextRequestId(): String = "vod-${requestIdSeq.incrementAndGet()}"

    /**
     * 脱敏请求级日志：只允许固定枚举字段，绝不记录域名、路径、token/Authorization 或请求头。
     */
    private fun logRequest(
        requestId: String,
        categoryId: String,
        page: Int,
        cachePath: String,
        logicalLoads: Int,
        attemptCount: Int,
        startNs: Long,
        result: String,
    ) {
        val durationMs = (System.nanoTime() - startNs) / 1_000_000L
        val safeCategory = when (categoryId) {
            "movie", "tv", "anime", "variety", "search" -> categoryId
            else -> "other"
        }
        logSink.i(LogTag.VOD) {
            "vod.request requestId=$requestId categoryId=$safeCategory page=$page " +
                "cachePath=$cachePath logicalLoads=$logicalLoads attemptCount=$attemptCount " +
                "durationMs=$durationMs result=$result"
        }
    }

    /**
     * 同步 cache-miss single-flight：同一 cacheKey 并发调用只有一个领航者真正发网，
     * 其余调用等待并复用同一结果，因此网络尝试次数不随并发入口数放大。
     */
    private fun executeCoalescedNetworkFetch(
        cacheKey: String,
        pathAndQuery: String,
        stage: VodRequestStage,
        token: String,
    ): FlightOutcome {
        val flight: SyncFlight
        val isLeader: Boolean
        synchronized(inFlightLock) {
            val existing = syncFlights[cacheKey]
            if (existing != null) {
                flight = existing
                isLeader = false
            } else {
                val created = SyncFlight()
                syncFlights[cacheKey] = created
                flight = created
                isLeader = true
            }
        }
        if (!isLeader) {
            flight.latch.await()
            val shared = flight.result
                ?: ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
            return FlightOutcome(shared, flight.attempts)
        }
        try {
            val fetched = executeNetworkFetch(pathAndQuery, stage, token)
            flight.result = fetched.result
            flight.attempts = fetched.attempts
            return FlightOutcome(fetched.result, fetched.attempts)
        } catch (t: Throwable) {
            flight.result = ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
            throw t
        } finally {
            synchronized(inFlightLock) {
                if (syncFlights[cacheKey] === flight) syncFlights.remove(cacheKey)
            }
            flight.latch.countDown()
        }
    }

    /** Single-flight 后台刷新：同一 cacheKey 并发触发时仅发一次网络请求，结果扇出给所有等待方。 */
    private fun <T> triggerBackgroundRefresh(
        cacheKey: String,
        pathAndQuery: String,
        stage: VodRequestStage,
        token: String,
        staleFallback: T,
        parser: (JSONObject) -> T,
        payloadKind: TmdbPayloadKind,
        onBackgroundRefresh: ((VodDiscoveryResult<T>) -> Unit)?,
        requestId: String,
        categoryId: String,
        page: Int,
    ) {
        val waiter: (ControlHttpResult) -> Unit = { httpResult ->
            if (onBackgroundRefresh != null) {
                val mapped: VodDiscoveryResult<T> = when (httpResult) {
                    is ControlHttpResult.Failure -> VodDiscoveryResult.Success(
                        data = staleFallback,
                        fromCache = true,
                        isStale = true,
                        refreshFailed = true,
                    )
                    is ControlHttpResult.Success -> {
                        val parsed = parseTmdbPayload(
                            payloadKind = payloadKind,
                            parser = parser,
                            body = httpResult.response.body,
                        )?.takeIf { it.cacheable }?.value
                        if (parsed != null) {
                            VodDiscoveryResult.Success(parsed, fromCache = false, isStale = false)
                        } else {
                            VodDiscoveryResult.Success(
                                data = staleFallback,
                                fromCache = true,
                                isStale = true,
                                refreshFailed = true,
                            )
                        }
                    }
                }
                onBackgroundRefresh.invoke(mapped)
            }
        }

        val shouldLaunch: Boolean
        synchronized(inFlightLock) {
            val existing = inFlightCallbacks[cacheKey]
            if (existing != null) {
                existing += waiter
                shouldLaunch = false
            } else {
                inFlightCallbacks[cacheKey] = mutableListOf(waiter)
                shouldLaunch = true
            }
        }
        if (!shouldLaunch) return

        backgroundExecutor.execute {
            val bgStartNs = System.nanoTime()
            val bgRequestId = "$requestId-bg"
            val flight = executeCoalescedNetworkFetch(cacheKey, pathAndQuery, stage, token)
            val httpResult = flight.result
            if (httpResult is ControlHttpResult.Success) {
                val parsedRefresh = parseTmdbPayload(
                    payloadKind = payloadKind,
                    parser = parser,
                    body = httpResult.response.body,
                )
                // 后台 SWR 只有业务结构与空结果校验都通过才覆盖旧缓存；
                // 空列表/错误 JSON 绝不允许覆盖已有非空有效缓存。
                if (parsedRefresh != null && parsedRefresh.cacheable) {
                    diskCache?.put(cacheKey, httpResult.response.body)
                }
            }
            logRequest(
                bgRequestId, categoryId, page, "stale", 1, flight.attempts, bgStartNs,
                if (httpResult is ControlHttpResult.Success) "success-refresh" else "failure-refresh",
            )
            val waiters = synchronized(inFlightLock) {
                inFlightCallbacks.remove(cacheKey).orEmpty()
            }
            waiters.forEach { waiter ->
                try {
                    waiter.invoke(httpResult)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logSink.w(LogTag.VOD, e) { "background refresh waiter failed" }
                }
            }
        }
    }

    private fun executeNetworkFetch(
        pathAndQuery: String,
        stage: VodRequestStage,
        token: String,
    ): NetworkFetchResult {
        var attempts = 0
        val baseUrl = configStore.effectiveApiBaseUrl()
        val host = runCatching { URI(baseUrl).host }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return NetworkFetchResult(
                ControlHttpResult.Failure(VodSiteError.TlsOrSafetyReject("invalid api base host")),
                attempts,
            )
        val endpoint = VodSiteEndpointConfig(
            baseUrl = baseUrl,
            categoryPaths = emptyMap(),
            exactSiteHeaderHosts = setOf(host),
        )
        val policy = VodRequestPolicy(
            stage = stage,
            method = VodHttpMethod.GET,
            siteHeaders = linkedMapOf(
                "Authorization" to "Bearer $token",
                "Accept" to "application/json",
                "Accept-Encoding" to "gzip",
            ),
            followRedirects = false,
            timeoutMs = TMDB_REQUEST_TIMEOUT_MS,
        )
        val url = "$baseUrl$pathAndQuery"
        attempts += 1
        var result = httpClient.execute(url, policy, endpoint)
        if (result is ControlHttpResult.Failure &&
            (result.error is VodSiteError.Timeout || result.error == VodSiteError.NetworkUnavailable)
        ) {
            attempts += 1
            result = httpClient.execute(url, policy, endpoint)
        }
        return NetworkFetchResult(result, attempts)
    }

    private fun parseListItems(array: JSONArray?, fallbackMediaType: String?): List<VodDiscoveryItem> {
        if (array == null) return emptyList()
        val imageBase = configStore.effectiveImageBaseUrl()
        val out = ArrayList<VodDiscoveryItem>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val type = fallbackMediaType ?: normalizeMediaType(obj.optString("media_type")) ?: continue
            val id = obj.optInt("id", -1).takeIf { it > 0 }?.toString() ?: continue
            val tmdbSource = toMetadataSource(obj, type, imageBase)
            val merged = VodMetadataMerger.merge(tmdbSource, null) ?: continue
            out += VodDiscoveryItem(
                canonicalId = "tmdb:$type:$id",
                mediaType = type,
                metadata = merged,
                tmdbId = id,
            )
        }
        return out
    }

    private fun parseDetail(obj: JSONObject, mediaType: String, tmdbId: String): VodDiscoveryDetail {
        val imageBase = configStore.effectiveImageBaseUrl()
        val tmdbSource = toMetadataSource(obj, mediaType, imageBase)
        val merged = VodMetadataMerger.merge(tmdbSource, null)
            ?: throw IllegalArgumentException("missing title in tmdb detail")
        val seasons = mutableListOf<VodSeason>()
        val seasonsArr = obj.optJSONArray("seasons")
        if (seasonsArr != null) {
            for (i in 0 until seasonsArr.length()) {
                val s = seasonsArr.optJSONObject(i) ?: continue
                val num = s.optInt("season_number", -1)
                if (num < 0) continue
                val name = optCleanString(s, "name") ?: "第 $num 季"
                val poster = optCleanString(s, "poster_path")
                    ?.takeIf { it.startsWith("/") }
                    ?.let { "$imageBase/w500$it" }
                    .orEmpty()
                val airYear = parseAirYear(optCleanString(s, "air_date"))
                seasons += VodSeason(
                    seasonNumber = num,
                    title = name,
                    posterUrl = poster,
                    isSpecial = num == 0,
                    airYear = airYear,
                )
            }
        }
        val imdbId = obj.optJSONObject("external_ids")
            ?.let { optCleanString(it, "imdb_id") }
        val verifiedAliases = extractVerifiedChineseAliases(obj, mediaType, merged.titleZh)
        val directors = extractDirectors(obj)
        return VodDiscoveryDetail(
            canonicalId = "tmdb:$mediaType:$tmdbId",
            mediaType = mediaType,
            metadata = merged,
            seasons = seasons,
            tmdbId = tmdbId,
            imdbId = imdbId,
            verifiedAliases = verifiedAliases,
            directors = directors,
        )
    }

    internal fun extractDirectors(obj: JSONObject): List<String> {
        val result = LinkedHashSet<String>()
        val crewArr = obj.optJSONObject("credits")?.optJSONArray("crew")
        if (crewArr != null) {
            for (i in 0 until crewArr.length()) {
                val crew = crewArr.optJSONObject(i) ?: continue
                val job = optCleanString(crew, "job")?.lowercase(java.util.Locale.US)
                if (job != "director") continue
                val name = optCleanString(crew, "name") ?: continue
                result += name
            }
        }
        val createdBy = obj.optJSONArray("created_by")
        if (createdBy != null) {
            for (i in 0 until createdBy.length()) {
                val item = createdBy.optJSONObject(i) ?: continue
                val name = optCleanString(item, "name") ?: continue
                result += name
            }
        }
        return result.toList()
    }

    internal fun extractVerifiedChineseAliases(
        obj: JSONObject,
        mediaType: String,
        mainTitle: String,
    ): List<String> {
        val mainTrimmed = mainTitle.trim()
        val result = LinkedHashSet<String>()
        val cjkRegions = setOf("CN", "HK", "TW", "SG")

        val altObj = obj.optJSONObject("alternative_titles")
        val altArr = if (mediaType == "tv") altObj?.optJSONArray("results") else altObj?.optJSONArray("titles")
        if (altArr != null) {
            for (i in 0 until altArr.length()) {
                val item = altArr.optJSONObject(i) ?: continue
                val region = optCleanString(item, "iso_3166_1")?.uppercase(java.util.Locale.US)
                if (region !in cjkRegions) continue
                val alias = optCleanString(item, "title") ?: continue
                if (alias != mainTrimmed) result += alias
            }
        }

        val transArr = obj.optJSONObject("translations")?.optJSONArray("translations")
        if (transArr != null) {
            for (i in 0 until transArr.length()) {
                val item = transArr.optJSONObject(i) ?: continue
                val lang = optCleanString(item, "iso_639_1")?.lowercase(java.util.Locale.US)
                val region = optCleanString(item, "iso_3166_1")?.uppercase(java.util.Locale.US)
                if (lang != "zh" && region !in cjkRegions) continue
                val dataObj = item.optJSONObject("data") ?: continue
                val alias = if (mediaType == "tv") {
                    optCleanString(dataObj, "name")
                } else {
                    optCleanString(dataObj, "title")
                } ?: continue
                if (alias != mainTrimmed) result += alias
            }
        }
        return result.toList()
    }

    private fun parseSeason(obj: JSONObject, tmdbId: String, seasonNumber: Int): VodSeason {
        val imageBase = configStore.effectiveImageBaseUrl()
        val title = optCleanString(obj, "name") ?: "第 $seasonNumber 季"
        val poster = optCleanString(obj, "poster_path")
            ?.takeIf { it.startsWith("/") }
            ?.let { "$imageBase/w500$it" }
            .orEmpty()
        val epArray = obj.optJSONArray("episodes")
        val episodes = ArrayList<VodEpisode>(epArray?.length() ?: 0)
        if (epArray != null) {
            for (i in 0 until epArray.length()) {
                val ep = epArray.optJSONObject(i) ?: continue
                val epNum = ep.optInt("episode_number", -1)
                if (epNum < 1) continue
                val epName = optCleanString(ep, "name") ?: "第 $epNum 集"
                episodes += VodEpisode(
                    title = epName,
                    ref = VodEpisodeRef(
                        siteKey = "tmdb",
                        workId = tmdbId,
                        sourceId = "s$seasonNumber",
                        episodeId = "s${seasonNumber}e$epNum",
                        playPageUrl = null,
                        providerId = "tmdb",
                    ),
                )
            }
        }
        val airYear = parseAirYear(optCleanString(obj, "air_date"))
        return VodSeason(
            seasonNumber = seasonNumber,
            title = title,
            posterUrl = poster,
            isSpecial = seasonNumber == 0,
            episodes = episodes,
            airYear = airYear,
        )
    }

    internal fun parseAirYear(airDate: String?): Int? {
        val raw = airDate?.trim().orEmpty()
        if (raw.length < 4) return null
        val prefix = raw.substring(0, 4)
        if (!prefix.all { it.isDigit() }) return null
        val year = prefix.toIntOrNull() ?: return null
        return year.takeIf { it in 1900..2100 }
    }

    private fun toMetadataSource(obj: JSONObject, mediaType: String, imageBase: String): VodMetadataSource {
        val title = if (mediaType == "tv") optCleanString(obj, "name") else optCleanString(obj, "title")
        val originalTitle = if (mediaType == "tv") optCleanString(obj, "original_name") else optCleanString(obj, "original_title")
        val releaseDate = if (mediaType == "tv") optCleanString(obj, "first_air_date") else optCleanString(obj, "release_date")
        val posterPath = optCleanString(obj, "poster_path")?.takeIf { it.startsWith("/") }
        val backdropPath = optCleanString(obj, "backdrop_path")?.takeIf { it.startsWith("/") }
        val regions = obj.optJSONArray("origin_country")
        val region = if (regions != null && regions.length() > 0) {
            regions.optString(0).trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        } else {
            null
        }
        val cast = buildList {
            val castArr = obj.optJSONObject("credits")?.optJSONArray("cast")
            if (castArr != null) {
                for (i in 0 until minOf(castArr.length(), 10)) {
                    val name = castArr.optJSONObject(i)?.let { optCleanString(it, "name") }
                    if (!name.isNullOrEmpty()) add(name)
                }
            }
        }
        val vote = obj.optDouble("vote_average", 0.0).takeIf { !it.isNaN() && it > 0.0 }
        val logos = buildList {
            val logoArr = obj.optJSONObject("images")?.optJSONArray("logos")
            if (logoArr != null) {
                for (i in 0 until logoArr.length()) {
                    val logo = logoArr.optJSONObject(i) ?: continue
                    val path = optCleanString(logo, "file_path") ?: continue
                    add(
                        com.livetv.android.domain.vod.TmdbLogoCandidate(
                            filePath = path,
                            iso6391 = optCleanString(logo, "iso_639_1"),
                            aspectRatio = logo.optDouble("aspect_ratio", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                            voteAverage = logo.optDouble("vote_average", 0.0).takeIf { !it.isNaN() } ?: 0.0,
                            voteCount = logo.optInt("vote_count", 0),
                        ),
                    )
                }
            }
        }
        val titleLogoUrl = com.livetv.android.domain.vod.TmdbLogoSelector.selectChineseLogoUrl(logos, imageBase)
        return VodMetadataSource(
            titleZh = title,
            originalTitle = originalTitle,
            posterUrl = posterPath?.let { "$imageBase/w342$it" },
            backdropUrl = backdropPath?.let { "$imageBase/w1280$it" },
            releaseDate = releaseDate,
            region = region,
            castAndCrew = cast,
            synopsis = optCleanString(obj, "overview"),
            rating = vote,
            titleLogoUrl = titleLogoUrl,
        )
    }

    private fun optCleanString(obj: JSONObject, key: String): String? {
        if (obj.isNull(key)) return null
        return obj.optString(key, "").trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun normalizeNumericTmdbId(raw: String?): String? {
        val candidate = raw?.trim()?.substringAfterLast(':')?.trim().orEmpty()
        return candidate.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun normalizeMediaType(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "movie" -> "movie"
        "tv" -> "tv"
        else -> null
    }

    companion object {
        private const val TMDB_REQUEST_TIMEOUT_MS = 15_000
        private val DEFAULT_REFRESH_EXECUTOR: Executor = Executors.newFixedThreadPool(2)
    }
}
