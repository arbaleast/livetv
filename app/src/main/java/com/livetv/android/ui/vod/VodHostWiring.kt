package com.livetv.android.ui.vod

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.livetv.android.LiveTvApplication
import com.livetv.android.data.vod.IkanbotSiteProfile
import com.livetv.android.data.vod.DoubanCircuitBreaker
import com.livetv.android.data.vod.DoubanHealthCheckResult
import com.livetv.android.data.vod.DoubanMetadataClient
import com.livetv.android.data.vod.DoubanMetadataGateway
import com.livetv.android.data.vod.DoubanLinkIndex
import com.livetv.android.data.vod.DoubanOfflineIdMap
import com.livetv.android.data.vod.DoubanOfflineMapUpdater
import com.livetv.android.data.vod.DirectDoubanTransport
import com.livetv.android.data.vod.DirectRequestPacer
import com.livetv.android.data.vod.RoutingDoubanTransport
import com.livetv.android.data.vod.Ncat22SiteProfile
import com.livetv.android.data.vod.PinnedManifestPrefetchClient
import com.livetv.android.data.vod.ProxyDoubanTransport
import com.livetv.android.data.vod.SharedPrefsDoubanBreakerStore
import com.livetv.android.data.vod.VodCatalogDoubanCacheOverlay
import com.livetv.android.data.vod.TmdbMetadataClient
import com.livetv.android.data.vod.VodBuiltinSitePlugins
import com.livetv.android.data.vod.VodCandidatePreparationCoordinator
import com.livetv.android.data.vod.VodCandidatePreparer
import com.livetv.android.data.vod.VodCatalogCoordinator
import com.livetv.android.data.vod.VodCatalogSnapshotStore
import com.livetv.android.data.vod.VodDiscoveryResult
import com.livetv.android.data.vod.VodDiscoveryEntryState
import com.livetv.android.data.vod.VodDiscoveryProvider
import com.livetv.android.data.vod.VodLocalLibraryStore
import com.livetv.android.data.vod.VodMetadataConfigStore
import com.livetv.android.data.vod.VodMetadataCoordinator
import com.livetv.android.data.vod.VodMetadataDiskCache
import com.livetv.android.data.vod.VodPreparationCancellable
import com.livetv.android.data.vod.VodPreparationOutcome
import com.livetv.android.data.vod.VodPreparationRequest
import com.livetv.android.data.vod.VodPreparationResult
import com.livetv.android.data.vod.VodPreparationScheduler
import com.livetv.android.data.vod.VodPreparationToken
import com.livetv.android.data.vod.VodSessionCacheResolver
import com.livetv.android.data.vod.VodSitePluginAssembly
import com.livetv.android.data.vod.VodSitePluginDependencies
import com.livetv.android.data.vod.VodWorkCandidateResolver
import com.livetv.android.data.vod.VodWatchHistoryRepository
import com.livetv.android.data.vod.XingfanCatalogLoader
import com.livetv.android.data.vod.XingfanSiteProfile
import com.livetv.android.data.vod.lxyy.LxyySiteProfile
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuSiteProfile
import com.livetv.android.data.vod.xifang.XifangSiteProfile
import com.livetv.android.data.vod.XingfanSourceAdapter
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.httpCodeOrNull
import com.livetv.android.domain.vod.traceErrorClass
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.FileVodSourceQualityStore
import com.livetv.android.domain.vod.InMemoryVodSourceQualityStore
import com.livetv.android.domain.vod.VodAutoSourceCandidate
import com.livetv.android.domain.vod.VodAutoSourceSelector
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodCircuitBreaker
import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodKeys
import com.livetv.android.domain.vod.VodLegacyHistoryMetadata
import com.livetv.android.domain.vod.VodLineNegativeCache
import com.livetv.android.domain.vod.VodOneShotManifestHandoff
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodSiteGenerationTracker
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistration
import com.livetv.android.domain.vod.VodSiteRegistry
import com.livetv.android.domain.vod.VodSourceQualityStore
import com.livetv.android.domain.vod.VodSourceResolver
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodTraceContext
import com.livetv.android.domain.vod.VodTraceStage
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import com.livetv.android.domain.vod.VodWatchHistoryEntry
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * VOD 宿主进程级装配（ui/vod，方案 B 独立领域，P5-2A-2）。
 *
 * 只装配 VOD 自己的协调器 / 解析器 / 会话缓存，绝不触碰直播的 Channel、CompositeCatalog、
 * RoutingStreamResolver 与 PlayerManager 直播入口。宿主由受控显式开关进入（生产默认隐藏），
 * 主导航在此阶段零改动。
 *
 * 容量 / TTL / 线程数等运行阈值集中在本类 companion object，与 [XingfanCatalogLoader] 等技术
 * 常量所在包一致；不散落在三个 Activity 内，也不写死在领域 / data 纯类里。
 */
object VodHostWiring {

    /** 单栏目内存保留的最大页数，超出淘汰最旧页。 */
    const val MAX_PAGES_PER_CATEGORY: Int = 12

    /** 播放会话进程内缓存有效期；与解析器保守 TTL 对齐。 */
    const val SESSION_TTL_MS: Long = 60_000L

    /** 播放会话 LRU 容量上限。 */
    const val SESSION_MAX_ENTRIES: Int = 24

    /** 海报加载独立并发通道的线程数，不复用直播 / 播放器线程池。 */
    const val POSTER_IO_THREADS: Int = 6

    /** 单张海报解码前的响应体上限，防止超大图拖垮低端机。 */
    const val POSTER_MAX_BYTES: Int = 2 * 1024 * 1024

    /** 海报每跳校验的重定向上限，超出视为失败并降级到占位图。 */
    const val POSTER_MAX_REDIRECTS: Int = 3

    /** 海报解码目标最大边长（像素），按 2 的幂采样。 */
    const val POSTER_TARGET_EDGE_PX: Int = 720

