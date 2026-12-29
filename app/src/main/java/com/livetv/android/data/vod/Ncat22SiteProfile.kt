package com.livetv.android.data.vod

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
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * ncat22 站点配置。
 *
 * 本对象只描述站点身份、能力、栏目、路径和端点策略，不发起网络请求。三项使用许可尚未闭合，
 * 门禁由外部 [com.livetv.android.domain.vod.VodSiteGate] 判定；开启前不得创建运行时加载器
 * 或展示入口。站点请求头只能发送到 `www.ncat22.com` 精确主机；播放期媒体头固定为空。
 */
object Ncat22SiteProfile {
    const val SITE_KEY: String = "ncat22"
    const val SITE_HOST: String = "www.ncat22.com"
    const val NORMALIZED_HOST: String = "https://www.ncat22.com"
    const val BASE_URL: String = NORMALIZED_HOST
    const val PARSER_VERSION: String = "ncat22-html-1"
    const val SCHEMA_VERSION: Int = 1

    const val PAGING_STRATEGY: String = "ncat22-single-page"
    const val MEDIA_URL_POLICY: String = "ncat22-media-https-safe"
    const val HEADER_POLICY: String = "ncat22-exact-site-host"
    const val IMAGE_URL_POLICY: String = "ncat22-poster-https-safe"

    const val CATEGORY_MOVIE: String = "movie"
    const val CATEGORY_TV: String = "tv"
    const val CATEGORY_ANIME: String = "anime"

    const val MOVIE_PATH: String = "/channel/1.html"
    const val TV_PATH: String = "/channel/2.html"
    const val ANIME_PATH: String = "/channel/3.html"
    const val EXCLUDED_CHANNEL_PATH: String = "/channel/4.html"

    const val DETAIL_PATH_PREFIX: String = "/detail/"
    const val PLAY_PATH_PREFIX: String = "/play/"
    const val SEARCH_PATH: String = "/search"
    const val SEARCH_KEYWORD_PARAM: String = "k"
    const val SEARCH_TOKEN_PARAM: String = "t"

    const val USER_AGENT_HEADER: String = "User-Agent"
    const val ACCEPT_ENCODING_HEADER: String = "Accept-Encoding"
    const val ACCEPT_ENCODING_GZIP: String = "gzip"

    /** 合成夹具与默认请求使用通用移动浏览器 UA，不含设备标识或凭据。 */
    const val DEFAULT_SITE_USER_AGENT: String =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36"

    val SUPPORTED_CONTENT_ENCODINGS: Set<String> = setOf("gzip", "identity")
    val REJECTED_CONTENT_ENCODINGS: Set<String> = setOf("zstd", "br", "deflate")

    /** 新站不得携带播放期媒体头；站点请求头也不能泄漏到媒体、密钥或分片请求。 */
    val PLAYBACK_MEDIA_HEADERS: Map<String, String> = emptyMap()

    val CATEGORY_PATHS: Map<String, String> = linkedMapOf(
        CATEGORY_MOVIE to MOVIE_PATH,
        CATEGORY_TV to TV_PATH,
        CATEGORY_ANIME to ANIME_PATH,
    )

    val CATEGORIES: List<VodCategory> = listOf(
        VodCategory(SITE_KEY, CATEGORY_MOVIE, "电影"),
        VodCategory(SITE_KEY, CATEGORY_TV, "电视剧"),
        VodCategory(SITE_KEY, CATEGORY_ANIME, "动漫"),
    )

    val CAPABILITIES: VodSiteCapabilities = VodSiteCapabilities(
        categories = true,
        paging = false,
        search = true,
        detail = true,
        detailSecondaryEpisodeFetch = false,
        multiProvider = true,
        lineSwitch = true,
    )

    val ENDPOINT: VodSiteEndpointConfig = VodSiteEndpointConfig(
        baseUrl = BASE_URL,
        categoryPaths = CATEGORY_PATHS,
        exactSiteHeaderHosts = setOf(SITE_HOST),
    )

    /** 内部稳定 ID 只允许单段 ASCII 字母、数字与下划线，避免路径分隔符和分隔歧义。 */
    private val ID_PATTERN: Regex = Regex("[A-Za-z0-9_]+")
    private val DETAIL_PATH_PATTERN: Regex = Regex("^/detail/([A-Za-z0-9_]+)\\.html$")
    private val PLAY_PATH_PATTERN: Regex =
        Regex("^/play/([A-Za-z0-9_]+)-([A-Za-z0-9_]+)-([A-Za-z0-9_]+)\\.html$")

