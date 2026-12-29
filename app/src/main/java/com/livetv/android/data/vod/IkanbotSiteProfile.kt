package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteCapabilities
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteProfile
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistration
import com.livetv.android.domain.vod.VodSiteRequestPolicies
import java.net.URLEncoder
import java.util.Locale

/**
 * ikanbot 站点配置（VOD 多站 A1-1）。
 *
 * 本对象只描述站点身份、能力、栏目与端点策略，不发起任何网络请求。站点请求头仅允许
 * 在 `CATALOG`、`DETAIL`、`RESOLVE`、`PLAYBACK_PAGE` 阶段发往精确域名白名单；`MEDIA`
 * 与 `POSTER` 固定不携带站点请求头，播放期媒体头固定为空。
 *
 * 控制面请求显式声明 `Accept-Encoding: gzip`。响应若声明 `zstd`、`br` 或 `deflate`，
 * 统一通过 [isSupportedContentEncoding] 返回 false，由 A1-2 传输层 fail closed，不尝试解码。
 */
object IkanbotSiteProfile {
    const val SITE_KEY: String = "ikanbot"
    const val SITE_HOST: String = "www2.ikanbot.com"
    const val NORMALIZED_HOST: String = "https://www2.ikanbot.com"
    const val BASE_URL: String = NORMALIZED_HOST
    const val PARSER_VERSION: String = "ikanbot-html-1"
    const val SCHEMA_VERSION: Int = 1

    /** 独立策略标识，不复用星帆语义策略 ID。 */
    const val PAGING_STRATEGY: String = "ikanbot-p-n-suffix"
    const val MEDIA_URL_POLICY: String = "ikanbot-media-https-safe"
    const val HEADER_POLICY: String = "ikanbot-exact-site-host"
    const val IMAGE_URL_POLICY: String = "ikanbot-poster-https-safe"

    const val CATEGORY_MOVIE: String = "movie"
    const val CATEGORY_TV: String = "tv"

    /** 文档冻结的栏目路径；实际 URL 由 [pageUrl] 与端点配置拼接。 */
    const val MOVIE_PATH: String = "/hot/index-movie-热门.html"
    const val TV_PATH: String = "/hot/index-tv-热门.html"
    const val DETAIL_PATH_PREFIX: String = "/play/"
    const val RESOLVE_PATH: String = "/api/getResN"

    /** 搜索路径与参数名；`/search?q=` 列表卡由 [IkanbotParser.parseSearchPage] 解析。 */
    const val SEARCH_PATH: String = "/search"
    const val SEARCH_QUERY_PARAM: String = "q"

    /// getResN 聚合响应在真实移动网络下可能超过默认 10 秒；30 秒保留明确超时兜底，避免详情页永久失败。
    const val RESOLVE_TIMEOUT_MS: Int = 30_000

    const val USER_AGENT_HEADER: String = "User-Agent"
    const val ACCEPT_ENCODING_HEADER: String = "Accept-Encoding"
    const val ACCEPT_ENCODING_GZIP: String = "gzip"

    /** 合成配置用通用桌面浏览器 UA；不包含设备标识、Cookie 或凭据。 */
    const val DEFAULT_SITE_USER_AGENT: String =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36"

    /** 播放期媒体头一律为空；站点请求头不得泄漏到媒体、密钥、分片或海报请求。 */
    val PLAYBACK_MEDIA_HEADERS: Map<String, String> = emptyMap()

    val SUPPORTED_CONTENT_ENCODINGS: Set<String> = setOf("gzip", "identity")
    val REJECTED_CONTENT_ENCODINGS: Set<String> = setOf("zstd", "br", "deflate")