    /** L1 / L2 内存缓存有效期，到期后按未命中处理。 */
    const val CATALOG_MEMORY_TTL_MS: Long = 300_000L

    /** L1 磁盘兜底快照有效期，仅用于冷启动与弱网即时展示。 */
    const val SNAPSHOT_TTL_MS: Long = 30L * 60L * 1000L

    /** 海报内存 LRU 绝对上限，实际取其与 `maxMemory / 8` 的较小者。 */
    const val POSTER_MEMORY_MAX_BYTES: Long = 32L * 1024L * 1024L

    /** 海报磁盘 LRU 上限；超限按写入时间从旧到新淘汰至低水位。 */
    const val POSTER_DISK_MAX_BYTES: Long = 64L * 1024L * 1024L

    /** 海报磁盘淘汰后的低水位。 */
    const val POSTER_DISK_LOW_WATER_BYTES: Long = 56L * 1024L * 1024L

    /** 海报磁盘条目有效期。 */
    const val POSTER_DISK_TTL_MS: Long = 7L * 24L * 60L * 60L * 1000L

    /** 海报命中 403 / 410 或解码异常后的会话内冷却时长。 */
    const val POSTER_FAILURE_COOLDOWN_MS: Long = 60_000L

    /** 海报缓存目录名（位于应用私有 cacheDir 下）。 */
    const val POSTER_CACHE_DIR: String = "vod_posters"

    /** 目录兜底快照目录名（位于应用私有 cacheDir 下）。 */
    const val SNAPSHOT_CACHE_DIR: String = "vod_snapshots"

    /** 本地质量统计快照文件名（位于应用私有 filesDir 下，schema 版本隔离）。 */
    const val QUALITY_STORE_FILE: String = "vod_source_quality_v1.txt"

    /** 控制面清单预读的超时与体积上限，只影响内存中的一次性交接。 */
    const val PREPARATION_CONNECT_TIMEOUT_MS: Long = 2_000L
    const val PREPARATION_READ_TIMEOUT_MS: Long = 2_000L
    const val PREPARATION_MAX_MANIFEST_BYTES: Int = 512 * 1024

    /** 目录 / 详情内存协调器（进程内单例，L1 与 L2 共享快照）。 */
    val catalogCoordinator: VodCatalogCoordinator by lazy {
        VodCatalogCoordinator(
            maxPagesPerCategory = MAX_PAGES_PER_CATEGORY,
            clockMs = { SystemClock.elapsedRealtime() },
            ttlMs = CATALOG_MEMORY_TTL_MS,
        )
    }

    @Volatile
    private var snapshotStoreInstance: VodCatalogSnapshotStore? = null

    /** L1 兜底快照存储；首次由已通过门控的 VOD 页面按需创建，门控关闭时永不调用。 */
    fun snapshotStore(context: Context): VodCatalogSnapshotStore =
        snapshotStoreInstance ?: synchronized(this) {
            snapshotStoreInstance ?: VodCatalogSnapshotStore(
                dir = File(context.applicationContext.cacheDir, SNAPSHOT_CACHE_DIR),
                ttlMs = SNAPSHOT_TTL_MS,
            ).also { snapshotStoreInstance = it }
        }

    @Volatile
    private var metadataConfigStoreInstance: VodMetadataConfigStore? = null

    /** 可选元数据配置存储（独立 SharedPreferences，暂不切换既有 L1 调用链）。 */
    fun metadataConfigStore(context: Context): VodMetadataConfigStore =
        metadataConfigStoreInstance ?: synchronized(this) {
            metadataConfigStoreInstance ?: VodMetadataConfigStore(context.applicationContext)
                .also { store ->
                    metadataConfigStoreInstance = store
                    store.addDoubanConfigChangedListener {
                        doubanCircuitBreaker(context).reset()
                    }
                }
        }

    @Volatile
    private var metadataDiskCacheInstance: VodMetadataDiskCache? = null

    /** 元数据持久化 SWR 磁盘缓存（`filesDir/vod_metadata/`）；初始化时静默清理旧 `cacheDir/vod_metadata/`。 */
    fun metadataDiskCache(context: Context): VodMetadataDiskCache =
        metadataDiskCacheInstance ?: synchronized(this) {
            metadataDiskCacheInstance ?: run {
                val appContext = context.applicationContext
                val persistentDir = File(appContext.filesDir, VodMetadataDiskCache.CACHE_DIR_NAME)
                val legacyDir = File(appContext.cacheDir, VodMetadataDiskCache.CACHE_DIR_NAME)
                VodMetadataDiskCache(
                    dir = persistentDir,
                    onDoubanDetailInvalidated = { doubanId ->
                        catalogDoubanCacheOverlayInstance?.invalidateDoubanDetail(doubanId)
                    },
                ).also { cache ->
                    cache.cleanLegacyDirectory(legacyDir)
                    metadataDiskCacheInstance = cache
                }
            }
        }

    @Volatile
    private var discoveryProviderInstance: VodDiscoveryProvider? = null

    /** 可选元数据发现提供方（TMDB + `filesDir/vod_metadata/` 持久化 SWR 磁盘缓存）。 */
    fun discoveryProvider(context: Context): VodDiscoveryProvider =
        discoveryProviderInstance ?: synchronized(this) {
            discoveryProviderInstance ?: TmdbMetadataClient(
                configStore = metadataConfigStore(context),
                diskCache = metadataDiskCache(context),
                logSink = (context.applicationContext as? LiveTvApplication)?.logSink ?: NoOpLogSink,
            ).also { discoveryProviderInstance = it }
        }

    @Volatile
    private var vodMetadataCoordinatorInstance: VodMetadataCoordinator? = null

    @Volatile
    private var doubanLinkIndexInstance: DoubanLinkIndex? = null

