package com.livetv.android.data.vod.xifang

import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteCapabilities
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteProfile
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistration
import com.livetv.android.domain.vod.VodSiteRequestPolicies

/** xifang（稀饭影视）站点档案与统一请求策略。 */
object XifangSiteProfile {
    const val SITE_KEY: String = "xifang"
    const val SITE_HOST: String = "www.xifanys.com"
    const val NORMALIZED_HOST: String = "https://www.xifanys.com"
    const val PARSER_VERSION: String = "xifang-html-1"
    const val SCHEMA_VERSION: Int = 1

    const val PAGING_STRATEGY: String = "xifang-vodshow-page"
    const val MEDIA_URL_POLICY: String = "vod-https-safe"
    const val HEADER_POLICY: String = "vod-narrow-host"
    const val IMAGE_URL_POLICY: String = "vod-image-redirect-checked"

    const val CATEGORY_MOVIE: String = "dianying"
    const val CATEGORY_TV: String = "dianshiju"
    const val CATEGORY_VARIETY: String = "zongyi"
    const val CATEGORY_ANIME: String = "dongman"
    const val CATEGORY_SHORT: String = "duanju"

    val REDIRECT_ALLOWED_HOSTS: Set<String> = setOf(SITE_HOST)

    val CATEGORIES: List<VodCategory> = listOf(
        VodCategory(SITE_KEY, CATEGORY_MOVIE, "电影"),
        VodCategory(SITE_KEY, CATEGORY_TV, "电视剧"),
        VodCategory(SITE_KEY, CATEGORY_VARIETY, "综艺"),
        VodCategory(SITE_KEY, CATEGORY_ANIME, "动漫"),
        VodCategory(SITE_KEY, CATEGORY_SHORT, "短剧"),
    )

    val CAPABILITIES: VodSiteCapabilities = VodSiteCapabilities(
        categories = true,
        paging = true,
        search = true,
        detail = true,
        detailSecondaryEpisodeFetch = false,
        multiProvider = true,
        lineSwitch = true,
    )

    private val CATEGORY_PATHS: Map<String, String> = CATEGORIES.associate {
        it.categoryId to (XifangProtocol.categoryEntryUrl(it.categoryId) ?: NORMALIZED_HOST)
    }

    val ENDPOINT: VodSiteEndpointConfig = VodSiteEndpointConfig(
        baseUrl = NORMALIZED_HOST,
        categoryPaths = CATEGORY_PATHS,
        exactSiteHeaderHosts = setOf(SITE_HOST),
    )

    const val USER_AGENT_HEADER: String = "User-Agent"
    const val ACCEPT_HEADER: String = "Accept"
    const val ACCEPT_LANGUAGE_HEADER: String = "Accept-Language"
    const val DEFAULT_SITE_USER_AGENT: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    const val DEFAULT_SITE_ACCEPT: String = "text/html,application/xhtml+xml"
    const val DEFAULT_SITE_ACCEPT_LANGUAGE: String = "zh-CN,zh;q=0.9"

    fun defaultSiteHeaders(): Map<String, String> = linkedMapOf(
        USER_AGENT_HEADER to DEFAULT_SITE_USER_AGENT,
        ACCEPT_HEADER to DEFAULT_SITE_ACCEPT,
        ACCEPT_LANGUAGE_HEADER to DEFAULT_SITE_ACCEPT_LANGUAGE,
    )

    fun requestPolicies(
        siteHeaders: Map<String, String> = defaultSiteHeaders(),
    ): VodSiteRequestPolicies {
        fun control(stage: VodRequestStage): VodRequestPolicy = VodRequestPolicy(
            stage = stage,
            method = VodHttpMethod.GET,
            siteHeaders = siteHeaders,
            followRedirects = true,
            allowedRedirectHosts = REDIRECT_ALLOWED_HOSTS,
            siteKey = SITE_KEY,
        )
        return VodSiteRequestPolicies(
            catalog = control(VodRequestStage.CATALOG),
            detail = control(VodRequestStage.DETAIL),
            resolve = control(VodRequestStage.RESOLVE),
            playbackPage = control(VodRequestStage.PLAYBACK_PAGE),
            media = VodRequestPolicy(stage = VodRequestStage.MEDIA, siteKey = SITE_KEY),
            poster = VodRequestPolicy(stage = VodRequestStage.POSTER, siteKey = SITE_KEY),
        )
    }

    fun createRegistration(
        siteHeaders: Map<String, String> = defaultSiteHeaders(),
        capabilities: VodSiteCapabilities = CAPABILITIES,
    ): VodSiteRegistration = VodSiteRegistration(
        profile = VodSiteProfileValidator.requireAccepted(profile(), registry()),
        endpoint = ENDPOINT,
        requestPolicy = requestPolicies(siteHeaders),
        capabilities = capabilities,
    )

    fun profile(): VodSiteProfile = VodSiteProfile(
        schemaVersion = SCHEMA_VERSION,
        siteKey = SITE_KEY,
        normalizedHost = NORMALIZED_HOST,
        parserVersion = PARSER_VERSION,
        categories = CATEGORIES,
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

    fun isKnownCategory(categoryId: String): Boolean =
        CATEGORIES.any { it.categoryId == categoryId }

    fun pageUrl(categoryId: String, page: Int): String =
        XifangProtocol.categoryPageUrl(categoryId, page)
            ?: throw IllegalArgumentException("unknown category or page")

    fun searchPageUrl(query: String, page: Int): String =
        XifangProtocol.searchPageUrl(query, page)
            ?: throw IllegalArgumentException("invalid query or page")
}
