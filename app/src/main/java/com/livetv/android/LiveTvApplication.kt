package com.livetv.android

import android.app.Application
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.livetv.android.data.cctv.Cctv4kVodPoolLoader
import com.livetv.android.data.cctv.CctvCatalogCoordinator
import com.livetv.android.data.cctv.CctvChannelCatalog
import com.livetv.android.data.cctv.CctvDnHttpClient
import com.livetv.android.data.cctv.CctvDnStreamResolver
import com.livetv.android.data.cctv.CctvEpgRepository
import com.livetv.android.data.cctv.CctvEpgStore
import com.livetv.android.data.cctv.FaultInjectingCctvEpgFetcher
import com.livetv.android.data.cctv.HttpCctvEpgFetcher
import com.livetv.android.data.mgtv.FaultInjectingMgtvSourceFetcher
import com.livetv.android.data.mgtv.HttpMgtvSourceFetcher
import com.livetv.android.data.mgtv.MgtvCatalogCoordinator
import com.livetv.android.data.mgtv.MgtvCatalogFetcher
import com.livetv.android.data.mgtv.MgtvProvider
import com.livetv.android.data.mgtv.MgtvStreamResolver
import com.livetv.android.data.mgtv.SharedPrefsMgtvDeviceId
import com.livetv.android.data.update.AppUpdateCoordinator
import com.livetv.android.data.update.AppUpdatePreferenceStore
import com.livetv.android.data.update.HttpUrlConnectionAppUpdateClient
import com.livetv.android.data.update.ReleaseMirrorPolicy
import com.livetv.android.domain.perf.PerfDebugBridge
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.repository.ChannelCatalogStore
import com.livetv.android.domain.repository.CompositeCatalogCoordinator
import com.livetv.android.domain.stream.Cctv4kVodPoolProvider
import com.livetv.android.domain.stream.RoutingStreamResolver
import com.livetv.android.domain.stream.StaticStreamResolver
import com.livetv.android.domain.stream.StreamResolver
import com.livetv.android.domain.stream.VodShuffleCoordinator
import com.livetv.android.logging.AppLogSinkFactory
import com.livetv.android.perfbridge.PerfDebugBridgeFactory
import com.livetv.android.ui.mobile.FileLoadingCopyStore
import com.livetv.android.ui.mobile.HttpUrlConnectionLoadingCopyFetcher
import com.livetv.android.ui.mobile.LoadingCopyRepository
import com.livetv.android.ui.shared.PlayerUiPreferences
import java.io.File

/**
 * 应用入口：持有全局唯一的频道目录、CCTV/MGTV 目录协调器与播放源解析器。
 *
 * 频道来源：**CCTV 静态目录（P1，仅元数据）+ MGTV 公开目录**。
 * 两个来源由 [CompositeCatalogCoordinator] 分槽合并后写入 [ChannelCatalogStore]，
 * 手机首页、TV 首页、播放页抽屉与切台共用同一份快照。
 * CCTV 的播放地址由 P2 的 VDN 解析提供，目录里的 `streamUrl` 恒为空。
 *
 * 装配在 `by lazy` 中完成：**首次访问**时才创建，避免 Application 启动阶段就发起网络请求。
 */