    /** 独立豆瓣映射与负缓存索引（`filesDir/vod_douban_links.json`，不随元数据缓存清理）。 */
    fun doubanLinkIndex(context: Context): DoubanLinkIndex =
        doubanLinkIndexInstance ?: synchronized(this) {
            doubanLinkIndexInstance ?: DoubanLinkIndex(
                file = File(
                    context.applicationContext.filesDir,
                    DoubanLinkIndex.FILE_NAME,
                ),
            ).also { doubanLinkIndexInstance = it }
        }

    @Volatile
    private var doubanOfflineIdMapInstance: DoubanOfflineIdMap? = null

    /**
     * 豆瓣离线双 ID 映射（`filesDir/vod_metadata/douban_tmdb_map.bin`，LVDM 只读二分索引）。
     * 未部署映射文件时所有查询静默返回 `null`，回落到 P0 / 冷路径。
     */
    fun doubanOfflineIdMap(context: Context): DoubanOfflineIdMap =
        doubanOfflineIdMapInstance ?: synchronized(this) {
            doubanOfflineIdMapInstance ?: DoubanOfflineIdMap(
                file = File(
                    File(
                        context.applicationContext.filesDir,
                        VodMetadataDiskCache.CACHE_DIR_NAME,
                    ),
                    DoubanOfflineIdMap.FILE_NAME,
                ),
            ).also { doubanOfflineIdMapInstance = it }
        }

    @Volatile
    private var doubanCircuitBreakerInstance: DoubanCircuitBreaker? = null

    /** 豆瓣独立熔断器（独立偏好持久化，配置变更时由配置监听器重置）。 */
    fun doubanCircuitBreaker(context: Context): DoubanCircuitBreaker =
        doubanCircuitBreakerInstance ?: synchronized(this) {
            doubanCircuitBreakerInstance ?: DoubanCircuitBreaker(
                store = SharedPrefsDoubanBreakerStore(context),
                logSink = doubanLogSink(context),
            ).also { breaker ->
                doubanCircuitBreakerInstance = breaker
                metadataConfigStore(context).addDoubanConfigChangedListener {
                    breaker.reset()
                }
            }
        }

    @Volatile
    private var doubanTransportInstance: ProxyDoubanTransport? = null

    private fun doubanTransport(context: Context): ProxyDoubanTransport =
        doubanTransportInstance ?: synchronized(this) {
            doubanTransportInstance ?: run {
                val store = metadataConfigStore(context)
                ProxyDoubanTransport(
                    baseUrlProvider = { store.getDoubanProxyBaseUrl() },
                    tokenProvider = { store.getDoubanProxyToken() },
                    requestLogger = doubanLogSink(context),
                ).also { doubanTransportInstance = it }
            }
        }

    @Volatile
    private var directRequestPacerInstance: DirectRequestPacer? = null

    /** 直连全局节流器（默认 2000 ms ±20% 抖动），进程内单例。 */
    fun directRequestPacer(): DirectRequestPacer =
        directRequestPacerInstance ?: synchronized(this) {
            directRequestPacerInstance ?: DirectRequestPacer()
                .also { directRequestPacerInstance = it }
        }

    @Volatile
    private var directDoubanTransportInstance: DirectDoubanTransport? = null

    /** 客户端直连传输（个人 Cookie 仅从本机配置读取；与代理共用同一熔断器）。 */
    private fun directDoubanTransport(context: Context): DirectDoubanTransport =
        directDoubanTransportInstance ?: synchronized(this) {
            directDoubanTransportInstance ?: run {
                val store = metadataConfigStore(context)
                DirectDoubanTransport(
                    cookieProvider = {
                        store.getDoubanDirectCookie().takeIf { it.isNotEmpty() }
                    },
                    pacer = directRequestPacer(),
                    logSink = doubanLogSink(context),
                ).also { directDoubanTransportInstance = it }
            }
        }

    @Volatile
    private var routingDoubanTransportInstance: RoutingDoubanTransport? = null

    /** 豆瓣传输路由：按当前 OFF / DIRECT / PROXY 模式实时委托，不缓存模式。 */
    private fun routingDoubanTransport(context: Context): RoutingDoubanTransport =
        routingDoubanTransportInstance ?: synchronized(this) {
            routingDoubanTransportInstance ?: run {
                val store = metadataConfigStore(context)
                RoutingDoubanTransport(
                    modeProvider = { store.getDoubanTransportMode() },
                    directTransport = directDoubanTransport(context),
                    proxyTransport = doubanTransport(context),
                ).also { routingDoubanTransportInstance = it }
            }
        }

    @Volatile
    private var doubanOfflineMapUpdaterInstance: DoubanOfflineMapUpdater? = null

    /** 离线映射手动更新器（仅设置页显式触发，绝不后台自动下载）。 */
    fun doubanOfflineMapUpdater(context: Context): DoubanOfflineMapUpdater =
        doubanOfflineMapUpdaterInstance ?: synchronized(this) {
            doubanOfflineMapUpdaterInstance ?: run {
                val appContext = context.applicationContext
                DoubanOfflineMapUpdater(
                    offlineIdMap = doubanOfflineIdMap(appContext),
                    tempDir = File(
                        appContext.filesDir,
                        VodMetadataDiskCache.CACHE_DIR_NAME,
                    ),
                ).also { doubanOfflineMapUpdaterInstance = it }
            }
        }

    /** 设置页 `/healthz` 连通性探针：独立于熔断器，不写缓存也不计入失败计数。 */
    fun checkDoubanProxyHealth(
        context: Context,
        baseUrl: String?,
        token: String?,
    ): DoubanHealthCheckResult = doubanTransport(context).checkHealthz(baseUrl, token)

    @Volatile
    private var doubanMetadataGatewayInstance: DoubanMetadataGateway? = null

