package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistration
import com.livetv.android.domain.vod.VodSourceAdapter

/**
 * 站点插件构建期注入的纯 JVM 依赖。
 *
 * 严禁暴露具体客户端类（如 `PinnedHttp1ControlClient`）、Android `Context` 或站点专属类型；
 * 站点专属测试接缝（如 `PomoSecondaryScheduler`）保留在对应 `*SitePlugin` 构造默认参数上。
 */
data class VodSitePluginDependencies(
    val httpFetcher: VodControlHttpFetcher = PinnedHttp1ControlClient(),
    val clockMs: () -> Long = System::currentTimeMillis,
)

/**
 * 单个站点一次实例化产出的运行时实例对。
 *
 * 契约要求：
 * 1. **线程安全与并发重入**：内部实现必须支持多线程并发访问（允许锁保护的 `MutableMap`、
 *    `ConcurrentHashMap`、原子引用或不可变快照，保留 Pomo 既有同步模型）。
 * 2. **有界内存**：内部缓存与内存索引（如 ikanbot 解析缓存、pomo `fengbao` 内存索引）
 *    必须有明确的容量上限或 TTL 上限，避免进程长驻无限增长。
 * 3. **轻量纯内存构造**：`VodSitePlugin.createRuntime()` 严禁执行任何网络/磁盘 IO，
 *    也严禁递归回调 [VodSitePluginAssembly]。
 */
data class VodSiteRuntime(
    val catalogLoader: VodCatalogLoader? = null,
    val sourceAdapter: VodSourceAdapter? = null,
)

/**
 * VOD 站源单点插件契约（纯 JVM，零 Android / Media3 依赖）。
 *
 * 仅声明永久持久化主键 `siteKey`、站点注册信息、策略校验表与运行时工厂；
 * 默认优先级由 [VodBuiltinSitePlugins] 列表顺序决定，生产门禁白名单由宿主装配层集中管理，
 * 严禁在插件接口中声明 `priority` 或生产门禁开关。
 */
interface VodSitePlugin {
    val siteKey: String
    fun registration(): VodSiteRegistration
    fun validatorRegistry(): VodSiteProfileValidator.Registry
    fun createRuntime(deps: VodSitePluginDependencies): VodSiteRuntime
}
