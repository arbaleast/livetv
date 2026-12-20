package com.livetv.android.ui.vod

import android.os.SystemClock
import com.livetv.android.data.vod.VodCatalogCoordinator
import com.livetv.android.data.vod.VodSessionCacheResolver
import com.livetv.android.data.vod.XingfanCatalogLoader
import com.livetv.android.data.vod.XingfanSiteProfile
import com.livetv.android.data.vod.XingfanSourceAdapter
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.vod.VodSourceResolver
import com.livetv.android.domain.vod.VodSiteProfileValidator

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
    const val POSTER_IO_THREADS: Int = 2

    /** 单张海报解码前的响应体上限，防止超大图拖垮低端机。 */
    const val POSTER_MAX_BYTES: Int = 2 * 1024 * 1024

    /** 海报每跳校验的重定向上限，超出视为失败并降级到占位图。 */
    const val POSTER_MAX_REDIRECTS: Int = 3

    /** 海报解码目标最大边长（像素），按 2 的幂采样。 */
    const val POSTER_TARGET_EDGE_PX: Int = 720

    /** 目录 / 详情内存协调器（进程内单例，L1 与 L2 共享快照）。 */
    val catalogCoordinator: VodCatalogCoordinator by lazy {
        VodCatalogCoordinator(maxPagesPerCategory = MAX_PAGES_PER_CATEGORY)
    }

    /** 目录 / 详情 HTML 取数（合成 fixture 可在单测注入）。 */
    val catalogLoader: XingfanCatalogLoader by lazy {
        XingfanCatalogLoader(logSink = NoOpLogSink)
    }

    /** 播放源解析器（无状态）。 */
    val sourceAdapter: XingfanSourceAdapter by lazy {
        XingfanSourceAdapter(logSink = NoOpLogSink)
    }

    /** 播放会话缓存解析器，单调时钟驱动 TTL/LRU。 */
    val sessionResolver: VodSourceResolver by lazy {
        VodSessionCacheResolver(
            adapter = sourceAdapter,
            clockMs = { SystemClock.elapsedRealtime() },
            ttlMs = SESSION_TTL_MS,
            maxEntries = SESSION_MAX_ENTRIES,
        )
    }

    /** 站点配置自带注册表：入口可见前先做 schema / 策略版本校验。 */
    val siteRegistry: VodSiteProfileValidator.Registry by lazy { XingfanSiteProfile.registry() }

    /** 站点配置是否通过校验，作为 VodEntryVisibilityPolicy 的 hasValidatedProfile 入参。 */
    fun hasValidatedProfile(): Boolean =
        VodSiteProfileValidator.validate(XingfanSiteProfile.profile(), siteRegistry) is
            VodSiteProfileValidator.Result.Accepted
}
