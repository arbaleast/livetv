package com.livetv.android.data.vod

import com.livetv.android.domain.vod.DetailSourceSlots
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodMetadata
import com.livetv.android.domain.vod.VodMetadataMerger
import com.livetv.android.domain.vod.VodMetadataSource
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * L2 作品详情元数据协调层（纯 JVM，Phase 2 双槽位编排，真实豆瓣网络默认关闭）。
 *
 * - 阶段一：立即产出 seed、TMDB 本地缓存与 P0 命中时的豆瓣详情缓存合并快照；
 * - 热路径：P0 命中时 TMDB 与豆瓣详情并行发出，任一先返回即可增量渲染；
 * - 冷路径：无 P0 且未命中负缓存时，先取 TMDB 锚点，再触发豆瓣网关匹配；
 * - 每次槽位变更均通过 [VodMetadataMerger.merge] 全量重算，双源评分独立保留；
 * - 所有事件携带 workId、detailGeneration 与 requestId，UI 侧继续按世代门禁过滤；
 * - 同键网络请求通过 [ConcurrentHashMap] + [Deferred] 合并，取消收集不中止共享飞行。
 */
class VodMetadataCoordinator(
    private val discoveryProvider: VodDiscoveryProvider,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val linkIndex: DoubanLinkIndex? = null,
    private val doubanGateway: DoubanMetadataGateway = NoOpDoubanMetadataGateway,
    private val diskCache: VodMetadataDiskCache? = null,
    private val matcherVersion: Int = DoubanLinkIndex.CURRENT_MATCHER_VERSION,
    private val offlineIdMap: DoubanOfflineIdMap? = null,
) {

    data class Request(
        val siteKey: String,
        val workId: String,
        val mediaType: String,
        val generation: Long,
        val seed: VodWorkSummary,
        val memoryDetail: VodWorkDetail? = null,
        val forceRefresh: Boolean = false,
    )

    sealed interface Event {
        val workId: String
        val generation: Long
        val requestId: Long
        val networkAttempted: Boolean

        data class Snapshot(
            override val workId: String,
            override val generation: Long,
            override val requestId: Long,
            val summary: VodWorkSummary,
            val detail: VodWorkDetail?,
            val refreshing: Boolean,
            val fromCache: Boolean,
            val isStale: Boolean,
            override val networkAttempted: Boolean,
        ) : Event

        data class Failure(
            override val workId: String,
            override val generation: Long,
            override val requestId: Long,
            val error: VodLoadError,
            val hasContent: Boolean,
            override val networkAttempted: Boolean = true,
        ) : Event
    }

    private class RunState(
        val request: Request,
        val requestId: Long,
        val workKey: String,
        var slots: DetailSourceSlots,
        val memoryDetail: VodWorkDetail?,
        val seed: VodWorkSummary,
    ) {
        var tmdbDetail: VodDiscoveryDetail? = null
        var tmdbFresh: Boolean = false
        var tmdbStale: Boolean = false
        var tmdbFromCache: Boolean = false
        var doubanStale: Boolean = false
        var doubanFromCache: Boolean = false

        fun hasContent(): Boolean =
            tmdbDetail != null ||
                memoryDetail != null ||
                slots.tmdb != null ||
                slots.douban != null ||
                seed.title.isNotBlank() ||
                seed.posterUrl.isNotBlank()
    }

    private sealed interface ConcurrentResult {
        data class Tmdb(val result: VodDiscoveryResult<VodDiscoveryDetail>) : ConcurrentResult
        data class Douban(val result: DoubanGatewayResult) : ConcurrentResult
    }

    private data class DoubanCacheHit(
        val source: VodMetadataSource,
        val stale: Boolean,
    )

    private val flightScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val tmdbFlights = ConcurrentHashMap<String, Deferred<VodDiscoveryResult<VodDiscoveryDetail>>>()
    private val doubanFlights = ConcurrentHashMap<String, Deferred<DoubanGatewayResult>>()
    private val requestSeq = AtomicLong(0L)

    fun observe(request: Request): Flow<Event> = flow {
        val requestId = requestSeq.incrementAndGet()
        val workKey = workKeyOf(request.mediaType, request.workId)
        val memoryDetail = request.memoryDetail
        val doubanGatewayEnabled = doubanGateway !is NoOpDoubanMetadataGateway
        val run = RunState(
            request = request,
            requestId = requestId,
            workKey = workKey,
            slots = DetailSourceSlots(
                workId = request.workId,
                seed = request.seed,
                tmdb = memoryDetail?.toMetadataSource(),
                douban = null,
            ),
            memoryDetail = memoryDetail,
            seed = request.seed,
        )
        if (memoryDetail != null) {
            run.tmdbFromCache = true
        }

        val initialLink = withContext(ioDispatcher) {
            linkIndex?.lookup(workKey, tmdbFingerprint = null, matcherVersion = matcherVersion)
        }
        var initialDoubanId: String? = null
        if (initialLink != null && initialLink.isP0() && !initialLink.doubanId.isNullOrBlank()) {
            initialDoubanId = initialLink.doubanId
            readDoubanCache(initialDoubanId)?.let { hit ->
                run.slots = run.slots.copy(douban = hit.source)
                run.doubanStale = hit.stale
                run.doubanFromCache = true
            }
        }

        val peeked = withContext(ioDispatcher) {
            discoveryProvider.peekDetailCache(request.mediaType, request.workId)
        }
        if (peeked is VodDiscoveryResult.Success) {
            run.tmdbDetail = peeked.data
            run.tmdbFresh = !peeked.isStale
            run.tmdbStale = peeked.isStale
            run.tmdbFromCache = true
            run.slots = run.slots.copy(tmdb = peeked.data.toMetadataSource())
        }

        val initialFingerprint = fingerprintOf(run.tmdbDetail) ?: fingerprintOf(run.slots.tmdb, null)
        val validatedLink = withContext(ioDispatcher) {
            when {
                linkIndex == null -> null
                run.tmdbDetail != null -> linkIndex.lookup(workKey, initialFingerprint, matcherVersion)
                run.slots.tmdb != null -> linkIndex.lookup(workKey, initialFingerprint, matcherVersion)
                else -> linkIndex.lookup(workKey, null, matcherVersion)
            }
        }
        if (initialDoubanId != null && run.slots.tmdb != null &&
            (validatedLink == null || validatedLink.doubanId != initialDoubanId)
        ) {
            run.slots = run.slots.copy(douban = null)
            run.doubanStale = false
            run.doubanFromCache = false
        }
        val p0Entry = validatedLink?.takeIf { it.isP0() && !it.doubanId.isNullOrBlank() }
        if (p0Entry != null && p0Entry.doubanId != initialDoubanId) {
            readDoubanCache(p0Entry.doubanId!!)?.let { hit ->
                run.slots = run.slots.copy(douban = hit.source)
                run.doubanStale = hit.stale
                run.doubanFromCache = true
            } ?: run {
                run.slots = run.slots.copy(douban = null)
                run.doubanStale = false
                run.doubanFromCache = false
            }
        }
        val negativeEntry = validatedLink?.takeIf { it.isNegative() }
        // P0.5 离线静态映射：仅在没有有效 P0 且没有有效负缓存时启用。
        val offlineMediaType = offlineMediaTypeOf(request.mediaType)
        val offlineTmdbId = offlineTmdbIdOf(request.workId)
        val offlineDoubanId = if (
            p0Entry == null &&
            negativeEntry == null &&
            doubanGatewayEnabled &&
            offlineIdMap != null &&
            offlineMediaType != null &&
            offlineTmdbId != null
        ) {
            withContext(ioDispatcher) {
                offlineIdMap.lookup(offlineMediaType, offlineTmdbId)
            }
        } else {
            null
        }
        if (offlineDoubanId != null) {
            readDoubanCache(offlineDoubanId)?.let { hit ->
                run.slots = run.slots.copy(douban = hit.source)
                run.doubanStale = hit.stale
                run.doubanFromCache = true
            }
        }
        val offlineHotPath = p0Entry == null && negativeEntry == null && offlineDoubanId != null
        val linkStale = p0Entry != null && linkIndex?.isFresh(p0Entry) == false
        val needsTmdbRefresh = !run.tmdbFresh || request.forceRefresh
        val needsDoubanRefresh = p0Entry != null && doubanGatewayEnabled &&
            (run.slots.douban == null || run.doubanStale || request.forceRefresh || linkStale)
        val needsOfflineDoubanRefresh = offlineHotPath && doubanGatewayEnabled &&
            (run.slots.douban == null || run.doubanStale || request.forceRefresh)
        val hotPath = p0Entry != null
        val coldMatchNeeded = !hotPath && !offlineHotPath && negativeEntry == null && doubanGatewayEnabled
        val initialRefreshing = when {
            hotPath -> needsTmdbRefresh || needsDoubanRefresh
            offlineHotPath -> needsTmdbRefresh || needsOfflineDoubanRefresh
            negativeEntry != null -> needsTmdbRefresh
            else -> needsTmdbRefresh || coldMatchNeeded
        }

        if (!initialRefreshing && offlineHotPath && linkIndex != null &&
            offlineDoubanId != null && run.slots.douban != null
        ) {
            // P0.5 两源都命中本地 FRESH 缓存时仍要完成离线映射晋升。
            startOfflinePromotion(
                run = run,
                doubanId = offlineDoubanId,
                tmdbDeferred = null,
                initialFingerprint = initialFingerprint,
                fetchDeferred = null,
            )
        }

        emitSnapshot(
            run = run,
            refreshing = initialRefreshing,
            fromCache = run.tmdbFromCache || run.doubanFromCache,
            isStale = run.tmdbStale || run.doubanStale,
            networkAttempted = false,
        )
        if (!initialRefreshing) return@flow

        if (hotPath) {
            startHotPath(
                collector = this,
                run = run,
                p0Entry = p0Entry!!,
                doubanGatewayEnabled = doubanGatewayEnabled,
                needsTmdbRefresh = needsTmdbRefresh,
                needsDoubanRefresh = needsDoubanRefresh,
            )
            return@flow
        }

        if (offlineHotPath) {
            startOfflineHotPath(
                collector = this,
                run = run,
                offlineDoubanId = offlineDoubanId!!,
                doubanGatewayEnabled = doubanGatewayEnabled,
                needsTmdbRefresh = needsTmdbRefresh,
                needsOfflineDoubanRefresh = needsOfflineDoubanRefresh,
            )
            return@flow
        }

        if (negativeEntry != null) {
            val result = loadDetailDeferred(
                mediaType = request.mediaType,
                tmdbId = request.workId,
                forceRefresh = request.forceRefresh || run.tmdbStale,
            ).await()
            applySingleTmdbResult(run, result, settlingRefreshing = false)
            return@flow
        }

        runColdPath(
            collector = this,
            run = run,
            doubanGatewayEnabled = doubanGatewayEnabled,
            needsTmdbRefresh = needsTmdbRefresh,
        )
    }

    private suspend fun startHotPath(
        collector: FlowCollector<Event>,
        run: RunState,
        p0Entry: DoubanLinkEntry,
        doubanGatewayEnabled: Boolean,
        needsTmdbRefresh: Boolean,
        needsDoubanRefresh: Boolean,
    ) {
        val request = run.request
        val doubanId = p0Entry.doubanId
        val tmdbDeferred = if (needsTmdbRefresh) {
            loadDetailDeferred(
                mediaType = request.mediaType,
                tmdbId = request.workId,
                forceRefresh = request.forceRefresh || run.tmdbStale,
            )
        } else {
            null
        }
        val initialAnchor = buildAnchor(run)
        val doubanDeferred = if (needsDoubanRefresh && doubanGatewayEnabled && !doubanId.isNullOrBlank()) {
            doubanFetchDeferred(
                key = "fetch:$doubanId",
                forceRefresh = request.forceRefresh,
                sideEffect = doubanSideEffect(
                    workKey = run.workKey,
                    anchor = initialAnchor,
                    expectedDoubanId = doubanId,
                    fallbackFingerprint = p0Entry.tmdbFingerprint,
                ),
            ) {
                doubanGateway.fetchByDoubanId(
                    doubanId = doubanId,
                    mediaType = DoubanMediaType.fromWire(request.mediaType),
                    forceRefresh = request.forceRefresh,
                )
            }
        } else {
            null
        }
        var tmdbDone = tmdbDeferred == null
        var tmdbFailed = false
        var doubanDone = doubanDeferred == null
        if (tmdbDeferred == null && doubanDeferred == null) {
            collector.emitSnapshot(
                run = run,
                refreshing = false,
                fromCache = run.tmdbFromCache || run.doubanFromCache,
                isStale = run.tmdbStale || run.doubanStale,
                networkAttempted = false,
            )
            return
        }
        val results = Channel<ConcurrentResult>(Channel.UNLIMITED)
        coroutineScope {
            val jobs = ArrayList<Job>()
            if (tmdbDeferred != null) {
                jobs += launch {
                    results.send(ConcurrentResult.Tmdb(tmdbDeferred.await()))
                }
            }
            if (doubanDeferred != null) {
                jobs += launch {
                    results.send(ConcurrentResult.Douban(doubanDeferred.await()))
                }
            }
            repeat(jobs.size) {
                when (val item = results.receive()) {
                    is ConcurrentResult.Tmdb -> {
                        tmdbDone = true
                        val result = item.result
                        when (result) {
                            is VodDiscoveryResult.Success -> {
                                if (result.refreshFailed) {
                                    tmdbFailed = true
                                    collector.emitFailure(run, VodLoadError.UPSTREAM, networkAttempted = true)
                                } else {
                                    tmdbFailed = false
                                    run.tmdbDetail = result.data
                                    run.tmdbFresh = !result.isStale
                                    run.tmdbStale = result.isStale
                                    run.tmdbFromCache = result.fromCache
                                    run.slots = run.slots.copy(tmdb = result.data.toMetadataSource())
                                    collector.emitSnapshot(
                                        run = run,
                                        refreshing = !(tmdbDone && doubanDone),
                                        fromCache = result.fromCache,
                                        isStale = result.isStale,
                                        networkAttempted = !result.fromCache,
                                    )
                                }
                            }
                            is VodDiscoveryResult.Failure -> {
                                tmdbFailed = true
                                collector.emitFailure(
                                    run = run,
                                    error = mapError(result.error),
                                    networkAttempted = true,
                                )
                            }
                        }
                    }
                    is ConcurrentResult.Douban -> {
                        doubanDone = true
                        collector.applyDoubanResult(
                            run = run,
                            result = item.result,
                            refreshingOnSuccess = !(tmdbDone && doubanDone),
                            settleOnTerminal = tmdbDone && !tmdbFailed,
                        )
                    }
                }
            }
            jobs.forEach { it.join() }
            results.close()
        }
    }

    /**
     * P0.5 晋升写入：无论本轮豆瓣是远端 fetch 还是命中本地 FRESH 缓存而跳过 fetch，
     * 只要拿到有效 TMDB 指纹，就把离线映射晋升为 LINKED（P0_5_OFFLINE）。
     * 写入放在共享 flightScope 内，不受 UI 收集器取消影响。
     */
    private fun startOfflinePromotion(
        run: RunState,
        doubanId: String,
        tmdbDeferred: Deferred<VodDiscoveryResult<VodDiscoveryDetail>>?,
        initialFingerprint: String?,
        fetchDeferred: Deferred<DoubanGatewayResult>?,
    ): Job? {
        val index = linkIndex ?: return null
        return flightScope.launch {
            val tmdbResult = tmdbDeferred?.await()
            val fingerprint = (tmdbResult as? VodDiscoveryResult.Success)
                ?.takeIf { !it.refreshFailed }
                ?.data
                ?.let { fingerprintOf(it) }
                ?: initialFingerprint
                ?: return@launch
            val resolvedDoubanId = if (fetchDeferred != null) {
                val doubanResult = fetchDeferred.await()
                if (doubanResult !is DoubanGatewayResult.Success) return@launch
                doubanResult.doubanId
            } else {
                doubanId
            }
            index.recordLinked(
                workKey = run.workKey,
                doubanId = resolvedDoubanId,
                matchLevel = OFFLINE_MATCH_LEVEL,
                tmdbFingerprint = fingerprint,
                matcherVersion = matcherVersion,
            )
        }
    }

    /**
     * P0.5 离线映射热路径：与 P0 一样让 TMDB 与豆瓣详情并行，但豆瓣请求不等待 TMDB 锚点。
     * 成功结果会把离线映射晋升为 `LINKED`（`matchLevel = P0_5_OFFLINE`），指纹取本地已有锚点
     * 或随后到达的 TMDB 详情；404 则只回退一次冷路径进行自愈，不回查离线表。
     */
    private suspend fun startOfflineHotPath(
        collector: FlowCollector<Event>,
        run: RunState,
        offlineDoubanId: String,
        doubanGatewayEnabled: Boolean,
        needsTmdbRefresh: Boolean,
        needsOfflineDoubanRefresh: Boolean,
    ) {
        val request = run.request
        val mediaType = DoubanMediaType.fromWire(request.mediaType)
        val tmdbDeferred = if (needsTmdbRefresh) {
            loadDetailDeferred(
                mediaType = request.mediaType,
                tmdbId = request.workId,
                forceRefresh = request.forceRefresh || run.tmdbStale,
            )
        } else {
            null
        }
        val initialAnchor = buildAnchor(run)
        val initialFingerprint = initialAnchor?.tmdbFingerprint
        val doubanDeferred = if (
            needsOfflineDoubanRefresh && doubanGatewayEnabled && offlineDoubanId.isNotBlank()
        ) {
            doubanFetchDeferred(
                key = "fetch:$offlineDoubanId",
                forceRefresh = request.forceRefresh,
                sideEffect = doubanOfflineCacheSideEffect(),
            ) {
                doubanGateway.fetchByDoubanId(
                    doubanId = offlineDoubanId,
                    mediaType = mediaType,
                    forceRefresh = request.forceRefresh,
                )
            }
        } else {
            null
        }
        // 晋升写入放在共享飞行线程域内：即使 UI 收集器切走，迟到回包仍能独立落盘。
        val localFreshDoubanSkipped = doubanDeferred == null &&
            run.slots.douban != null && !run.doubanStale
        val promotion = if (
            linkIndex != null && (doubanDeferred != null || localFreshDoubanSkipped)
        ) {
            startOfflinePromotion(
                run = run,
                doubanId = offlineDoubanId,
                tmdbDeferred = tmdbDeferred,
                initialFingerprint = initialFingerprint,
                fetchDeferred = doubanDeferred,
            )
        } else {
            null
        }

        var tmdbDone = tmdbDeferred == null
        var tmdbFailed = false
        var doubanDone = doubanDeferred == null
        var offlineFallbackPending = false
        if (tmdbDeferred == null && doubanDeferred == null) {
            collector.emitSnapshot(
                run = run,
                refreshing = false,
                fromCache = run.tmdbFromCache || run.doubanFromCache,
                isStale = run.tmdbStale || run.doubanStale,
                networkAttempted = false,
            )
            return
        }
        val results = Channel<ConcurrentResult>(Channel.UNLIMITED)
        coroutineScope {
            val jobs = ArrayList<Job>()
            if (tmdbDeferred != null) {
                jobs += launch {
                    results.send(ConcurrentResult.Tmdb(tmdbDeferred.await()))
                }
            }
            if (doubanDeferred != null) {
                jobs += launch {
                    results.send(ConcurrentResult.Douban(doubanDeferred.await()))
                }
            }
            repeat(jobs.size) {
                when (val item = results.receive()) {
                    is ConcurrentResult.Tmdb -> {
                        tmdbDone = true
                        when (val result = item.result) {
                            is VodDiscoveryResult.Success -> {
                                if (result.refreshFailed) {
                                    tmdbFailed = true
                                    collector.emitFailure(
                                        run,
                                        VodLoadError.UPSTREAM,
                                        networkAttempted = true,
                                    )
                                } else {
                                    tmdbFailed = false
                                    run.tmdbDetail = result.data
                                    run.tmdbFresh = !result.isStale
                                    run.tmdbStale = result.isStale
                                    run.tmdbFromCache = result.fromCache
                                    run.slots = run.slots.copy(
                                        tmdb = result.data.toMetadataSource(),
                                    )
                                    collector.emitSnapshot(
                                        run = run,
                                        refreshing = !(tmdbDone && doubanDone) ||
                                            offlineFallbackPending,
                                        fromCache = result.fromCache,
                                        isStale = result.isStale,
                                        networkAttempted = !result.fromCache,
                                    )
                                }
                            }
                            is VodDiscoveryResult.Failure -> {
                                tmdbFailed = true
                                collector.emitFailure(
                                    run = run,
                                    error = mapError(result.error),
                                    networkAttempted = true,
                                )
                            }
                        }
                    }
                    is ConcurrentResult.Douban -> {
                        doubanDone = true
                        when (val doubanResult = item.result) {
                            DoubanGatewayResult.SubjectRemoved -> {
                                // 离线映射已失效：留在本分支末端做一次冷路径自愈。
                                run.slots = run.slots.copy(douban = null)
                                run.doubanStale = false
                                run.doubanFromCache = false
                                offlineFallbackPending = true
                            }
                            else -> collector.applyDoubanResult(
                                run = run,
                                result = doubanResult,
                                refreshingOnSuccess = !(tmdbDone && doubanDone) ||
                                    offlineFallbackPending,
                                settleOnTerminal = tmdbDone && !tmdbFailed,
                            )
                        }
                    }
                }
            }
            jobs.forEach { it.join() }
            results.close()
        }
        promotion?.join()
        if (offlineFallbackPending) {
            runOfflineFallbackColdPath(
                collector = collector,
                run = run,
                doubanGatewayEnabled = doubanGatewayEnabled,
                tmdbFailed = tmdbFailed,
            )
        }
    }

    /** 404 自愈：复用本轮 TMDB 详情锚点执行一次 `matchAndFetch`，绝不再查离线映射。 */
    private suspend fun runOfflineFallbackColdPath(
        collector: FlowCollector<Event>,
        run: RunState,
        doubanGatewayEnabled: Boolean,
        tmdbFailed: Boolean,
    ) {
        val anchor = buildAnchor(run)
        if (!doubanGatewayEnabled || anchor == null) {
            if (!tmdbFailed) {
                collector.emitTerminalSettle(run)
            }
            return
        }
        collector.emitSnapshot(
            run = run,
            refreshing = true,
            fromCache = run.tmdbFromCache,
            isStale = run.tmdbStale,
            networkAttempted = true,
        )
        val result = doubanMatchDeferred(
            anchor = anchor,
            forceRefresh = run.request.forceRefresh,
            sideEffect = doubanSideEffect(
                workKey = run.workKey,
                anchor = anchor,
                expectedDoubanId = null,
                fallbackFingerprint = null,
            ),
        ) {
            doubanGateway.matchAndFetch(anchor, forceRefresh = run.request.forceRefresh)
        }.await()
        collector.applyDoubanResult(
            run = run,
            result = result,
            refreshingOnSuccess = false,
            settleOnTerminal = !tmdbFailed,
        )
    }

    private fun doubanOfflineCacheSideEffect(): (DoubanGatewayResult) -> Unit = { result ->
        if (result is DoubanGatewayResult.Success) {
            diskCache?.put(
                cacheKey = doubanCacheKey(result.doubanId),
                payload = encodeDoubanSource(result.source),
                maxAgeSec = result.cacheMaxAgeSec,
            )
        }
    }

    private suspend fun runColdPath(
        collector: FlowCollector<Event>,
        run: RunState,
        doubanGatewayEnabled: Boolean,
        needsTmdbRefresh: Boolean,
    ) {
        var tmdbFailed = false
        if (needsTmdbRefresh) {
            val result = loadDetailDeferred(
                mediaType = run.request.mediaType,
                tmdbId = run.request.workId,
                forceRefresh = run.request.forceRefresh || run.tmdbStale,
            ).await()
            when (result) {
                is VodDiscoveryResult.Success -> {
                    if (result.refreshFailed) {
                        tmdbFailed = true
                        collector.emitFailure(run, VodLoadError.UPSTREAM, networkAttempted = true)
                    } else {
                        run.tmdbDetail = result.data
                        run.tmdbFresh = !result.isStale
                        run.tmdbStale = result.isStale
                        run.tmdbFromCache = result.fromCache
                        run.slots = run.slots.copy(tmdb = result.data.toMetadataSource())
                    }
                }
                is VodDiscoveryResult.Failure -> {
                    tmdbFailed = true
                    collector.emitFailure(
                        run = run,
                        error = mapError(result.error),
                        networkAttempted = true,
                    )
                }
            }
        }

        val fingerprint = fingerprintOf(run.tmdbDetail) ?: fingerprintOf(run.slots.tmdb, null)
        val linkAfter = withContext(ioDispatcher) {
            if (linkIndex != null && fingerprint != null) {
                linkIndex.lookup(run.workKey, fingerprint, matcherVersion)
            } else {
                null
            }
        }
        if (linkAfter != null && linkAfter.isNegative()) {
            if (!tmdbFailed) {
                collector.emitSnapshot(
                    run = run,
                    refreshing = false,
                    fromCache = run.tmdbFromCache,
                    isStale = run.tmdbStale,
                    networkAttempted = needsTmdbRefresh,
                )
            }
            return
        }
        val anchor = buildAnchor(run)
        if (linkAfter != null && linkAfter.isP0() && doubanGatewayEnabled && !linkAfter.doubanId.isNullOrBlank()) {
            if (!tmdbFailed && needsTmdbRefresh) {
                collector.emitSnapshot(
                    run = run,
                    refreshing = true,
                    fromCache = run.tmdbFromCache,
                    isStale = run.tmdbStale,
                    networkAttempted = needsTmdbRefresh,
                )
            }
            val result = doubanFetchDeferred(
                key = "fetch:${linkAfter.doubanId}",
                forceRefresh = run.request.forceRefresh,
                sideEffect = doubanSideEffect(
                    workKey = run.workKey,
                    anchor = anchor,
                    expectedDoubanId = linkAfter.doubanId,
                    fallbackFingerprint = linkAfter.tmdbFingerprint,
                ),
            ) {
                doubanGateway.fetchByDoubanId(
                    doubanId = linkAfter.doubanId,
                    mediaType = DoubanMediaType.fromWire(run.request.mediaType),
                    forceRefresh = run.request.forceRefresh,
                )
            }.await()
            collector.applyDoubanResult(
                run = run,
                result = result,
                refreshingOnSuccess = false,
                settleOnTerminal = !tmdbFailed,
            )
            return
        }
        if (!doubanGatewayEnabled || anchor == null) {
            if (!tmdbFailed && needsTmdbRefresh) {
                collector.emitSnapshot(
                    run = run,
                    refreshing = false,
                    fromCache = run.tmdbFromCache,
                    isStale = run.tmdbStale,
                    networkAttempted = true,
                )
            }
            return
        }
        if (!tmdbFailed && needsTmdbRefresh) {
            collector.emitSnapshot(
                run = run,
                refreshing = true,
                fromCache = run.tmdbFromCache,
                isStale = run.tmdbStale,
                networkAttempted = needsTmdbRefresh,
            )
        }
        val result = doubanMatchDeferred(
            anchor = anchor,
            forceRefresh = run.request.forceRefresh,
            sideEffect = doubanSideEffect(
                workKey = run.workKey,
                anchor = anchor,
                expectedDoubanId = null,
                fallbackFingerprint = null,
            ),
        ) {
            doubanGateway.matchAndFetch(anchor, forceRefresh = run.request.forceRefresh)
        }.await()
        collector.applyDoubanResult(
            run = run,
            result = result,
            refreshingOnSuccess = false,
            settleOnTerminal = !tmdbFailed,
        )
    }

    private suspend fun FlowCollector<Event>.emitSnapshot(
        run: RunState,
        refreshing: Boolean,
        fromCache: Boolean,
        isStale: Boolean,
        networkAttempted: Boolean,
    ) {
        emit(
            Event.Snapshot(
                workId = run.request.workId,
                generation = run.request.generation,
                requestId = run.requestId,
                summary = run.seed,
                detail = buildDetail(run),
                refreshing = refreshing,
                fromCache = fromCache,
                isStale = isStale,
                networkAttempted = networkAttempted,
            ),
        )
    }

    private suspend fun FlowCollector<Event>.emitFailure(
        run: RunState,
        error: VodLoadError,
        networkAttempted: Boolean,
    ) {
        emit(
            Event.Failure(
                workId = run.request.workId,
                generation = run.request.generation,
                requestId = run.requestId,
                error = error,
                hasContent = run.hasContent(),
                networkAttempted = networkAttempted,
            ),
        )
    }

    private suspend fun FlowCollector<Event>.applySingleTmdbResult(
        run: RunState,
        result: VodDiscoveryResult<VodDiscoveryDetail>,
        settlingRefreshing: Boolean,
    ) {
        when (result) {
            is VodDiscoveryResult.Success -> {
                if (result.refreshFailed) {
                    emitFailure(run, VodLoadError.UPSTREAM, networkAttempted = true)
                } else {
                    run.tmdbDetail = result.data
                    run.tmdbFresh = !result.isStale
                    run.tmdbStale = result.isStale
                    run.tmdbFromCache = result.fromCache
                    run.slots = run.slots.copy(tmdb = result.data.toMetadataSource())
                    emitSnapshot(
                        run = run,
                        refreshing = settlingRefreshing,
                        fromCache = result.fromCache,
                        isStale = result.isStale,
                        networkAttempted = !result.fromCache,
                    )
                }
            }
            is VodDiscoveryResult.Failure -> {
                emitFailure(run, mapError(result.error), networkAttempted = true)
            }
        }
    }

    private suspend fun FlowCollector<Event>.applyDoubanResult(
        run: RunState,
        result: DoubanGatewayResult,
        refreshingOnSuccess: Boolean,
        settleOnTerminal: Boolean,
    ) {
        when (result) {
            is DoubanGatewayResult.Success -> {
                run.slots = run.slots.copy(douban = result.source)
                run.doubanStale = false
                run.doubanFromCache = false
                emitSnapshot(
                    run = run,
                    refreshing = refreshingOnSuccess,
                    fromCache = false,
                    isStale = false,
                    networkAttempted = true,
                )
            }
            DoubanGatewayResult.NotFound -> {
                if (settleOnTerminal) emitTerminalSettle(run)
            }
            DoubanGatewayResult.Ambiguous -> {
                if (settleOnTerminal) emitTerminalSettle(run)
            }
            DoubanGatewayResult.SubjectRemoved -> {
                if (settleOnTerminal) emitTerminalSettle(run)
            }
            DoubanGatewayResult.TransientFailure,
            DoubanGatewayResult.RateLimited,
            DoubanGatewayResult.Blocked,
            DoubanGatewayResult.Disabled -> {
                if (settleOnTerminal) emitTerminalSettle(run)
            }
        }
    }

    private suspend fun FlowCollector<Event>.emitTerminalSettle(run: RunState) {
        emitSnapshot(
            run = run,
            refreshing = false,
            fromCache = run.tmdbFromCache || run.doubanFromCache,
            isStale = run.tmdbStale || run.doubanStale,
            networkAttempted = true,
        )
    }

    private suspend fun readDoubanCache(doubanId: String): DoubanCacheHit? {
        val cache = diskCache ?: return null
        val key = doubanCacheKey(doubanId)
        val entry = withContext(ioDispatcher) {
            cache.getEntry(key, freshTtlMs = VodMetadataDiskCache.DOUBAN_DETAIL_FRESH_TTL_MS)
        } ?: return null
        val source = decodeDoubanSource(entry.payload)
        if (source == null) {
            withContext(ioDispatcher) { cache.remove(key) }
            return null
        }
        return DoubanCacheHit(
            source = source,
            stale = entry.freshness == VodMetadataCacheFreshness.STALE,
        )
    }

    /**
     * 豆瓣回包的落盘与索引副作用独立于 UI 收集器，在共享飞行线程内完成。
     * 这样作品 A 切换为 B 后，A 的有效详情与映射仍能写入对应缓存与索引。
     */
    private fun doubanSideEffect(
        workKey: String,
        anchor: DoubanMatchAnchor?,
        expectedDoubanId: String?,
        fallbackFingerprint: String?,
    ): (DoubanGatewayResult) -> Unit = { result ->
        val fingerprint = fallbackFingerprint ?: anchor?.tmdbFingerprint
        when (result) {
            is DoubanGatewayResult.Success -> {
                diskCache?.put(
                    cacheKey = doubanCacheKey(result.doubanId),
                    payload = encodeDoubanSource(result.source),
                    maxAgeSec = result.cacheMaxAgeSec,
                )
                if (fingerprint != null) {
                    if (result.matchLevel.equals("MANUAL", ignoreCase = true)) {
                        linkIndex?.recordManual(
                            workKey = workKey,
                            doubanId = result.doubanId,
                            tmdbFingerprint = fingerprint,
                            matcherVersion = matcherVersion,
                        )
                    } else {
                        linkIndex?.recordLinked(
                            workKey = workKey,
                            doubanId = result.doubanId,
                            matchLevel = result.matchLevel,
                            tmdbFingerprint = fingerprint,
                            matcherVersion = matcherVersion,
                        )
                    }
                }
            }
            DoubanGatewayResult.NotFound -> {
                if (fingerprint != null) {
                    linkIndex?.recordNotFound(
                        workKey = workKey,
                        tmdbFingerprint = fingerprint,
                        matcherVersion = matcherVersion,
                        releaseDate = anchor?.releaseDate,
                    )
                }
            }
            DoubanGatewayResult.Ambiguous -> {
                if (fingerprint != null) {
                    linkIndex?.recordAmbiguous(
                        workKey = workKey,
                        tmdbFingerprint = fingerprint,
                        matcherVersion = matcherVersion,
                    )
                }
            }
            DoubanGatewayResult.SubjectRemoved -> {
                linkIndex?.invalidateLinked(workKey, expectedDoubanId)
            }
            DoubanGatewayResult.TransientFailure,
            DoubanGatewayResult.RateLimited,
            DoubanGatewayResult.Blocked,
            DoubanGatewayResult.Disabled -> Unit
        }
    }

    private fun loadDetailDeferred(
        mediaType: String,
        tmdbId: String,
        forceRefresh: Boolean,
    ): Deferred<VodDiscoveryResult<VodDiscoveryDetail>> {
        // forceRefresh 使用独立槽位：不得加入正在执行的非强制旧 flight，避免“重试”拿到旧结果。
        val baseKey = "${mediaType.trim().lowercase()}:$tmdbId"
        val key = if (forceRefresh) "$baseKey|force" else baseKey
        val deferred = tmdbFlights.computeIfAbsent(key) {
            flightScope.async {
                runCatching {
                    discoveryProvider.loadDetail(
                        mediaType = mediaType,
                        tmdbId = tmdbId,
                        forceRefresh = forceRefresh,
                    )
                }.getOrElse {
                    VodDiscoveryResult.Failure(VodSiteError.NetworkUnavailable)
                }
            }
        }
        deferred.invokeOnCompletion { tmdbFlights.remove(key, deferred) }
        return deferred
    }

    private fun doubanFetchDeferred(
        key: String,
        forceRefresh: Boolean = false,
        sideEffect: (DoubanGatewayResult) -> Unit = {},
        block: () -> DoubanGatewayResult,
    ): Deferred<DoubanGatewayResult> {
        // 与 TMDB 同理：forceRefresh 使用独立槽位，避免用户重试被旧非强制 flight 合并。
        val flightKey = if (forceRefresh) "$key|force" else key
        val deferred = doubanFlights.computeIfAbsent(flightKey) {
            flightScope.async {
                val result = runCatching { block() }.getOrElse { DoubanGatewayResult.TransientFailure }
                runCatching { sideEffect(result) }
                result
            }
        }
        deferred.invokeOnCompletion { doubanFlights.remove(flightKey, deferred) }
        return deferred
    }

    private fun doubanMatchDeferred(
        anchor: DoubanMatchAnchor,
        forceRefresh: Boolean = false,
        sideEffect: (DoubanGatewayResult) -> Unit = {},
        block: () -> DoubanGatewayResult,
    ): Deferred<DoubanGatewayResult> = doubanFetchDeferred(
        key = "match:${anchor.workKey}:${anchor.tmdbFingerprint}",
        forceRefresh = forceRefresh,
        sideEffect = sideEffect,
        block = block,
    )

    private fun buildDetail(run: RunState): VodWorkDetail? {
        val merged = mergeSlots(run.slots)
        val isMovie = run.request.mediaType.equals("movie", ignoreCase = true)
        return when {
            run.tmdbDetail != null -> run.tmdbDetail!!.toWorkDetail(merged, run.seed, isMovie)
            run.memoryDetail != null -> run.memoryDetail.withMergedMetadata(merged)
            run.slots.tmdb != null || run.slots.douban != null ->
                run.seed.toWorkDetail(merged, isMovie)
            else -> null
        }
    }

    private fun mergeSlots(slots: DetailSourceSlots): VodMetadata? {
        val seed = slots.seed
        val tmdbSource = slots.tmdb ?: seed?.toTmdbSource()
        val doubanSource = slots.douban ?: seed?.toDoubanSource()
        return VodMetadataMerger.merge(tmdbSource, doubanSource)
    }

    private fun buildAnchor(run: RunState): DoubanMatchAnchor? {
        val detail = run.tmdbDetail
        val source = run.slots.tmdb
        val fingerprint = fingerprintOf(detail) ?: fingerprintOf(source, null) ?: return null
        val meta = detail?.metadata
        val title = meta?.titleZh ?: source?.titleZh ?: run.seed.title
        val original = meta?.originalTitle ?: source?.originalTitle
        val releaseDate = meta?.releaseDate ?: source?.releaseDate
        val cast = meta?.castAndCrew ?: source?.castAndCrew.orEmpty()
        val zhTitles = buildList {
            add(title)
            addAll(detail?.verifiedAliases.orEmpty())
        }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val directors = detail?.directors.orEmpty()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        return DoubanMatchAnchor(
            workKey = run.workKey,
            mediaType = run.request.mediaType.trim().lowercase(),
            tmdbId = run.request.workId,
            titleZh = title.takeIf { it.isNotBlank() },
            originalTitle = original?.takeIf { it.isNotBlank() },
            year = releaseDate?.take(4)?.toIntOrNull() ?: run.seed.year,
            imdbId = detail?.imdbId,
            directors = directors,
            actors = cast,
            casts = cast,
            releaseDate = releaseDate,
            tmdbFingerprint = fingerprint,
            matcherVersion = matcherVersion,
            zhTitles = zhTitles,
        )
    }

    private fun fingerprintOf(detail: VodDiscoveryDetail?): String? {
        if (detail == null) return null
        return fingerprintOf(detail.toMetadataSource(), detail.imdbId)
    }

    private fun fingerprintOf(source: VodMetadataSource?, imdbId: String?): String? {
        if (source == null) return null
        val material = listOf(
            imdbId.orEmpty(),
            source.titleZh.orEmpty(),
            source.originalTitle.orEmpty(),
            source.releaseDate.orEmpty().take(4),
            source.castAndCrew.take(3).joinToString("|"),
        ).joinToString("\u001f")
        return MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(32)
    }

    private fun workKeyOf(mediaType: String, workId: String): String =
        "${mediaType.trim().lowercase()}:${workId.trim()}"

    private fun doubanCacheKey(doubanId: String): String = "douban:detail:$doubanId"

    private fun VodDiscoveryDetail.toMetadataSource(): VodMetadataSource {
        val meta = metadata
        return VodMetadataSource(
            titleZh = meta.titleZh.takeIf { it.isNotBlank() },
            originalTitle = meta.originalTitle?.takeIf { it.isNotBlank() },
            posterUrl = meta.posterUrl?.takeIf { it.isNotBlank() },
            backdropUrl = meta.backdropUrl?.takeIf { it.isNotBlank() },
            releaseDate = meta.releaseDate?.takeIf { it.isNotBlank() },
            region = meta.region?.takeIf { it.isNotBlank() },
            castAndCrew = meta.castAndCrew,
            synopsis = meta.synopsis?.takeIf { it.isNotBlank() },
            rating = meta.tmdbRating,
            titleLogoUrl = meta.titleLogoUrl?.takeIf { it.isNotBlank() },
        )
    }

    private fun VodWorkDetail.toMetadataSource(): VodMetadataSource = VodMetadataSource(
        titleZh = title.takeIf { it.isNotBlank() },
        originalTitle = null,
        posterUrl = posterUrl.takeIf { it.isNotBlank() },
        backdropUrl = backdropUrl?.takeIf { it.isNotBlank() },
        releaseDate = year?.toString(),
        region = area?.takeIf { it.isNotBlank() },
        castAndCrew = emptyList(),
        synopsis = synopsis.takeIf { it.isNotBlank() },
        rating = tmdbRating,
        titleLogoUrl = titleLogoUrl?.takeIf { it.isNotBlank() },
    )

    private fun VodWorkSummary.toTmdbSource(): VodMetadataSource = VodMetadataSource(
        titleZh = title.takeIf { it.isNotBlank() },
        originalTitle = null,
        posterUrl = posterUrl.takeIf { it.isNotBlank() },
        backdropUrl = backdropUrl?.takeIf { it.isNotBlank() },
        releaseDate = year?.toString(),
        region = area?.takeIf { it.isNotBlank() },
        castAndCrew = emptyList(),
        synopsis = null,
        rating = tmdbRating,
        titleLogoUrl = titleLogoUrl?.takeIf { it.isNotBlank() },
    )

    /** seed 中的豆瓣评分只回填评分，不带标题，避免旧摘要覆盖 TMDB 标题。 */
    private fun VodWorkSummary.toDoubanSource(): VodMetadataSource? {
        val rating = doubanRating?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        return VodMetadataSource(rating = rating)
    }

    private fun VodWorkSummary.hasUsableContent(): Boolean =
        title.isNotBlank() || posterUrl.isNotBlank()

    private fun VodWorkDetail.withMergedMetadata(merged: VodMetadata?): VodWorkDetail {
        if (merged == null) return this
        val year = merged.releaseDate?.take(4)?.toIntOrNull() ?: year
        return copy(
            title = merged.titleZh.ifBlank { merged.originalTitle.orEmpty().ifBlank { title } },
            posterUrl = merged.posterUrl?.takeIf { it.isNotBlank() } ?: posterUrl,
            backdropUrl = merged.backdropUrl?.takeIf { it.isNotBlank() } ?: backdropUrl,
            synopsis = merged.synopsis?.takeIf { it.isNotBlank() } ?: synopsis,
            year = year,
            area = merged.region?.takeIf { it.isNotBlank() } ?: area,
            tmdbRating = merged.tmdbRating ?: tmdbRating,
            doubanRating = merged.doubanRating ?: doubanRating,
            titleLogoUrl = merged.titleLogoUrl?.takeIf { it.isNotBlank() } ?: titleLogoUrl,
        )
    }

    private fun VodDiscoveryDetail.toWorkDetail(
        merged: VodMetadata?,
        seed: VodWorkSummary,
        isMovie: Boolean,
    ): VodWorkDetail {
        val meta = merged ?: metadata
        val year = meta.releaseDate?.take(4)?.toIntOrNull() ?: seed.year
        val region = meta.region?.takeIf { it.isNotBlank() } ?: seed.area
        val tmdbRating = meta.tmdbRating ?: seed.tmdbRating
        val doubanRating = meta.doubanRating ?: seed.doubanRating
        val tags = tagList(year, region, tmdbRating, doubanRating)
        val resolvedSeasons = when {
            seasons.isNotEmpty() -> seasons
            isMovie -> listOf(fallbackSeason(seed))
            else -> emptyList()
        }
        return VodWorkDetail(
            siteKey = seed.siteKey,
            workId = seed.workId,
            title = meta.titleZh.ifBlank { meta.originalTitle.orEmpty().ifBlank { seed.title } },
            posterUrl = meta.posterUrl.orEmpty().ifBlank { seed.posterUrl },
            synopsis = meta.synopsis.orEmpty(),
            seasons = resolvedSeasons,
            metaTags = tags,
            year = year,
            area = region,
            tmdbRating = tmdbRating,
            doubanRating = doubanRating,
            titleLogoUrl = meta.titleLogoUrl ?: seed.titleLogoUrl,
            backdropUrl = meta.backdropUrl ?: seed.backdropUrl,
            verifiedAliases = verifiedAliases,
        )
    }

    private fun VodWorkSummary.toWorkDetail(
        merged: VodMetadata?,
        isMovie: Boolean,
    ): VodWorkDetail {
        val year = merged?.releaseDate?.take(4)?.toIntOrNull() ?: year
        val region = merged?.region?.takeIf { it.isNotBlank() } ?: area
        val tmdbRating = merged?.tmdbRating ?: tmdbRating
        val doubanRating = merged?.doubanRating ?: doubanRating
        val resolvedTitle = merged?.let { meta ->
            meta.titleZh.ifBlank { meta.originalTitle.orEmpty() }
        }?.ifBlank { title } ?: title
        return VodWorkDetail(
            siteKey = siteKey,
            workId = workId,
            title = resolvedTitle,
            posterUrl = merged?.posterUrl?.takeIf { it.isNotBlank() } ?: posterUrl,
            synopsis = merged?.synopsis.orEmpty(),
            seasons = if (isMovie) listOf(fallbackSeason(this)) else emptyList(),
            metaTags = tagList(year, region, tmdbRating, doubanRating),
            year = year,
            area = region,
            tmdbRating = tmdbRating,
            doubanRating = doubanRating,
            titleLogoUrl = merged?.titleLogoUrl ?: titleLogoUrl,
            backdropUrl = merged?.backdropUrl ?: backdropUrl,
        )
    }

    private fun fallbackSeason(seed: VodWorkSummary): VodSeason = VodSeason(
        seasonNumber = 1,
        title = "正片",
        episodes = listOf(
            VodEpisode(
                title = "正片",
                ref = VodEpisodeRef(
                    siteKey = seed.siteKey,
                    workId = seed.workId,
                    sourceId = "s1",
                    episodeId = "s1e1",
                    playPageUrl = null,
                    providerId = seed.siteKey,
                ),
            ),
        ),
    )

    private fun tagList(
        year: Int?,
        region: String?,
        tmdbRating: Double?,
        doubanRating: Double?,
    ): List<String> = buildList {
        year?.let { add(it.toString()) }
        region?.takeIf { it.isNotBlank() }?.let { add(it) }
        tmdbRating?.takeIf { it > 0.0 }?.let { add("TMDB %.1f".format(it)) }
        doubanRating?.takeIf { it > 0.0 }?.let { add("豆瓣 %.1f".format(it)) }
    }

    internal fun encodeDoubanSource(source: VodMetadataSource): String = JSONObject().apply {
        put("titleZh", source.titleZh ?: JSONObject.NULL)
        put("originalTitle", source.originalTitle ?: JSONObject.NULL)
        put("posterUrl", source.posterUrl ?: JSONObject.NULL)
        put("backdropUrl", source.backdropUrl ?: JSONObject.NULL)
        put("releaseDate", source.releaseDate ?: JSONObject.NULL)
        put("region", source.region ?: JSONObject.NULL)
        put("castAndCrew", JSONArray(source.castAndCrew))
        put("synopsis", source.synopsis ?: JSONObject.NULL)
        put("rating", source.rating ?: JSONObject.NULL)
        put("ratingCount", source.ratingCount ?: JSONObject.NULL)
        put("doubanId", source.doubanId ?: JSONObject.NULL)
        put("titleLogoUrl", source.titleLogoUrl ?: JSONObject.NULL)
    }.toString()

    internal fun decodeDoubanSource(payload: String): VodMetadataSource? = runCatching {
        val obj = JSONObject(payload)
        VodMetadataSource(
            titleZh = obj.optCleanString("titleZh"),
            originalTitle = obj.optCleanString("originalTitle"),
            posterUrl = obj.optCleanString("posterUrl"),
            backdropUrl = obj.optCleanString("backdropUrl"),
            releaseDate = obj.optCleanString("releaseDate"),
            region = obj.optCleanString("region"),
            castAndCrew = obj.optJSONArray("castAndCrew")?.let { array ->
                buildList {
                    for (i in 0 until array.length()) {
                        val value = array.optString(i, "").trim()
                        if (value.isNotEmpty() && !value.equals("null", ignoreCase = true)) add(value)
                    }
                }
            }.orEmpty(),
            synopsis = obj.optCleanString("synopsis"),
            rating = obj.optDouble("rating").takeIf { !it.isNaN() },
            ratingCount = if (obj.has("ratingCount") && !obj.isNull("ratingCount")) {
                obj.optInt("ratingCount", -1).takeIf { it > 0 }
            } else {
                null
            },
            doubanId = obj.optCleanString("doubanId"),
            titleLogoUrl = obj.optCleanString("titleLogoUrl"),
        )
    }.getOrNull()

    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = optString(key, "").trim()
        return value.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun DoubanLinkEntry.isP0(): Boolean =
        status == DoubanLinkStatus.LINKED || status == DoubanLinkStatus.MANUAL

    private fun DoubanLinkEntry.isNegative(): Boolean =
        status == DoubanLinkStatus.NOT_FOUND || status == DoubanLinkStatus.AMBIGUOUS

    private fun offlineMediaTypeOf(mediaType: String): DoubanMediaType? =
        when (mediaType.trim().lowercase()) {
            "movie" -> DoubanMediaType.MOVIE
            "tv" -> DoubanMediaType.TV
            else -> null
        }

    /** 仅纯数字且落在合法 TMDB 范围的 workId 才允许查询离线映射。 */
    private fun offlineTmdbIdOf(workId: String): Int? {
        val trimmed = workId.trim()
        if (trimmed.isEmpty() || !trimmed.all { it.isDigit() }) return null
        return trimmed.toIntOrNull()?.takeIf { it in 1..DoubanOfflineIdMap.MAX_TMDB_ID }
    }

    private fun mapError(error: VodSiteError): VodLoadError = when (error) {
        VodSiteError.NetworkUnavailable -> VodLoadError.NETWORK
        is VodSiteError.Timeout -> VodLoadError.TIMEOUT
        is VodSiteError.ContractMismatch -> VodLoadError.PARSE
        else -> VodLoadError.UPSTREAM
    }

    companion object {
        const val OFFLINE_MATCH_LEVEL: String = "P0_5_OFFLINE"
    }
}