    /** 豆瓣网关：OFF 或代理地址缺失时客户端直接返回 Disabled，零传输调用。 */
    fun doubanMetadataGateway(context: Context): DoubanMetadataGateway =
        doubanMetadataGatewayInstance ?: synchronized(this) {
            doubanMetadataGatewayInstance ?: DoubanMetadataClient(
                configStore = metadataConfigStore(context),
                transport = routingDoubanTransport(context),
                circuitBreaker = doubanCircuitBreaker(context),
                logSink = doubanLogSink(context),
            ).also { doubanMetadataGatewayInstance = it }
        }

    private fun doubanLogSink(context: Context): (String) -> Unit {
        val appContext = context.applicationContext
        return { message ->
            val logSink = (appContext as? LiveTvApplication)?.logSink ?: NoOpLogSink
            logSink.d(LogTag.VOD) { message }
        }
    }

    /** L2 元数据协调层（阶段一摘要、阶段二异步刷新与同键 single-flight）。 */
    fun vodMetadataCoordinator(context: Context): VodMetadataCoordinator =
        vodMetadataCoordinatorInstance ?: synchronized(this) {
            vodMetadataCoordinatorInstance ?: VodMetadataCoordinator(
                discoveryProvider = discoveryProvider(context),
                linkIndex = doubanLinkIndex(context),
                doubanGateway = doubanMetadataGateway(context),
                diskCache = metadataDiskCache(context),
                offlineIdMap = doubanOfflineIdMap(context),
            ).also { vodMetadataCoordinatorInstance = it }
        }

    @Volatile
    private var catalogDoubanCacheOverlayInstance: VodCatalogDoubanCacheOverlay? = null

    /** L1 本地豆瓣缓存只读叠加；调用方必须在 IO 线程执行。 */
    fun catalogDoubanCacheOverlay(context: Context): VodCatalogDoubanCacheOverlay =
        catalogDoubanCacheOverlayInstance ?: synchronized(this) {
            catalogDoubanCacheOverlayInstance ?: VodCatalogDoubanCacheOverlay(
                linkIndex = doubanLinkIndex(context),
                diskCache = metadataDiskCache(context),
            ).also { catalogDoubanCacheOverlayInstance = it }
        }

    @Volatile
    private var localLibraryStoreInstance: VodLocalLibraryStore? = null

    /** 零账号本地 VOD 收藏与观看历史存储，与直播偏好隔离。 */
    fun localLibraryStore(context: Context): VodLocalLibraryStore =
        localLibraryStoreInstance ?: synchronized(this) {
            localLibraryStoreInstance ?: VodLocalLibraryStore(context.applicationContext)
                .also { localLibraryStoreInstance = it }
        }

    @Volatile
    private var watchHistoryRepositoryInstance: VodWatchHistoryRepository? = null

    /** 移动端 VOD 观看历史仓库（v2 单键 JSON，兼容 v1 双写，进程内单例）。 */
    fun watchHistoryRepository(context: Context): VodWatchHistoryRepository =
        watchHistoryRepositoryInstance ?: synchronized(this) {
            val appContext = context.applicationContext
            watchHistoryRepositoryInstance ?: VodWatchHistoryRepository(
                context = appContext,
                legacyStore = localLibraryStore(appContext),
                metadataLookup = { workId -> legacyHistoryMetadata(appContext, workId) },
                metadataBackfill = { entry -> backfillHistoryMetadata(appContext, entry) },
                onWarning = { message ->
                    Log.w(WATCH_HISTORY_TAG, message.take(WATCH_HISTORY_LOG_MAX_CHARS))
                },
            ).also { watchHistoryRepositoryInstance = it }
        }

    private fun legacyHistoryMetadata(
        context: Context,
        legacyWorkId: String,
    ): VodLegacyHistoryMetadata? {
        val separator = legacyWorkId.indexOf('|')
        val siteKey = if (separator > 0) legacyWorkId.substring(0, separator) else null
        val targetWorkId = if (separator >= 0 && separator + 1 < legacyWorkId.length) {
            legacyWorkId.substring(separator + 1)
        } else {
            legacyWorkId
        }
        return snapshotHistoryMetadata(context, siteKey, targetWorkId, legacyWorkId)
    }

    /**
     * 对 v2 存量遮罩记录（title 为空/数字 workId、posterUrl 为空）按需单飞回填元数据。
     *
     * 优先命中本地目录快照；快照不完整时只在 TMDB 数字 workId 上尝试发现层详情，避免把其他站点
     * 的数字作品误当 TMDB 命中。无论成功与否，仓库对同一记录每进程最多调用一次。
     */
    private fun backfillHistoryMetadata(
        context: Context,
        entry: VodWatchHistoryEntry,
    ): VodLegacyHistoryMetadata? {
        val rawId = entry.originWorkId?.trim()?.takeIf { it.isNotEmpty() }
            ?: entry.workKey.removePrefix("legacy:")
                .takeIf { entry.workKey.startsWith("legacy:") }
            ?: entry.workKey.substringAfterLast(':').takeIf { it.isNotEmpty() }
            ?: return null
        val siteKey = entry.originSiteKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (entry.workKey.startsWith("legacy:") || rawId.all(Char::isDigit)) "tmdb" else null
        val snapshot = snapshotHistoryMetadata(context, siteKey, rawId, entry.workKey)
        if (snapshot != null && isCompleteHistoryMetadata(snapshot, rawId)) return snapshot
        if (siteKey != null && !siteKey.equals("tmdb", ignoreCase = true)) return snapshot
        if (!rawId.all(Char::isDigit)) return snapshot

        val provider = discoveryProvider(context)
        if (!provider.isConfigured()) return snapshot
        val mediaTypes = when (entry.mediaType) {
            VodCrossSiteMediaType.MOVIE -> listOf("movie")
            VodCrossSiteMediaType.SERIES -> listOf("tv")
            else -> listOf("tv", "movie")
        }
        var network: VodLegacyHistoryMetadata? = null
        for (mediaType in mediaTypes) {
            val result = try {
                provider.loadDetail(mediaType, rawId, forceRefresh = false)
            } catch (_: Exception) {
                null
            } ?: continue
            val detail = (result as? VodDiscoveryResult.Success)?.data ?: continue
            val title = detail.metadata.titleZh.ifBlank { detail.metadata.originalTitle.orEmpty() }
            val resolvedMediaType = if (detail.mediaType.equals("movie", ignoreCase = true)) {
                VodCrossSiteMediaType.MOVIE
            } else {
                VodCrossSiteMediaType.SERIES
            }
            network = VodLegacyHistoryMetadata(
                title = title.takeIf { it.isNotBlank() },
                posterUrl = detail.metadata.posterUrl?.takeIf { it.isNotBlank() },
                backdropUrl = detail.metadata.backdropUrl?.takeIf { it.isNotBlank() },
                titleLogoUrl = detail.metadata.titleLogoUrl?.takeIf { it.isNotBlank() },
                mediaType = resolvedMediaType,
                year = detail.metadata.releaseDate?.take(4)?.toIntOrNull()
                    ?: detail.seasons.firstOrNull { it.airYear != null }?.airYear,
                categoryId = if (resolvedMediaType == VodCrossSiteMediaType.MOVIE) "movie" else "tv",
                siteKey = "tmdb",
            )
            break
        }
        return mergeHistoryMetadata(snapshot, network)
    }