    /**
     * 端点配置：baseUrl、栏目路径表与精确站点头主机白名单。
     *
     * 精确主机只用于 [com.livetv.android.domain.vod.VodRequestHeaderPolicy] 判定站点
     * 请求头，不作为媒体或海报请求的主机白名单。
     */
    val CATEGORY_PATHS: Map<String, String> = linkedMapOf(
        CATEGORY_MOVIE to MOVIE_PATH,
        CATEGORY_TV to TV_PATH,
    )

    val CATEGORIES: List<VodCategory> = listOf(
        VodCategory(SITE_KEY, CATEGORY_MOVIE, "电影"),
        VodCategory(SITE_KEY, CATEGORY_TV, "剧集"),
    )

    val CAPABILITIES: VodSiteCapabilities = VodSiteCapabilities(
        categories = true,
        paging = true,
        search = true,
        detail = true,
        detailSecondaryEpisodeFetch = true,
        multiProvider = true,
        lineSwitch = true,
    )

    val ENDPOINT: VodSiteEndpointConfig = VodSiteEndpointConfig(
        baseUrl = BASE_URL,
        categoryPaths = CATEGORY_PATHS,
        exactSiteHeaderHosts = setOf(SITE_HOST),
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

    /** 只登记 ikanbot 实际声明的版本与策略标识；未知标识必须 fail-fast。 */
    fun registry(): VodSiteProfileValidator.Registry = VodSiteProfileValidator.Registry(
        schemaVersions = setOf(SCHEMA_VERSION),
        parserVersions = setOf(PARSER_VERSION),
        pagingStrategies = setOf(PAGING_STRATEGY),
        mediaUrlPolicies = setOf(MEDIA_URL_POLICY),
        headerPolicies = setOf(HEADER_POLICY),
        imageUrlPolicies = setOf(IMAGE_URL_POLICY),
    )

    /** 启动/注册表构造期使用的强校验入口。 */
    fun requireAcceptedProfile(): VodSiteProfile =
        VodSiteProfileValidator.requireAccepted(profile(), registry())

    fun isKnownCategory(categoryId: String): Boolean = categoryId in CATEGORY_PATHS

    fun categoryPath(categoryId: String): String =
        CATEGORY_PATHS[categoryId]
            ?: throw IllegalArgumentException("Unknown ikanbot category: $categoryId")

    /** videoId 只允许作为路径单段使用，禁止分隔符、查询/片段标记、.. 与空白。 */
    fun isValidVideoId(videoId: String): Boolean {
        if (videoId.isBlank()) return false
        if (videoId.any { it.isWhitespace() }) return false
        if (videoId.contains('/') || videoId.contains('?') || videoId.contains('#') || videoId.contains("..")) {
            return false
        }
        return true
    }

    fun detailPagePath(videoId: String): String {
        require(isValidVideoId(videoId)) { "invalid videoId" }
        return "$DETAIL_PATH_PREFIX$videoId"
    }

    fun detailPageUrl(videoId: String): String = detailPagePath(videoId)

    /**
     * 栏目页 URL：首页为配置路径；后续页把 `.html` 替换为 `-p-N.html`。
     *
     * `pageCursor` 为不透明字符串，`null` 表示首页；解析/编码由 [IkanbotParser] 负责。
     */
    fun pageUrl(categoryId: String, pageCursor: String?): String {
        val path = categoryPath(categoryId)
        val page = IkanbotParser.decodePageCursor(pageCursor)
        val pagePath = if (page == 1) {
            path
        } else {
            require(path.endsWith(".html")) { "ikanbot category path must end with .html" }
            path.removeSuffix(".html") + "-p-$page.html"
        }
        return BASE_URL + pagePath
    }

    /** 按整数页码构造 URL；对外分页契约仍使用不透明 [VodCursorPageRequest] 游标。 */
    fun pageUrl(categoryId: String, page: Int): String =
        pageUrl(categoryId, IkanbotParser.encodePageCursor(page))

    /** 线路解析接口 URL：`GET /api/getResN?videoId=<id>&mtype=<1|2>`。 */
    fun resolveApiUrl(videoId: String, mType: Int): String {
        require(isValidVideoId(videoId)) { "invalid videoId" }
        require(mType == 1 || mType == 2) { "mType must be 1 or 2" }
        val encoded = URLEncoder.encode(videoId, Charsets.UTF_8.name())
        return "$BASE_URL$RESOLVE_PATH?videoId=$encoded&mtype=$mType"
    }

    /** 站点请求头默认集合：站点 UA 与显式 gzip 请求；探针未要求 Referer，故不预置。 */
    fun defaultSiteHeaders(userAgent: String = DEFAULT_SITE_USER_AGENT): Map<String, String> {
        require(userAgent.isNotBlank()) { "userAgent must not be blank" }
        return linkedMapOf(
            USER_AGENT_HEADER to userAgent,
            ACCEPT_ENCODING_HEADER to ACCEPT_ENCODING_GZIP,
        )
    }

    /** 构造六类请求策略；站点请求头进入 CATALOG/DETAIL/RESOLVE/PLAYBACK_PAGE，媒体与海报固定空表。 */
    fun requestPolicies(
        siteHeaders: Map<String, String> = defaultSiteHeaders(),
    ): VodSiteRequestPolicies {
        val catalog = VodRequestPolicy(
            stage = VodRequestStage.CATALOG,
            method = com.livetv.android.domain.vod.VodHttpMethod.GET,
            siteHeaders = siteHeaders,
            siteKey = SITE_KEY,
        )
        val detail = VodRequestPolicy(
            stage = VodRequestStage.DETAIL,
            method = com.livetv.android.domain.vod.VodHttpMethod.GET,
            siteHeaders = siteHeaders,
            siteKey = SITE_KEY,
        )
        val resolve = VodRequestPolicy(
            stage = VodRequestStage.RESOLVE,
            method = com.livetv.android.domain.vod.VodHttpMethod.GET,
            siteHeaders = siteHeaders,
            // getResN 响应较大且上游偶发慢响应；10 秒超时会导致详情已出但线路永久失败。
            timeoutMs = RESOLVE_TIMEOUT_MS,
            siteKey = SITE_KEY,
        )
        return VodSiteRequestPolicies(
            catalog = catalog,
            detail = detail,
            resolve = resolve,
            playbackPage = VodRequestPolicy(
                stage = VodRequestStage.PLAYBACK_PAGE,
                method = com.livetv.android.domain.vod.VodHttpMethod.GET,
                siteHeaders = siteHeaders,
                siteKey = SITE_KEY,
            ),
            media = VodRequestPolicy(stage = VodRequestStage.MEDIA, siteKey = SITE_KEY),
            poster = VodRequestPolicy(stage = VodRequestStage.POSTER, siteKey = SITE_KEY),
        )
    }

    /** 构造待注册项；不自动加入注册表，是否启用只由外部 VodSiteGate 决定。 */
    fun createRegistration(
        siteHeaders: Map<String, String> = defaultSiteHeaders(),
        capabilities: VodSiteCapabilities = CAPABILITIES,
    ): VodSiteRegistration = VodSiteRegistration(
        profile = requireAcceptedProfile(),
        endpoint = ENDPOINT,
        requestPolicy = requestPolicies(siteHeaders),
        capabilities = capabilities,
    )

    fun registration(): VodSiteRegistration = createRegistration()

    /**
     * 响应 `Content-Encoding` 校验。空值/identity 与 gzip 允许；
     * `zstd`、`br`、`deflate` 及任何未列入允许集的值返回 false（fail closed）。
     */
    fun isSupportedContentEncoding(headerValue: String?): Boolean {
        val normalized = headerValue?.trim()?.lowercase(Locale.US).orEmpty()
        if (normalized.isEmpty()) return true
        val encodings = normalized.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (encodings.isEmpty()) return true
        return encodings.all { it in SUPPORTED_CONTENT_ENCODINGS }
    }
}
