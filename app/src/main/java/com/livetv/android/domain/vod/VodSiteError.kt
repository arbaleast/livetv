package com.livetv.android.domain.vod

/**
 * 多站 VOD 请求阶段与脱敏错误枚举（纯 Kotlin）。
 *
 * 错误只在领域/数据边界内部流转，不把上游响应体、URL 或站点异常文本直接透传到 UI。
 */
enum class VodRequestStage {
    CATALOG,
    DETAIL,
    RESOLVE,
    PLAYBACK_PAGE,
    MEDIA,
    POSTER,
}

sealed interface VodSiteError {
    /** 无网络或连接失败，不计入熔断失败率。 */
    data object NetworkUnavailable : VodSiteError

    /** 指定阶段请求超时；单次波动不计入熔断失败率。 */
    data class Timeout(val stage: VodRequestStage) : VodSiteError

    /** 指定阶段返回非 2xx。 */
    data class HttpStatus(val code: Int, val stage: VodRequestStage) : VodSiteError

    /** TLS 失败或地址安全策略拒绝；不重试。 */
    data class TlsOrSafetyReject(val reason: String) : VodSiteError

    /** 页面结构或响应缺少必需字段，不得用默认值掩盖。 */
    data class ContractMismatch(
        val stage: VodRequestStage,
        val missingField: String,
    ) : VodSiteError

    /** 上游地区或角色校验拒绝。 */
    data object GeoOrRoleBlocked : VodSiteError

    /** 签名地址过期或被鉴权拒绝，重取预算内允许重新解析一次。 */
    data object SignedUrlExpired : VodSiteError

    /** 聚合匹配存在多个候选，需要人工选择。 */
    data class AmbiguousMatch(val candidateCount: Int) : VodSiteError

    /** 聚合来源没有可信匹配。 */
    data object NoTrustedMatch : VodSiteError

    /** 所有来源都没有可用线路。 */
    data object EmptyPlayableSources : VodSiteError
}

/**
 * 403 双义分类。
 *
 * 仅 `MEDIA` 阶段且当前地址为签名地址、尚未重取过时返回 [VodSiteError.SignedUrlExpired]，
 * 提示调用方在重取预算（1 次）内重新解析播放页或解析接口；其余 `MEDIA` 403 归为
 * [VodSiteError.GeoOrRoleBlocked]，非媒体阶段返回 [VodSiteError.HttpStatus]。
 */
fun classifyHttp403(
    stage: VodRequestStage,
    isSignedUrl: Boolean,
    alreadyRefetched: Boolean,
): VodSiteError {
    if (stage == VodRequestStage.MEDIA && isSignedUrl && !alreadyRefetched) {
        return VodSiteError.SignedUrlExpired
    }
    if (stage == VodRequestStage.MEDIA) {
        return VodSiteError.GeoOrRoleBlocked
    }
    return VodSiteError.HttpStatus(403, stage)
}