class LiveTvApplication : Application() {

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        com.livetv.android.media.VodMediaCache.configureMobileMaxBytesProvider { ctx ->
            PlayerUiPreferences.getVodMediaCacheMaxBytes(ctx)
        }
        com.livetv.android.data.cache.AppCacheManager.configureVodMediaCacheDelegate(
            object : com.livetv.android.data.cache.AppCacheManager.VodMediaCacheDelegate {
                override fun queryBreakdown(): com.livetv.android.data.cache.VodMediaCacheBreakdown? {
                    val snap = kotlin.runCatching {
                        com.livetv.android.media.VodMediaCache.getInstance(applicationContext).queryBreakdownSnapshot()
                    }.getOrNull() ?: return null
                    return com.livetv.android.data.cache.VodMediaCacheBreakdown(
                        totalBytes = snap.totalBytes,
                        activeBytes = snap.activeBytes,
                        reclaimableBytes = snap.reclaimableBytes,
                    )
                }

                override fun clearUnused(): com.livetv.android.data.cache.VodMediaCacheClearSummary? {
                    val res = kotlin.runCatching {
                        com.livetv.android.media.VodMediaCache.getInstance(applicationContext).clearUnusedResources()
                    }.getOrNull() ?: return null
                    return com.livetv.android.data.cache.VodMediaCacheClearSummary(
                        bytesBefore = res.bytesBefore,
                        bytesAfter = res.bytesAfter,
                        skippedActiveKeys = res.skippedActiveKeys,
                    )
                }
            },
        )
        com.livetv.android.data.cache.AppCacheManager.configureMemoryClearDelegate(
            object : com.livetv.android.data.cache.AppCacheManager.MemoryCacheClearDelegate {
                override fun clearPosterMemory(context: android.content.Context) {
                    com.livetv.android.ui.vod.VodPosterCaches.get(context).memory.clear()
                }

                override fun clearHeroMemory(context: android.content.Context) {
                    com.livetv.android.ui.mobile.HeroFrameCache(context).clearAll()
                }
            },
        )
    }

    /**
     * 应用级分模块日志端口：Debug 走 Logcat（支持按模块裁剪），Release 剥离 d/i。
     */
    val logSink: LogSink by lazy { AppLogSinkFactory.create() }

    /**
     * 应用级调试桥接端口：Debug 包提供 HUD / 故障注入真实实现，Release 包为 NoOp。
     * 采集器与菜单只依赖 [PerfDebugBridge] 接口，不感知构建变体。
     */
    val perfDebugBridge: PerfDebugBridge by lazy { PerfDebugBridgeFactory.create(this) }

    /**
     * 应用级频道目录：CCTV + MGTV 合并后的唯一快照。
     *
     * 首页（手机 / TV）与播放页（上下切台 / 抽屉）共用该快照。
     */
    val catalogStore: ChannelCatalogStore by lazy { ChannelCatalogStore() }


    /**
     * CCTV 频道目录协调器（P1：静态元数据，后台解析 + 主线程回传）。
     *
     * 数据来自 `assets/cctv_channels.json`，**不含任何播放地址**。
     */
    val cctvCatalogCoordinator: CctvCatalogCoordinator by lazy {
        CctvCatalogCoordinator(
            catalog = CctvChannelCatalog(catalogLoader = { readCctvCatalogAsset() }),
        )
    }

    /**
     * 多源分槽聚合协调器：CCTV 与 MGTV 的加载结果合并后统一写入 [catalogStore]。
     *
     * 注入的是两个协调器的 `load(callback)`，便于纯 JVM 测试替换为 fake。
     */
    val compositeCatalogCoordinator: CompositeCatalogCoordinator by lazy {
        CompositeCatalogCoordinator(
            store = catalogStore,
            cctvLoader = { callback -> cctvCatalogCoordinator.load(callback) },
            mgtvLoader = { callback -> mgtvCatalogCoordinator.load(callback) },
        )
    }

    /**
     * MGTV 频道目录协调器（后台拉取 + 主线程回传）。
     *
     * 目录是公开接口（无需 Cookie/签名），拉取失败只会导致列表为空。
     */
    val mgtvCatalogCoordinator: MgtvCatalogCoordinator by lazy {
        MgtvCatalogCoordinator(
            provider = MgtvProvider(
                catalogLoader = {
                    when (val result = MgtvCatalogFetcher(logSink = logSink).fetchCatalog()) {
                        is MgtvCatalogFetcher.Result.Success -> result.rawBody
                        else -> null
                    }
                },
            ),
        )
    }

    /**
     * 4K 轮播池只读 provider：由 [Cctv4kVodPoolLoader] 读 assets 并经 domain 白名单过滤。
     *
     * 分别注入原生 4K 解析器与 WebView 兜底，两侧只依赖 [Cctv4kVodPoolProvider] 抽象。
     */
    val cctv4kVodPoolProvider: Cctv4kVodPoolProvider by lazy {
        Cctv4kVodPoolLoader(assetReader = { readCctv4kVodPoolAsset() })
    }

    /**
     * 进程级 4K 洗牌袋协调器：原生解析与 WebView 兜底共用同一袋，避免撞回刚失败的节目。
     */
    val vodShuffleCoordinator: VodShuffleCoordinator by lazy {
        VodShuffleCoordinator(loadPool = { cctv4kVodPoolProvider.loadPool() })
    }

    /**
     * 全局播放会话解析器。
     *
     * - `mgtv:` 前缀频道：走 [MgtvStreamResolver]；
     * - `cctv:` 且为 cctv1–cctv17 直播：走 [CctvDnStreamResolver]（本地 VDN 鉴权换明文 HLS）；
     * - 其余（`cctv4k`/`cctv8k` 交由手机端 WebView，静态地址走 [StaticStreamResolver]）。
     *
     * 路由顺序固定：mgtv → cctv4k → cctv 直播 → fallback；cctv4k 优先命中点播解析器，
     * 绝不落入负责直播的 CctvDnStreamResolver。两路直播请求都不携带 Cookie，也不冒用会话；
     * 4K 点播为公开 HTTP 换流，无登录态。
     */
    val streamResolver: StreamResolver by lazy {
        RoutingStreamResolver(
            mgtvResolver = MgtvStreamResolver(
                sourceFetcher = FaultInjectingMgtvSourceFetcher(
                    delegate = HttpMgtvSourceFetcher(SharedPrefsMgtvDeviceId(this)),
                    faultPlan = perfDebugBridge::faultPlan,
                ),
                logSink = logSink,
            ),
            fallbackResolver = StaticStreamResolver,
            cctvResolver = CctvDnStreamResolver(logSink = logSink),
        )
    }

    /**
     * CCTV 节目单（EPG）仓储：抓取窗口判定、同频道请求单飞、剥壳解析与进程内缓存。
     *
     * 界面层只消费 [CctvEpgRepository.currentPrograms] / [CctvEpgRepository.resolveNow]，
     * 世代留在 UI 侧；抓取与解析在仓储的后台单线程池完成，不阻塞主线程。
     * MGTV 频道没有可用 EPG 源，不接此仓储。
     */
    val cctvEpgRepository: CctvEpgRepository by lazy {
        CctvEpgRepository(
            fetcher = FaultInjectingCctvEpgFetcher(
                delegate = HttpCctvEpgFetcher(),
                faultPlan = perfDebugBridge::faultPlan,
            ),
            store = CctvEpgStore(),
        )
    }

    /**
     * 手机端切台加载文案仓库：本地原子缓存 + 后台静态 JSON 异步刷新 + strings.xml 兜底。
     */
    val loadingCopyRepository: LoadingCopyRepository by lazy {
        LoadingCopyRepository(
            defaultUrl = DEFAULT_LOADING_TIPS_URL,
            currentAppVersionCode = BuildConfig.VERSION_CODE,
            store = FileLoadingCopyStore(File(filesDir, LOADING_COPY_CACHE_FILE)),
            fetcher = HttpUrlConnectionLoadingCopyFetcher(),
            urlOverrideProvider = {
                if (BuildConfig.DEBUG) PlayerUiPreferences.getLoadingCopyOverrideUrl(this) else null
            },
            logSink = logSink,
        )
    }

    /**
     * 应用内更新协调器：默认主源为 release.arbaleast.top，支持 Debug 实时覆写、24h 冷却、
     * 清单/APK 多源降级、响应防劫持与 SHA-256 校验。
     */
    val appUpdateCoordinator: AppUpdateCoordinator by lazy {
        val mainHandler = Handler(Looper.getMainLooper())
        AppUpdateCoordinator(
            currentVersionCode = BuildConfig.VERSION_CODE,
            deviceSdk = Build.VERSION.SDK_INT,
            updatesDir = File(cacheDir, UPDATES_CACHE_DIR),
            httpClient = HttpUrlConnectionAppUpdateClient(),
            preferenceStore = object : AppUpdatePreferenceStore {
                override fun getLastUpdateCheckMs(): Long =
                    PlayerUiPreferences.getLastUpdateCheckMs(this@LiveTvApplication)

                override fun setLastUpdateCheckMs(timestampMs: Long) {
                    PlayerUiPreferences.setLastUpdateCheckMs(this@LiveTvApplication, timestampMs)
                }

                override fun getIgnoredUpdateVersionCode(): Int =
                    PlayerUiPreferences.getIgnoredUpdateVersionCode(this@LiveTvApplication)

                override fun setIgnoredUpdateVersionCode(versionCode: Int) {
                    PlayerUiPreferences.setIgnoredUpdateVersionCode(this@LiveTvApplication, versionCode)
                }

                override fun isAutoCheckUpdateEnabled(): Boolean =
                    PlayerUiPreferences.isAutoCheckUpdateEnabled(this@LiveTvApplication)
            },
            manifestUrlProvider = {
                val override = if (BuildConfig.DEBUG) {
                    PlayerUiPreferences.getUpdateManifestOverrideUrl(this)
                } else {
                    null
                }
                override?.takeIf { it.isNotBlank() } ?: DEFAULT_UPDATE_MANIFEST_URL
            },
            callbackExecutor = { task -> mainHandler.post(task) },
            logSink = logSink,
            isDebugBuild = BuildConfig.DEBUG,
        )
    }

    /** 读取 CCTV 静态目录；文件缺失或读取失败返回 null（该来源为空，不影响 MGTV）。 */
    private fun readCctvCatalogAsset(): String? = runCatching {
        assets.open(CCTV_CATALOG_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrNull()

    /** 读取 4K 轮播池资产；缺失返回 null（池为空，解析按失败处理）。 */
    private fun readCctv4kVodPoolAsset(): String? = runCatching {
        assets.open(CCTV_4K_VOD_POOL_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrNull()

    private companion object {
        const val CCTV_CATALOG_ASSET = "cctv_channels.json"
        const val CCTV_4K_VOD_POOL_ASSET = "cctv_4k_vod_pool.json"
        const val LOADING_COPY_CACHE_FILE = "loading_copy_cache.json"
        const val UPDATES_CACHE_DIR = "updates"
        const val DEFAULT_LOADING_TIPS_URL =
            "https://release.arbaleast.top/loading-tips.json"
        const val DEFAULT_UPDATE_MANIFEST_URL = ReleaseMirrorPolicy.PRIMARY_MANIFEST_URL
    }
}
