package com.livetv.android.domain.vod

/**
 * 站点配置校验（P2 冻结，纯 Kotlin）。
 *
 * 启动从 assets 读取版本化配置后做 schema 校验：必填字段齐全，schemaVersion、
 * parserVersion 与四类策略 ID 都在已注册集合内。未知版本或任一未知策略 ID 一律拒绝，
 * 不让配置进入目录。已知旧版本仅在显式声明兼容时允许加载。
 */
object VodSiteProfileValidator {

    /** 校验通过的条件集合，由调用方按当前 APK 内建解析器与策略注册表提供。 */
    data class Registry(
        val schemaVersions: Set<Int>,
        val parserVersions: Set<String>,
        val pagingStrategies: Set<String>,
        val mediaUrlPolicies: Set<String>,
        val headerPolicies: Set<String>,
        val imageUrlPolicies: Set<String>,
        /** 已知但仍兼容的旧 schemaVersion 集合；不在注册表又不在此集合即拒绝。 */
        val compatibleLegacySchemaVersions: Set<Int> = emptySet(),
    ) {
        /** 合入另一站的策略集合；重复项取并集，用于构建全站统一校验注册表。 */
        fun merge(other: Registry): Registry = Registry(
            schemaVersions = schemaVersions + other.schemaVersions,
            parserVersions = parserVersions + other.parserVersions,
            pagingStrategies = pagingStrategies + other.pagingStrategies,
            mediaUrlPolicies = mediaUrlPolicies + other.mediaUrlPolicies,
            headerPolicies = headerPolicies + other.headerPolicies,
            imageUrlPolicies = imageUrlPolicies + other.imageUrlPolicies,
            compatibleLegacySchemaVersions = compatibleLegacySchemaVersions + other.compatibleLegacySchemaVersions,
        )
    }

    /** 校验结果。拒绝时给出稳定的原因码，便于日志与单测断言。 */
    sealed interface Result {
        data object Accepted : Result
        data class Rejected(val reason: String) : Result
    }

    fun validate(profile: VodSiteProfile, registry: Registry): Result {
        if (profile.siteKey.isBlank()) return Result.Rejected("siteKey blank")
        if (profile.normalizedHost.isBlank()) return Result.Rejected("normalizedHost blank")
        if (profile.parserVersion.isBlank()) return Result.Rejected("parserVersion blank")

        val schemaOk = profile.schemaVersion in registry.schemaVersions ||
            profile.schemaVersion in registry.compatibleLegacySchemaVersions
        if (!schemaOk) return Result.Rejected("schemaVersion ${profile.schemaVersion}")
        if (profile.parserVersion !in registry.parserVersions) {
            return Result.Rejected("parserVersion ${profile.parserVersion}")
        }
        if (profile.pagingStrategyId !in registry.pagingStrategies) {
            return Result.Rejected("pagingStrategyId ${profile.pagingStrategyId}")
        }
        if (profile.mediaUrlPolicyId !in registry.mediaUrlPolicies) {
            return Result.Rejected("mediaUrlPolicyId ${profile.mediaUrlPolicyId}")
        }
        if (profile.headerPolicyId !in registry.headerPolicies) {
            return Result.Rejected("headerPolicyId ${profile.headerPolicyId}")
        }
        if (profile.imageUrlPolicyId !in registry.imageUrlPolicies) {
            return Result.Rejected("imageUrlPolicyId ${profile.imageUrlPolicyId}")
        }
        return Result.Accepted
    }

    /** 校验失败时抛出异常的类型；用于启动/注册表构建期 fail-fast。 */
    class RejectedException(val reason: String) : IllegalArgumentException("VodSiteProfile rejected: $reason")

    /**
     * 严格校验：未登记的新 parserVersion 或任一策略 ID 立即抛错，禁止回退星帆策略。
     */
    fun requireAccepted(profile: VodSiteProfile, registry: Registry): VodSiteProfile =
        when (val result = validate(profile, registry)) {
            Result.Accepted -> profile
            is Result.Rejected -> throw RejectedException(result.reason)
        }

    fun requireAllAccepted(
        profiles: List<VodSiteProfile>,
        registry: Registry,
    ): List<VodSiteProfile> = profiles.map { requireAccepted(it, registry) }
}
