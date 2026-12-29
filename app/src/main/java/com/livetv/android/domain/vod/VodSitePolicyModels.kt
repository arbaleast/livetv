package com.livetv.android.domain.vod

import com.livetv.android.domain.stream.HeaderHostPolicy
import java.util.Locale

/** 新版站点能力声明；缺项按不支持处理，不做静默降级。 */
data class VodSiteCapabilities(
    val categories: Boolean = false,
    val paging: Boolean = false,
    val search: Boolean = false,
    val detail: Boolean = false,
    val detailSecondaryEpisodeFetch: Boolean = false,
    val multiProvider: Boolean = false,
    val lineSwitch: Boolean = false,
)

/**
 * 外置站点端点配置。
 *
 * `exactSiteHeaderHosts` 是允许携带站点请求头的精确主机名集合；不是后缀/通配符规则，
 * 也不复用作媒体头白名单。媒体与海报阶段始终清空站点请求头。
 */
data class VodSiteEndpointConfig(
    val baseUrl: String,
    val categoryPaths: Map<String, String> = emptyMap(),
    val exactSiteHeaderHosts: Set<String> = emptySet(),
)

/** 请求方法；A0-1 只固定数据模型，后续 HTTP 实现按策略分派。 */
enum class VodHttpMethod {
    GET,
    POST,
}

/**
 * 单个请求阶段的纯数据策略。
 *
 * 六类阶段各自配置请求头、重定向、超时与响应体上限；站点请求头只允许按精确域名匹配。
 */
data class VodRequestPolicy(
    val stage: VodRequestStage,
    val method: VodHttpMethod = VodHttpMethod.GET,
    val siteHeaders: Map<String, String> = emptyMap(),
    val followRedirects: Boolean = false,
    /** 非空时只允许重定向到这些精确 HTTPS 主机；空集保持既有的逐跳安全校验语义。 */
    val allowedRedirectHosts: Set<String> = emptySet(),
    val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
    /** 可选站点标识，仅用于脱敏诊断；为空时诊断侧回退 hostClass。 */
    val siteKey: String? = null,
) {
    init {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
    }

    /** 别名，便于调用方按通用请求头语义读取；值仍是该阶段的站点请求头。 */
    val headers: Map<String, String>
        get() = siteHeaders

    companion object {
        const val DEFAULT_TIMEOUT_MS = 8_000
        const val DEFAULT_MAX_RESPONSE_BYTES = 2L * 1024 * 1024
    }
}

/**
 * 六类请求策略的不可变集合。
 *
 * `MEDIA` 与 `POSTER` 阶段禁止预置站点请求头；即便调用方绕过本容器直接构造策略，
 * [VodRequestHeaderPolicy] 也会强制清空这两个阶段的请求头。
 */
data class VodSiteRequestPolicies(
    val catalog: VodRequestPolicy = VodRequestPolicy(VodRequestStage.CATALOG),
    val detail: VodRequestPolicy = VodRequestPolicy(VodRequestStage.DETAIL),
    val resolve: VodRequestPolicy = VodRequestPolicy(VodRequestStage.RESOLVE),
    val playbackPage: VodRequestPolicy = VodRequestPolicy(VodRequestStage.PLAYBACK_PAGE),
    val media: VodRequestPolicy = VodRequestPolicy(VodRequestStage.MEDIA),
    val poster: VodRequestPolicy = VodRequestPolicy(VodRequestStage.POSTER),
) {
    init {
        require(catalog.stage == VodRequestStage.CATALOG) { "catalog policy stage mismatch" }
        require(detail.stage == VodRequestStage.DETAIL) { "detail policy stage mismatch" }
        require(resolve.stage == VodRequestStage.RESOLVE) { "resolve policy stage mismatch" }
        require(playbackPage.stage == VodRequestStage.PLAYBACK_PAGE) { "playbackPage policy stage mismatch" }
        require(media.stage == VodRequestStage.MEDIA) { "media policy stage mismatch" }
        require(poster.stage == VodRequestStage.POSTER) { "poster policy stage mismatch" }
        require(media.siteHeaders.isEmpty()) { "MEDIA request policy must not carry site headers" }
        require(poster.siteHeaders.isEmpty()) { "POSTER request policy must not carry site headers" }
    }

    val all: List<VodRequestPolicy>
        get() = listOf(catalog, detail, resolve, playbackPage, media, poster)

    fun policyFor(stage: VodRequestStage): VodRequestPolicy = when (stage) {
        VodRequestStage.CATALOG -> catalog
        VodRequestStage.DETAIL -> detail
        VodRequestStage.RESOLVE -> resolve
        VodRequestStage.PLAYBACK_PAGE -> playbackPage
        VodRequestStage.MEDIA -> media
        VodRequestStage.POSTER -> poster
    }
}

/**
 * 站点请求头过滤。
 *
 * - 仅当 URL 主机名与端点配置中的精确域名集合完全一致时返回站点请求头；
 * - 不接受后缀、通配符或前导点规则，防止跨子域泄漏站点 Cookie/Referer；
 * - `MEDIA` 与 `POSTER` 阶段无条件返回空表，播放期媒体头不能复用站点头。
 */
object VodRequestHeaderPolicy {
    fun headersFor(
        policy: VodRequestPolicy,
        endpoint: VodSiteEndpointConfig,
        url: String,
    ): Map<String, String> {
        if (policy.stage == VodRequestStage.MEDIA || policy.stage == VodRequestStage.POSTER) {
            return emptyMap()
        }
        if (policy.siteHeaders.isEmpty()) return emptyMap()
        val host = normalizeHost(HeaderHostPolicy.extractHost(url) ?: return emptyMap())
        if (host.isEmpty()) return emptyMap()
        val allowedHosts = endpoint.exactSiteHeaderHosts.mapNotNull(::normalizeExactHost).toSet()
        return if (host in allowedHosts) policy.siteHeaders else emptyMap()
    }

    fun headersFor(
        policies: VodSiteRequestPolicies,
        endpoint: VodSiteEndpointConfig,
        url: String,
        stage: VodRequestStage,
    ): Map<String, String> = headersFor(policies.policyFor(stage), endpoint, url)

    private fun normalizeHost(raw: String): String =
        raw.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.US)

    private fun normalizeExactHost(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || '*' in trimmed) return null
        val normalized = normalizeHost(trimmed)
        if (normalized.isEmpty() || normalized.startsWith('.') || '/' in normalized || '@' in normalized) {
            return null
        }
        return normalized
    }
}
