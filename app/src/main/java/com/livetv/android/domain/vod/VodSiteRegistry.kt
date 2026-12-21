package com.livetv.android.domain.vod

import java.util.Collections

/** 站点门禁：未授权的站点不会进入运行时注册表。 */
fun interface VodSiteGate {
    fun isEnabled(siteKey: String): Boolean

    /** 便捷重载，默认仅按站点 key 判断。 */
    fun isEnabled(registration: VodSiteRegistration): Boolean = isEnabled(registration.siteKey)

    companion object {
        /** 构建期默认关闭：未显式授权的站点一律不加载。 */
        val Closed: VodSiteGate = VodSiteGate { false }
    }
}

/**
 * 单个启用的站点注册项。A0-1 先固定配置/策略/能力契约，加载器与适配器在后续阶段接入。
 */
data class VodSiteRegistration(
    val profile: VodSiteProfile,
    val endpoint: VodSiteEndpointConfig,
    val requestPolicy: VodSiteRequestPolicies = VodSiteRequestPolicies(),
    val capabilities: VodSiteCapabilities = VodSiteCapabilities(),
) {
    val siteKey: String
        get() = profile.siteKey
}

/**
 * 构建期一次性构造的不可变站点注册表。
 *
 * 门禁拒绝的站点不进入 [enabledSites]；启用的站点必须通过 [VodSiteProfileValidator]
 * 的注册表校验，未知 parser/policy 会在构建期失败，不回退到星帆策略。
 */
class VodSiteRegistry private constructor(
    enabled: List<VodSiteRegistration>,
    byKey: Map<String, VodSiteRegistration>,
) {
    val enabledSites: List<VodSiteRegistration> =
        Collections.unmodifiableList(ArrayList(enabled))

    private val sitesByKey: Map<String, VodSiteRegistration> =
        Collections.unmodifiableMap(LinkedHashMap(byKey))

    fun findBySiteKey(siteKey: String): VodSiteRegistration? = sitesByKey[siteKey]

    fun isEnabled(siteKey: String): Boolean = sitesByKey.containsKey(siteKey)

    companion object {
        /**
         * 按门禁过滤并校验后构造注册表。
         *
         * 默认门禁为关闭；调用方需显式注入本地授权/许可判定。
         */
        fun build(
            registrations: List<VodSiteRegistration>,
            validatorRegistry: VodSiteProfileValidator.Registry,
            gate: VodSiteGate = VodSiteGate.Closed,
        ): VodSiteRegistry {
            val enabled = ArrayList<VodSiteRegistration>(registrations.size)
            val byKey = LinkedHashMap<String, VodSiteRegistration>()
            for (registration in registrations) {
                if (!gate.isEnabled(registration.siteKey)) continue
                val siteKey = registration.siteKey
                require(byKey.put(siteKey, registration) == null) {
                    "Duplicate enabled Vod siteKey: $siteKey"
                }
                VodSiteProfileValidator.requireAccepted(registration.profile, validatorRegistry)
                enabled.add(registration)
            }
            return VodSiteRegistry(enabled, byKey)
        }
    }
}