    private fun snapshotHistoryMetadata(
        context: Context,
        siteKey: String?,
        targetWorkId: String,
        legacyWorkId: String,
    ): VodLegacyHistoryMetadata? {
        if (siteKey == null || siteKey.equals("tmdb", ignoreCase = true)) {
            for (categoryId in TMDB_SNAPSHOT_CATEGORIES) {
                val page = try {
                    snapshotStore(context).load("tmdb", categoryId)
                } catch (_: Exception) {
                    null
                } ?: continue
                val work = page.works.firstOrNull {
                    it.workId == targetWorkId || it.workId == legacyWorkId
                } ?: continue
                return VodLegacyHistoryMetadata(
                    title = work.title.takeIf { it.isNotBlank() },
                    posterUrl = work.posterUrl.takeIf { it.isNotBlank() },
                    backdropUrl = work.backdropUrl?.takeIf { it.isNotBlank() },
                    titleLogoUrl = work.titleLogoUrl?.takeIf { it.isNotBlank() },
                    mediaType = VodWatchHistoryPolicy.mediaTypeFor("tmdb", categoryId),
                    year = work.year,
                    categoryId = categoryId,
                    siteKey = "tmdb",
                )
            }
        }
        val registrations = siteRegistry.enabledSites.filter {
            siteKey == null || it.siteKey == siteKey
        }
        for (registration in registrations) {
            for (category in registration.profile.categories) {
                val page = try {
                    snapshotStore(context).load(registration.siteKey, category.categoryId)
                } catch (_: Exception) {
                    null
                } ?: continue
                val work = page.works.firstOrNull {
                    it.workId == targetWorkId || it.workId == legacyWorkId
                } ?: continue
                return VodLegacyHistoryMetadata(
                    title = work.title.takeIf { it.isNotBlank() },
                    posterUrl = work.posterUrl.takeIf { it.isNotBlank() },
                    backdropUrl = work.backdropUrl?.takeIf { it.isNotBlank() },
                    titleLogoUrl = work.titleLogoUrl?.takeIf { it.isNotBlank() },
                    mediaType = VodWatchHistoryPolicy.mediaTypeFor(
                        registration.siteKey,
                        category.categoryId,
                    ),
                    year = work.year,
                    categoryId = category.categoryId,
                    siteKey = registration.siteKey,
                )
            }
        }
        return null
    }

    private fun isCompleteHistoryMetadata(
        metadata: VodLegacyHistoryMetadata,
        workId: String,
    ): Boolean = !VodWatchHistoryPolicy.isPlaceholderTitle(metadata.title, workId) &&
        !metadata.posterUrl.isNullOrBlank() &&
        !metadata.backdropUrl.isNullOrBlank() &&
        !metadata.titleLogoUrl.isNullOrBlank() &&
        metadata.mediaType != null &&
        metadata.year != null

    private fun mergeHistoryMetadata(
        base: VodLegacyHistoryMetadata?,
        overlay: VodLegacyHistoryMetadata?,
    ): VodLegacyHistoryMetadata? {
        if (base == null) return overlay
        if (overlay == null) return base
        return VodLegacyHistoryMetadata(
            title = overlay.title?.takeIf { it.isNotBlank() } ?: base.title,
            posterUrl = overlay.posterUrl?.takeIf { it.isNotBlank() } ?: base.posterUrl,
            backdropUrl = overlay.backdropUrl?.takeIf { it.isNotBlank() } ?: base.backdropUrl,
            titleLogoUrl = overlay.titleLogoUrl?.takeIf { it.isNotBlank() } ?: base.titleLogoUrl,
            mediaType = overlay.mediaType ?: base.mediaType,
            year = overlay.year ?: base.year,
            categoryId = overlay.categoryId?.takeIf { it.isNotBlank() } ?: base.categoryId,
            siteKey = overlay.siteKey?.takeIf { it.isNotBlank() } ?: base.siteKey,
        )
    }

    private const val WATCH_HISTORY_TAG: String = "VodWatchHistory"
    private const val WATCH_HISTORY_LOG_MAX_CHARS: Int = 256
    private val TMDB_SNAPSHOT_CATEGORIES: List<String> = listOf("movie", "tv", "anime")

    /**
     * 兼容入口：既有单站 UI 仍以属性形式访问 xingfan 加载器。
     *
     * 新代码请用 [catalogLoader] 函数按 siteKey 分发。Phase 2 把三处调用改为函数后删除本属性。
     */
    @Deprecated(
        "Use catalogLoader(siteKey) instead; kept only for main-thread Phase 2 migration.",
        ReplaceWith("catalogLoader(XingfanSiteProfile.SITE_KEY) ?: error(\"xingfan disabled\")"),
    )
    val catalogLoader: XingfanCatalogLoader by lazy {
        XingfanCatalogLoader(logSink = NoOpLogSink)
    }

