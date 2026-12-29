package com.livetv.android.data.vod.jisuzhuiju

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

/** 极速追剧站点档案与请求策略。 */
object JisuzhuijuSiteProfile {
    const val SITE_KEY: String = "jisuzhuiju"
    const val SITE_HOST: String = "jisuzhuiju.com"
    const val NORMALIZED_HOST: String = "https://jisuzhuiju.com"
    const val PARSER_VERSION: String = "jisuzhuiju-html-1"
    const val SCHEMA_VERSION: Int = 1

    const val PAGING_STRATEGY: String = "jisuzhuiju-filter-page"
    const val MEDIA_URL_POLICY: String = "vod-https-safe"
    const val HEADER_POLICY: String = "vod-narrow-host"
    const val IMAGE_URL_POLICY: String = "vod-image-redirect-checked"

    const val CATEGORY_MOVIE: String = "dianying"
    const val CATEGORY_TV: String = "dianshiju"
    const val CATEGORY_ANIME: String = "dongman"
    const val CATEGORY_VARIETY: String = "zongyi"
    const val CATEGORY_SHORT: String = "duanju"

    val CATEGORIES: List<VodCategory> = listOf(
        VodCategory(SITE_KEY, CATEGORY_MOVIE, "电影"),
        VodCategory(SITE_KEY, CATEGORY_TV, "电视剧"),
        VodCategory(SITE_KEY, CATEGORY_ANIME, "动漫"),
        VodCategory(SITE_KEY, CATEGORY_VARIETY, "综艺"),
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
        it.categoryId to (JisuzhuijuProtocol.categoryEntryUrl(it.categoryId) ?: NORMALIZED_HOST)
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

    fun pageHeaders(): Map<String, String> = linkedMapOf(
        USER_AGENT_HEADER to DEFAULT_SITE_USER_AGENT,
        ACCEPT_HEADER to DEFAULT_SITE_ACCEPT,
        ACCEPT_LANGUAGE_HEADER to DEFAULT_SITE_ACCEPT_LANGUAGE,
    )

    fun apiHeaders(): Map<String, String> = linkedMapOf(
        USER_AGENT_HEADER to DEFAULT_SITE_USER_AGENT,
        ACCEPT_HEADER to "*/*",
        ACCEPT_LANGUAGE_HEADER to DEFAULT_SITE_ACCEPT_LANGUAGE,
    )

    fun requestPolicies(
        pageHeaders: Map<String, String> = pageHeaders(),
        apiHeaders: Map<String, String> = apiHeaders(),
    ): VodSiteRequestPolicies {
        fun control(stage: VodRequestStage, headers: Map<String, String>): VodRequestPolicy =
            VodRequestPolicy(
                stage = stage,
                method = VodHttpMethod.GET,
                siteHeaders = headers,
                followRedirects = false,
                allowedRedirectHosts = emptySet(),
                siteKey = SITE_KEY,
            )

        return VodSiteRequestPolicies(
            catalog = control(VodRequestStage.CATALOG, pageHeaders),
            detail = control(VodRequestStage.DETAIL, pageHeaders),
            resolve = control(VodRequestStage.RESOLVE, apiHeaders),
            playbackPage = control(VodRequestStage.PLAYBACK_PAGE, pageHeaders),
            media = VodRequestPolicy(stage = VodRequestStage.MEDIA, siteKey = SITE_KEY),
            poster = VodRequestPolicy(stage = VodRequestStage.POSTER, siteKey = SITE_KEY),
        )
    }

    fun createRegistration(
        pageHeaders: Map<String, String> = pageHeaders(),
        apiHeaders: Map<String, String> = apiHeaders(),
        capabilities: VodSiteCapabilities = CAPABILITIES,
    ): VodSiteRegistration = VodSiteRegistration(
        profile = VodSiteProfileValidator.requireAccepted(profile(), registry()),
        endpoint = ENDPOINT,
        requestPolicy = requestPolicies(pageHeaders, apiHeaders),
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
        JisuzhuijuProtocol.categoryPageUrl(categoryId, page)
            ?: throw IllegalArgumentException("unknown category or page")

    fun searchPageUrl(query: String, page: Int): String =
        JisuzhuijuProtocol.searchPageUrl(query, page)
            ?: throw IllegalArgumentException("invalid query or page")
}
