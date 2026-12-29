package com.livetv.android.data.vod.lxyy

import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteCapabilities
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteProfile
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistration
import com.livetv.android.domain.vod.VodSiteRequestPolicies

/** 洛雪站点档案与请求策略；不声明目录分类，搜索与详情经同一 API 主机。 */
object LxyySiteProfile {
    const val SITE_KEY: String = LxyyProtocol.SITE_KEY
    const val SITE_HOST: String = LxyyProtocol.SITE_HOST
    const val NORMALIZED_HOST: String = LxyyProtocol.NORMALIZED_HOST
    const val PARSER_VERSION: String = "lxyy-json-1"
    const val SCHEMA_VERSION: Int = 1

    const val PAGING_STRATEGY: String = "lxyy-single-page"
    const val MEDIA_URL_POLICY: String = "vod-https-safe"
    const val HEADER_POLICY: String = "vod-narrow-host"
    const val IMAGE_URL_POLICY: String = "vod-image-redirect-checked"

    val CAPABILITIES: VodSiteCapabilities = VodSiteCapabilities(
        categories = false,
        paging = false,
        search = true,
        detail = true,
        detailSecondaryEpisodeFetch = false,
        multiProvider = true,
        lineSwitch = true,
    )

    val ENDPOINT: VodSiteEndpointConfig = VodSiteEndpointConfig(
        baseUrl = NORMALIZED_HOST,
        categoryPaths = emptyMap(),
        exactSiteHeaderHosts = setOf(SITE_HOST),
    )

    const val USER_AGENT_HEADER: String = "User-Agent"
    const val ACCEPT_HEADER: String = "Accept"
    const val ACCEPT_LANGUAGE_HEADER: String = "Accept-Language"
    const val DEFAULT_SITE_USER_AGENT: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    const val DEFAULT_SITE_ACCEPT_LANGUAGE: String = "zh-CN,zh;q=0.9"

    fun apiHeaders(): Map<String, String> = linkedMapOf(
        USER_AGENT_HEADER to DEFAULT_SITE_USER_AGENT,
        ACCEPT_HEADER to "*/*",
        ACCEPT_LANGUAGE_HEADER to DEFAULT_SITE_ACCEPT_LANGUAGE,
    )

    fun requestPolicies(apiHeaders: Map<String, String> = apiHeaders()): VodSiteRequestPolicies {
        fun api(stage: VodRequestStage): VodRequestPolicy = VodRequestPolicy(
            stage = stage,
            method = VodHttpMethod.GET,
            siteHeaders = apiHeaders,
            followRedirects = false,
            allowedRedirectHosts = emptySet(),
            siteKey = SITE_KEY,
        )

        return VodSiteRequestPolicies(
            catalog = api(VodRequestStage.CATALOG),
            detail = api(VodRequestStage.DETAIL),
            resolve = api(VodRequestStage.RESOLVE),
            playbackPage = api(VodRequestStage.PLAYBACK_PAGE),
            media = VodRequestPolicy(stage = VodRequestStage.MEDIA, siteKey = SITE_KEY),
            poster = VodRequestPolicy(stage = VodRequestStage.POSTER, siteKey = SITE_KEY),
        )
    }

    fun createRegistration(
        apiHeaders: Map<String, String> = apiHeaders(),
        capabilities: VodSiteCapabilities = CAPABILITIES,
    ): VodSiteRegistration = VodSiteRegistration(
        profile = VodSiteProfileValidator.requireAccepted(profile(), registry()),
        endpoint = ENDPOINT,
        requestPolicy = requestPolicies(apiHeaders),
        capabilities = capabilities,
    )

    fun profile(): VodSiteProfile = VodSiteProfile(
        schemaVersion = SCHEMA_VERSION,
        siteKey = SITE_KEY,
        normalizedHost = NORMALIZED_HOST,
        parserVersion = PARSER_VERSION,
        categories = emptyList(),
        pagingStrategyId = PAGING_STRATEGY,
        mediaUrlPolicyId = MEDIA_URL_POLICY,
        headerPolicyId = HEADER_POLICY,
        imageUrlPolicyId = IMAGE_URL_POLICY,
    )

    fun registry(): VodSiteProfileValidator.Registry = VodSiteProfileValidator.Registry(
        schemaVersions = setOf(SCHEMA_VERSION),
        parserVersions = setOf(PARSER_VERSION),
        pagingStrategies = setOf(PAGING_STRATEGY),
        mediaUrlPolicies = setOf(MEDIA_URL_POLICY),
        headerPolicies = setOf(HEADER_POLICY),
        imageUrlPolicies = setOf(IMAGE_URL_POLICY),
    )
}