    /** 按 siteKey 分发目录加载器；门禁未启用的站点返回 null。 */
    fun catalogLoader(siteKey: String): VodCatalogLoader? = siteWiring.catalogLoader(siteKey)

    /** 生产门禁下实际启用的站点 key 集合；UI 用 `isNotEmpty()` 判断入口可见性。 */
    fun enabledSiteKeys(): Set<String> = siteWiring.enabledSiteKeys()

    /** 支持站内搜索的启用站点 key，按注册表顺序；UI 只用本函数做跨站搜索过滤。 */
    fun searchSiteKeys(): List<String> = siteWiring.searchSiteKeys()

    /** L1/L2 主目录源：优先 xingfan，关闭时取第一个启用的 categories 站点。 */
    fun primaryCatalogSiteKey(): String? = siteWiring.primaryCatalogSiteKey()

    /** 播放源解析器（无状态，xingfan 基线）。 */
    val sourceAdapter: XingfanSourceAdapter by lazy {
        (pluginAssembly.sourceAdapter(XingfanSiteProfile.SITE_KEY) as? XingfanSourceAdapter)
            ?: XingfanSourceAdapter(logSink = NoOpLogSink)
    }

    /**
     * 生产门禁集中白名单：默认放行五个生产源（ikanbot、ncat22、xingfan、xifang、jisuzhuiju）。
     * 门禁保留为工程启用 / 紧急停用开关（Kill Switch）；测试可调用 [buildVodSiteWiring] 注入自定义门禁。
     */
    val productionSiteGate: VodSiteGate = VodSiteGate { siteKey ->
        siteKey in setOf(
            IkanbotSiteProfile.SITE_KEY,
            Ncat22SiteProfile.SITE_KEY,
            XingfanSiteProfile.SITE_KEY,
            XifangSiteProfile.SITE_KEY,
            JisuzhuijuSiteProfile.SITE_KEY,
            LxyySiteProfile.SITE_KEY,
        )
    }

    /** 单点插件装配中心：统一持有注册表、站点配置、策略校验表与按 siteKey 单飞懒实例化的运行时。 */
    private val pluginAssembly: VodSitePluginAssembly by lazy {
        VodSitePluginAssembly.build(
            plugins = VodBuiltinSitePlugins.all,
            gate = productionSiteGate,
            deps = VodSitePluginDependencies(
                clockMs = { SystemClock.elapsedRealtime() },
            ),
        )
    }

    /** 各站点独立的会话缓存解析器（按 siteKey 单飞懒包装，绝不提前触发未访问站点的 createRuntime）。 */
    private val siteResolvers =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.FutureTask<VodSourceResolver>>()

