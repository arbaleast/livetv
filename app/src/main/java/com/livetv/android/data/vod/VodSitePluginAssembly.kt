package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfile
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistration
import com.livetv.android.domain.vod.VodSiteRegistry
import com.livetv.android.domain.vod.VodSourceAdapter
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** 构建期一次性产出的不可变站点元数据与注册表快照。 */
data class VodSiteWiringBundle(
    val plugins: List<VodSitePlugin>,
    val siteRegistry: VodSiteRegistry,
    val siteProfiles: Map<String, VodSiteProfile>,
    val policyRegistry: VodSiteProfileValidator.Registry,
)

/**
 * VOD 站源构建期单点插件装配器（纯 JVM，零 Android 依赖）。
 *
 * 1. 门禁过滤之前执行全量校验：`siteKey` 非空且全局唯一（含禁用插件）、
 *    `plugin.siteKey == plugin.registration().profile.siteKey`；
 * 2. 合并全站 `validatorRegistry` 与 `registration`，调用既有 [VodSiteRegistry.build]
 *    产出不可变 [VodSiteWiringBundle]；
 * 3. 对已启用站点按 `siteKey` 使用 `ConcurrentHashMap<String, FutureTask<VodSiteRuntime>>` +
 *    `putIfAbsent` 实现单飞懒加载（绝不在 Map 桶锁内执行 `createRuntime()`），首次产出时
 *    校验能力一致性；
 * 4. 门禁拦截先于懒加载：禁用或未知 `siteKey` 直接短路返回 `null`，绝不触碰 `runtimeCache`。
 */
class VodSitePluginAssembly private constructor(
    val bundle: VodSiteWiringBundle,
    private val pluginByKey: Map<String, VodSitePlugin>,
    private val deps: VodSitePluginDependencies,
    private val loaderFactory: ((VodSiteRegistration) -> VodCatalogLoader?)?,
) {
    val plugins: List<VodSitePlugin> get() = bundle.plugins
    val siteRegistry: VodSiteRegistry get() = bundle.siteRegistry
    val siteProfiles: Map<String, VodSiteProfile> get() = bundle.siteProfiles
    val policyRegistry: VodSiteProfileValidator.Registry get() = bundle.policyRegistry

    private val runtimeCache = ConcurrentHashMap<String, FutureTask<VodSiteRuntime>>()

    /** 按 siteKey 单飞懒获取或构建单站运行时；未启用或未知站点直接短路返回 null。 */
    fun runtime(siteKey: String): VodSiteRuntime? {
        if (!siteRegistry.isEnabled(siteKey)) return null
        val registration = siteRegistry.findBySiteKey(siteKey) ?: return null
        val plugin = pluginByKey[siteKey] ?: return null

        val existing = runtimeCache[siteKey]
        val task = if (existing != null) {
            existing
        } else {
            val created = FutureTask {
                val rt = if (loaderFactory != null) {
                    VodSiteRuntime(
                        catalogLoader = loaderFactory.invoke(registration),
                        sourceAdapter = null,
                    )
                } else {
                    plugin.createRuntime(deps).also { validateRuntimeCapabilities(registration, it) }
                }
                rt
            }
            val raced = runtimeCache.putIfAbsent(siteKey, created)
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
        } catch (e: ExecutionException) {
            runtimeCache.remove(siteKey, task)
            throw e.cause ?: e
        }
    }

    fun catalogLoaderFor(siteKey: String): VodCatalogLoader? = runtime(siteKey)?.catalogLoader

    fun catalogLoader(siteKey: String): VodCatalogLoader? = catalogLoaderFor(siteKey)

    fun sourceAdapterFor(siteKey: String): VodSourceAdapter? = runtime(siteKey)?.sourceAdapter

    fun sourceAdapter(siteKey: String): VodSourceAdapter? = sourceAdapterFor(siteKey)

    private fun validateRuntimeCapabilities(
        registration: VodSiteRegistration,
        runtime: VodSiteRuntime,
    ) {
        val caps = registration.capabilities
        val requiresCatalog = caps.categories || caps.search || caps.detail
        if (requiresCatalog) {
            checkNotNull(runtime.catalogLoader) {
                "VodSitePlugin(${registration.siteKey}) declares catalog/search/detail capability but catalogLoader is null"
            }
        }
        val requiresPlayback = caps.detail || caps.multiProvider || caps.lineSwitch
        if (requiresPlayback) {
            val adapter = checkNotNull(runtime.sourceAdapter) {
                "VodSitePlugin(${registration.siteKey}) declares playback capability but sourceAdapter is null"
            }
            check(adapter.siteKey == registration.siteKey) {
                "VodSitePlugin(${registration.siteKey}) sourceAdapter.siteKey mismatch: ${adapter.siteKey}"
            }
        }
    }

    companion object {
        /** 合并插件声明的所有策略校验项。 */
        fun mergePolicyRegistry(
            plugins: List<VodSitePlugin> = VodBuiltinSitePlugins.all,
        ): VodSiteProfileValidator.Registry {
            val empty = VodSiteProfileValidator.Registry(
                schemaVersions = emptySet(),
                parserVersions = emptySet(),
                pagingStrategies = emptySet(),
                mediaUrlPolicies = emptySet(),
                headerPolicies = emptySet(),
                imageUrlPolicies = emptySet(),
            )
            return plugins.fold(empty) { acc, plugin -> acc.merge(plugin.validatorRegistry()) }
        }

        /** 按插件列表顺序构建不可变装配结果；门禁过滤前即对全量插件做 siteKey 唯一性与一致性 fail-fast。 */
        fun build(
            plugins: List<VodSitePlugin> = VodBuiltinSitePlugins.all,
            gate: VodSiteGate = VodSiteGate.Closed,
            validatorRegistry: VodSiteProfileValidator.Registry? = null,
            deps: VodSitePluginDependencies = VodSitePluginDependencies(),
            loaderFactory: ((VodSiteRegistration) -> VodCatalogLoader?)? = null,
        ): VodSitePluginAssembly {
            val ordered = plugins.toList()
            val seenKeys = LinkedHashSet<String>()
            val profiles = LinkedHashMap<String, VodSiteProfile>()
            val pluginByKey = LinkedHashMap<String, VodSitePlugin>()
            val registrations = ArrayList<VodSiteRegistration>(ordered.size)

            for (plugin in ordered) {
                val key = plugin.siteKey
                require(key.isNotBlank()) { "VodSitePlugin siteKey must not be blank" }
                require(seenKeys.add(key)) { "Duplicate VodSitePlugin siteKey: $key" }
                val reg = plugin.registration()
                require(reg.profile.siteKey == key) {
                    "VodSitePlugin registration.profile.siteKey mismatch for $key: ${reg.profile.siteKey}"
                }
                profiles[key] = reg.profile
                pluginByKey[key] = plugin
                registrations.add(reg)
            }

            val mergedPolicies = mergePolicyRegistry(ordered)
            val effectiveValidator = validatorRegistry ?: mergedPolicies
            val registry = VodSiteRegistry.build(registrations, effectiveValidator, gate)

            val bundle = VodSiteWiringBundle(
                plugins = Collections.unmodifiableList(ordered),
                siteRegistry = registry,
                siteProfiles = Collections.unmodifiableMap(profiles),
                policyRegistry = mergedPolicies,
            )
            return VodSitePluginAssembly(
                bundle = bundle,
                pluginByKey = Collections.unmodifiableMap(pluginByKey),
                deps = deps,
                loaderFactory = loaderFactory,
            )
        }
    }
}