    data class PlayPath(
        val vodId: String,
        val sourceId: String,
        val episodeId: String,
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

    /** 只登记本站声明的版本与策略标识；未知标识在注册表构建期 fail-fast。 */
    fun registry(): VodSiteProfileValidator.Registry = VodSiteProfileValidator.Registry(
        schemaVersions = setOf(SCHEMA_VERSION),
        parserVersions = setOf(PARSER_VERSION),
        pagingStrategies = setOf(PAGING_STRATEGY),
        mediaUrlPolicies = setOf(MEDIA_URL_POLICY),
        headerPolicies = setOf(HEADER_POLICY),
        imageUrlPolicies = setOf(IMAGE_URL_POLICY),
    )

    fun requireAcceptedProfile(): VodSiteProfile =
        VodSiteProfileValidator.requireAccepted(profile(), registry())

    fun isKnownCategory(categoryId: String): Boolean = categoryId in CATEGORY_PATHS

    fun isExcludedChannelPath(path: String): Boolean =
        path.trim().substringBefore('?').substringBefore('#') == EXCLUDED_CHANNEL_PATH

    fun categoryPath(categoryId: String): String =
        CATEGORY_PATHS[categoryId]
            ?: throw IllegalArgumentException("Unknown ncat22 category: $categoryId")

    fun isValidId(raw: String): Boolean = raw.isNotEmpty() && ID_PATTERN.matches(raw)

    fun detailPagePath(vodId: String): String {
        require(isValidId(vodId)) { "invalid vodId" }
        return "$DETAIL_PATH_PREFIX$vodId.html"
    }

    fun detailPageUrl(vodId: String): String = BASE_URL + detailPagePath(vodId)

    fun playPagePath(vodId: String, sourceId: String, episodeId: String): String {
        require(isValidId(vodId)) { "invalid vodId" }
        require(isValidId(sourceId)) { "invalid sourceId" }
        require(isValidId(episodeId)) { "invalid episodeId" }
        return "$PLAY_PATH_PREFIX$vodId-$sourceId-$episodeId.html"
    }

    fun playPageUrl(vodId: String, sourceId: String, episodeId: String): String =
        BASE_URL + playPagePath(vodId, sourceId, episodeId)

    /** 单页能力：栏目只存在首页，不生成任何分页路径。 */
    fun categoryPagePath(categoryId: String): String = categoryPath(categoryId)

    fun categoryPageUrl(categoryId: String): String = BASE_URL + categoryPagePath(categoryId)

    fun searchUrl(keyword: String, token: String? = null): String {
        require(keyword.isNotBlank()) { "keyword must not be blank" }
        val encodedKeyword = URLEncoder.encode(keyword.trim(), Charsets.UTF_8.name())
        val tokenPart = token
            ?.takeIf { it.isNotBlank() }
            ?.let { "&$SEARCH_TOKEN_PARAM=" + URLEncoder.encode(it.trim(), Charsets.UTF_8.name()) }
            .orEmpty()
        return "$BASE_URL$SEARCH_PATH?$SEARCH_KEYWORD_PARAM=$encodedKeyword$tokenPart"
    }

    /**
     * 从相对或同站绝对链接中提取规范详情路径。带查询参数、片段、用户信息或跨站绝对地址一律拒绝。
     */
    fun parseDetailPath(href: String?): String? {
        val path = normalizeSameSitePath(href) ?: return null
        val match = DETAIL_PATH_PATTERN.matchEntire(path) ?: return null
        val vodId = match.groupValues[1]
        if (!isValidId(vodId)) return null
        return detailPagePath(vodId)
    }

    /**
     * 从相对或同站绝对链接中提取稳定 `vodId`、`sourceId` 与 `episodeId`。
     * 结构不符或带查询/片段时不猜路径，直接返回 null。
     */
    fun parsePlayPath(href: String?): PlayPath? {
        val path = normalizeSameSitePath(href) ?: return null
        val match = PLAY_PATH_PATTERN.matchEntire(path) ?: return null
        val vodId = match.groupValues[1]
        val sourceId = match.groupValues[2]
        val episodeId = match.groupValues[3]
        if (!isValidId(vodId) || !isValidId(sourceId) || !isValidId(episodeId)) return null
        return PlayPath(vodId, sourceId, episodeId)
    }

    /** 站点请求头默认只保留 UA 与显式 gzip；Pinned 客户端会固定写入 gzip 与 Connection: close。 */
    fun defaultSiteHeaders(userAgent: String = DEFAULT_SITE_USER_AGENT): Map<String, String> {
        require(userAgent.isNotBlank()) { "userAgent must not be blank" }
        return linkedMapOf(
            USER_AGENT_HEADER to userAgent,
            ACCEPT_ENCODING_HEADER to ACCEPT_ENCODING_GZIP,
        )
    }

    /**
     * 构造六类请求策略。控制面四类允许受控跟随重定向，但每一跳重新执行 HTTPS、地址与站点
     * 精确主机校验；媒体与海报请求固定不携带站点请求头。
     */
    fun requestPolicies(
        siteHeaders: Map<String, String> = defaultSiteHeaders(),
    ): VodSiteRequestPolicies {
        fun control(stage: VodRequestStage): VodRequestPolicy = VodRequestPolicy(
            stage = stage,
            method = VodHttpMethod.GET,
            siteHeaders = siteHeaders,
            followRedirects = true,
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

    /** 构造待注册项；是否进入注册表完全由外部门禁决定，本对象不自动注册。 */
    fun createRegistration(
        siteHeaders: Map<String, String> = defaultSiteHeaders(),
        capabilities: VodSiteCapabilities = CAPABILITIES,
    ): VodSiteRegistration = VodSiteRegistration(
        profile = requireAcceptedProfile(),
        endpoint = ENDPOINT,
        requestPolicy = requestPolicies(siteHeaders),
        capabilities = capabilities,
    )

    /**
     * 控制面仅接受未编码、gzip 或 identity；多个编码中任一未知一律 fail-closed。
     * 传输层不得对这些拒绝值尝试解码。
     */
    fun isSupportedContentEncoding(headerValue: String?): Boolean {
        val normalized = headerValue?.trim()?.lowercase(Locale.US).orEmpty()
        if (normalized.isEmpty()) return true
        val encodings = normalized.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (encodings.isEmpty()) return true
        return encodings.all { it in SUPPORTED_CONTENT_ENCODINGS }
    }

    private fun normalizeSameSitePath(href: String?): String? {
        val raw = href?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val path = uri.rawPath ?: return null
        if (uri.isAbsolute) {
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            if (uri.host?.lowercase(Locale.US) != SITE_HOST) return null
            if (uri.port != -1 && uri.port != 443) return null
        } else if (uri.rawAuthority != null) {
            return null
        }
        return path
    }
}