    /** 按引用站点取解析器；未注册或被门禁停用的站点直接短路返回受控失败，绝不触发懒加载。 */
    fun resolverFor(siteKey: String): VodSourceResolver {
        if (!siteRegistry.isEnabled(siteKey)) return unsupportedSiteResolver(siteKey)
        val existing = siteResolvers[siteKey]
        val task = if (existing != null) {
            existing
        } else {
            val created = java.util.concurrent.FutureTask<VodSourceResolver> {
                val adapter = pluginAssembly.sourceAdapterFor(siteKey)
                    ?: return@FutureTask unsupportedSiteResolver(siteKey)
                val profile = pluginAssembly.siteProfiles[siteKey]
                    ?: return@FutureTask unsupportedSiteResolver(siteKey)
                VodSessionCacheResolver(
                    adapter = adapter,
                    clockMs = { SystemClock.elapsedRealtime() },
                    ttlMs = SESSION_TTL_MS,
                    maxEntries = SESSION_MAX_ENTRIES,
                    policyStamp = VodKeys.policyStamp(profile),
                )
            }
            val raced = siteResolvers.putIfAbsent(siteKey, created)
            if (raced != null) {
                raced
            } else {
                created.run()
                created
            }
        }
        return try {
            task.get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (e: java.util.concurrent.ExecutionException) {
            siteResolvers.remove(siteKey, task)
            throw e.cause ?: e
        }
    }

    private fun unsupportedSiteResolver(siteKey: String): VodSourceResolver =
        object : VodSourceResolver {
            override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult =
                VodResolveResult.Failure(
                    StreamResolveError.UNSUPPORTED_SOURCE,
                    "vod site disabled or unregistered: $siteKey",
                )
        }

    /** 按站点取策略指纹；未启用或未知站点返回空串，由上层在门禁处拒绝。 */
    fun policyStampFor(siteKey: String): String =
        if (siteKey in enabledSiteKeys()) {
            pluginAssembly.siteProfiles[siteKey]?.let { VodKeys.policyStamp(it) }
        } else {
            null
        }.orEmpty()

    /** 兼容旧调用：xingfan 基线解析器。 */
    val sessionResolver: VodSourceResolver by lazy {
        resolverFor(XingfanSiteProfile.SITE_KEY)
    }

    /** 联合策略注册表（由插件声明合并，未注册策略 ID 在校验期 fail-fast）。 */
    private val policyRegistry: VodSiteProfileValidator.Registry
        get() = pluginAssembly.policyRegistry

    /** 不可变运行时站点注册表（已过门禁与策略校验）。 */
    val siteRegistry: VodSiteRegistry
        get() = pluginAssembly.siteRegistry

    private val siteWiring: VodSiteWiring by lazy {
        VodSiteWiring(pluginAssembly.siteRegistry, pluginAssembly::catalogLoader)
    }

    /** 内存质量统计；无 Context 的调用方（如纯 JVM 编排）使用本实例。 */
    val vodQualityStore: VodSourceQualityStore by lazy {
        InMemoryVodSourceQualityStore()
    }

    @Volatile
    private var qualityStoreInstance: VodSourceQualityStore? = null

    /** 应用私有目录下的纯本地持久化质量库；不保存 URL、Token、Cookie 或请求头。 */
    fun qualityStore(context: Context): VodSourceQualityStore =
        qualityStoreInstance ?: synchronized(this) {
            qualityStoreInstance ?: FileVodSourceQualityStore(
                file = File(context.applicationContext.filesDir, QUALITY_STORE_FILE),
            ).also { qualityStoreInstance = it }
        }

    /** 预读清单的一次性交接槽，仅内存、单次消费。 */
    val oneShotManifestHandoff: VodOneShotManifestHandoff by lazy {
        VodOneShotManifestHandoff()
    }

    /** 进程内线路短期负缓存：单调时钟 TTL，不落盘，不以完整签名 URL 建键。 */
    val lineNegativeCache: VodLineNegativeCache by lazy {
        VodLineNegativeCache(clockMs = { SystemClock.elapsedRealtime() })
    }

    /** 站点配置世代：候选准备与一次性交接使用同一实例，跨站点互不干扰。 */
    val generationTracker: VodSiteGenerationTracker by lazy { VodSiteGenerationTracker() }

    /** 当前 xingfan 基线策略指纹，供 sessionKey 与一次性交接槽对齐。 */
    val policyStamp: String by lazy { VodKeys.policyStamp(XingfanSiteProfile.profile()) }

    private val preparationExecutor by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "vod-candidate-preparation").apply { isDaemon = true }
        }
    }

    private val preparationScheduler = object : VodPreparationScheduler {
        override fun schedule(delayMs: Long, task: () -> Unit): VodPreparationCancellable {
            val future: Future<*> = preparationExecutor.schedule(
                { runCatching(task) },
                delayMs.coerceAtLeast(0L),
                TimeUnit.MILLISECONDS,
            )
            return VodPreparationCancellable { future.cancel(false) }
        }

        override fun execute(task: () -> Unit): VodPreparationCancellable {
            val future: Future<*> = preparationExecutor.submit { runCatching(task) }
            return VodPreparationCancellable { future.cancel(false) }
        }
    }

    /**
     * 控制面准备器：只做无站点头的清单预读与一次纯解析，不创建播放器、不落盘。
     * 任何异常都返回 null，由协调器按失败处理并切下一个候选。
     */
    private val candidatePreparer = VodCandidatePreparer { request, token ->
        if (token.isCancelled) return@VodCandidatePreparer null
        val trace = VodControlCancellation.currentTrace()
        val cancelScope = VodControlCancellation.Scope(token = token, trace = trace)
        VodControlCancellation.withScope(cancelScope) {
        val started = SystemClock.elapsedRealtime()
        val targetRef = request.episodeRef.copy(
            providerId = request.candidate.providerId,
            sourceId = request.candidate.sourceId,
        )
        val session = when (val resolved = resolverFor(targetRef.siteKey).resolve(targetRef)) {
            is VodResolveResult.Success -> resolved.session
            is VodResolveResult.Failure -> {
                VodTraceRecorder.record(
                    stage = VodTraceStage.C,
                    siteKey = targetRef.siteKey,
                    httpCode = resolved.httpCodeOrNull(),
                    errorClass = resolved.traceErrorClass(),
                    droppedReason = "resolve_failed",
                    durationMs = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
                    sessionId = trace?.sessionId,
                    generation = trace?.generation,
                )
                return@VodCandidatePreparer null
            }
        }
        if (token.isCancelled) {
            VodTraceRecorder.record(
                stage = VodTraceStage.C,
                siteKey = targetRef.siteKey,
                droppedReason = "cancelled",
                durationMs = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
                sessionId = trace?.sessionId,
                generation = trace?.generation,
            )
            return@VodCandidatePreparer null
        }
        val mediaUrl = session.candidates.firstOrNull()?.url.orEmpty()
        if (!VodUrlSafetyPolicy.isAllowed(mediaUrl)) {
            VodTraceRecorder.record(
                stage = VodTraceStage.C,
                siteKey = targetRef.siteKey,
                droppedReason = "unsafe_url",
                durationMs = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
                sessionId = trace?.sessionId,
                generation = trace?.generation,
            )
            return@VodCandidatePreparer null
        }
        val primaryCandidate = session.candidates.firstOrNull()
        val prefetched = prefetchManifest(
            url = mediaUrl,
            token = token,
            headers = primaryCandidate?.headers.orEmpty(),
            allowedHeaderHosts = primaryCandidate?.allowedHeaderHosts.orEmpty(),
        )
        if (token.isCancelled) return@VodCandidatePreparer null
        VodPreparationResult(
            session = session,
            manifestText = prefetched?.first,
            finalPlaylistUrl = prefetched?.second,
            resolveLatencyMs = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0L),
        )
        }
    }

    /** 生产候选准备协调器；宿主在自动起播/跨源准备时复用同一实例。 */
    val candidatePreparationCoordinator: VodCandidatePreparationCoordinator by lazy {
        VodCandidatePreparationCoordinator(
            selector = VodAutoSourceSelector(vodQualityStore),
            qualityStore = vodQualityStore,
            breaker = VodCircuitBreaker(),
            handoff = oneShotManifestHandoff,
            generationTracker = generationTracker,
            scheduler = preparationScheduler,
            preparer = candidatePreparer,
            clockMs = { SystemClock.elapsedRealtime() },
        )
    }

    /**
     * 自动选源候选准备入口；onOutcome 在主线程调用，调用方据此配置一次性交接参数。
     */
    fun prepareAutoSource(
        ref: VodEpisodeRef,
        candidates: List<VodAutoSourceCandidate>,
        onOutcome: (VodPreparationOutcome) -> Unit,
        traceContext: VodTraceContext? = null,
    ) = candidatePreparationCoordinator.start(
        ref,
        candidates,
        policyStampFor(ref.siteKey),
        onOutcome = { outcome ->
            android.os.Handler(android.os.Looper.getMainLooper()).post { onOutcome(outcome) }
        },
        traceContext = traceContext,
    )

    private val manifestPrefetchClient: PinnedManifestPrefetchClient by lazy {
        PinnedManifestPrefetchClient(
            connectTimeoutMs = PREPARATION_CONNECT_TIMEOUT_MS.toInt(),
            readTimeoutMs = PREPARATION_READ_TIMEOUT_MS.toInt(),
            maxManifestBytes = PREPARATION_MAX_MANIFEST_BYTES,
        )
    }

    private fun prefetchManifest(
        url: String,
        token: VodPreparationToken,
        headers: Map<String, String> = emptyMap(),
        allowedHeaderHosts: Set<String> = emptySet(),
    ): Pair<String, String>? = manifestPrefetchClient.prefetch(
        url = url,
        token = token,
        headers = headers,
        allowedHeaderHosts = allowedHeaderHosts,
    )

    @Volatile
    private var cachedWorkCandidateResolver: VodWorkCandidateResolver? = null

    /** L2/L3 共享后台反查映射桥接，优先级显式取自 `siteRegistry.enabledSites` 单一数据源。 */
    fun workCandidateResolver(): VodWorkCandidateResolver =
        cachedWorkCandidateResolver ?: synchronized(this) {
            cachedWorkCandidateResolver ?: VodWorkCandidateResolver(
                sitePriority = siteRegistry.enabledSites.map { it.siteKey },
                catalogLoaderProvider = ::catalogLoader,
            ).also { cachedWorkCandidateResolver = it }
        }

    /** 解析点播入口三态：未配置隐藏、断网读缓存、无缓存可重试。 */
    fun resolveEntryState(context: Context, isOnline: Boolean): VodDiscoveryEntryState {
        val appContext = context.applicationContext
        val hasCache = metadataDiskCache(appContext).hasAnyCache()
        return metadataConfigStore(appContext).resolveEntryState(
            isOnline = isOnline,
            hasCache = hasCache,
        )
    }

    /** 站点配置是否通过校验。 */
    fun hasValidatedProfile(): Boolean =
        VodSiteProfileValidator.validate(
            XingfanSiteProfile.profile(),
            policyRegistry,
        ) is VodSiteProfileValidator.Result.Accepted
}

