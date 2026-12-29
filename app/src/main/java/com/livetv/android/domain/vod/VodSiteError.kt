package com.livetv.android.domain.vod

import java.util.Locale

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

    /**
     * 指定阶段请求超时；单次波动不计入熔断失败率。
     *
     * [reason] 为可选的中性分类（连接、TLS 握手、读响应、总预算），用于区分超时来源；
     * 旧调用方只填 [stage] 时保持 null，兼容既有构造与匹配。
     */
    data class Timeout(
        val stage: VodRequestStage,
        val reason: String? = null,
    ) : VodSiteError {
        companion object {
            const val REASON_CONNECT: String = "connect"
            const val REASON_TLS_HANDSHAKE: String = "tls_handshake"
            const val REASON_READ: String = "read"
            const val REASON_TOTAL: String = "total"
            const val REASON_DNS: String = "dns"
        }
    }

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

/**
 * 媒体地址是否携带签名 / 临时鉴权信号（纯函数，无网络与平台依赖）。
 *
 * 播放层与编排层共用此判定，避免「默认恒真」与「仅看 URL 是否含 `?`」两套启发式分歧：
 * 覆盖签名或过期 query 参数、鉴权 Header，以及路径中的签名 / 令牌段。
 */
fun isSignedMediaSource(
    url: String?,
    headers: Map<String, String> = emptyMap(),
): Boolean {
    val signedHeaderKeys = setOf(
        "authorization",
        "cookie",
        "x-sign",
        "x-signature",
        "x-token",
        "x-auth",
        "x-auth-token",
        "x-access-token",
        "x-amz-signature",
    )
    if (headers.keys.any { it.lowercase(Locale.US) in signedHeaderKeys }) return true

    val raw = url ?: return false
    val lower = raw.lowercase(Locale.US)
    val pathMarkers = listOf(
        "/sign/",
        "/signed/",
        "/signature/",
        "/token/",
        "/auth/",
        "token=",
        "sign=",
        "sig=",
        "auth=",
    )
    if (pathMarkers.any { lower.contains(it) }) return true

    val query = raw.substringAfter('?', missingDelimiterValue = "").substringBefore('#')
    if (query.isEmpty()) return false
    val signedQueryKeys = setOf(
        "sign",
        "signature",
        "sig",
        "token",
        "auth",
        "authorization",
        "expires",
        "expire",
        "exp",
        "timestamp",
        "ts",
        "nonce",
        "auth_key",
        "access_key",
        "aksign",
        "sg",
        "tk2",
        "pm2",
        "gm",
        "pi",
        "tm",
    )
    return query.split('&').any { part ->
        part.substringBefore('=').lowercase(Locale.US) in signedQueryKeys
    }
}