/** 按门禁过滤后的站点装配；把注册表与加载器分发收在同一个不可变对象里便于测试注入。 */
class VodSiteWiring(
    val siteRegistry: VodSiteRegistry,
    private val loaderProvider: (String) -> VodCatalogLoader?,
) {
    constructor(
        siteRegistry: VodSiteRegistry,
        loaders: Map<String, VodCatalogLoader>,
    ) : this(siteRegistry, { siteKey -> loaders[siteKey] })

    fun enabledSiteKeys(): Set<String> =
        siteRegistry.enabledSites.map { it.siteKey }.toSet()

    fun searchSiteKeys(): List<String> =
        siteRegistry.enabledSites.filter { it.capabilities.search }.map { it.siteKey }

    fun catalogLoader(siteKey: String): VodCatalogLoader? =
        if (siteRegistry.isEnabled(siteKey)) loaderProvider(siteKey) else null

    fun primaryCatalogSiteKey(): String? =
        siteRegistry.findBySiteKey(XingfanSiteProfile.SITE_KEY)
            ?.takeIf { it.capabilities.categories }
            ?.siteKey
            ?: siteRegistry.enabledSites.firstOrNull { it.capabilities.categories }?.siteKey
}

/** 内置站点配置的构建期注册顺序（列表顺序即默认优先级：ikanbot → ncat22 → xingfan → xifang → jisuzhuiju）。 */
fun vodSiteRegistrations(): List<VodSiteRegistration> =
    VodBuiltinSitePlugins.all.map { it.registration() }

/** 内置站点策略 ID 的联合注册表。 */
fun vodPolicyRegistry(): VodSiteProfileValidator.Registry =
    VodSitePluginAssembly.mergePolicyRegistry(VodBuiltinSitePlugins.all)

/** 构建不可变站点注册表；未注册策略 ID 或未授权站点在构建期 fail-fast。 */
fun buildVodSiteRegistry(
    gate: VodSiteGate = VodHostWiring.productionSiteGate,
    validatorRegistry: VodSiteProfileValidator.Registry = vodPolicyRegistry(),
): VodSiteRegistry = VodSiteRegistry.build(vodSiteRegistrations(), validatorRegistry, gate)

/**
 * 构建可注入门禁的站点装配。
 *
 * 门禁拒绝的站点既不进注册表，也不创建加载器；[loaderFactory] 仅在单测中替换为合成实现。
 */
fun buildVodSiteWiring(
    gate: VodSiteGate = VodHostWiring.productionSiteGate,
    registry: VodSiteRegistry = buildVodSiteRegistry(gate),
    loaderFactory: ((VodSiteRegistration) -> VodCatalogLoader?)? = null,
): VodSiteWiring {
    val assembly = VodSitePluginAssembly.build(
        plugins = VodBuiltinSitePlugins.all,
        gate = VodSiteGate { siteKey -> registry.isEnabled(siteKey) },
        loaderFactory = loaderFactory,
    )
    return VodSiteWiring(registry, assembly::catalogLoader)
}

/** 按 siteKey 构造真实加载器；只被调用方在门禁放行后调用。 */
fun defaultVodCatalogLoader(siteKey: String): VodCatalogLoader? =
    VodBuiltinSitePlugins.all
        .firstOrNull { it.siteKey == siteKey }
        ?.createRuntime(VodSitePluginDependencies())
        ?.catalogLoader
