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

/**
 * xingfan.cc 站点配置（方案 B V1，P5-2A-1）。
 *
 * 只描述站点身份、栏目与解析契约，不写死任何具体播放 CDN 域名。播放地址一律经
 * [com.livetv.android.domain.vod.VodUrlSafetyPolicy] 逐条校验，签名组与挑战路径由
 * [com.livetv.android.domain.vod.XingfanParser] 按线路字段过滤。
 *
 * 域名与解析端点均为已闭合调研实证结论：目标站 xingfan.cc 四栏目同模板；原生合法
 * 解析路径为 new.playerla.com/api/hub/resolve，cleanUrl 指回 back.playerla.com 挑战
 * 路径不作首选。
 */
object XingfanSiteProfile {
    const val SITE_KEY: String = "xingfan"
    const val SITE_HOST: String = "www.xingfan.cc"
    const val NORMALIZED_HOST: String = "https://www.xingfan.cc"
    const val RESOLVE_ENDPOINT: String = "https://new.playerla.com/api/hub/resolve"
    const val PARSER_VERSION: String = "xingfan-html-1"
    const val SCHEMA_VERSION: Int = 1

    const val PAGING_STRATEGY: String = "xingfan-index-n"
    const val MEDIA_URL_POLICY: String = "vod-https-safe"
    const val HEADER_POLICY: String = "vod-narrow-host"
    const val IMAGE_URL_POLICY: String = "vod-image-redirect-checked"

    const val CATEGORY_TV: String = "dianshiju"
    const val CATEGORY_MOVIE: String = "dianying"
    const val CATEGORY_ANIME: String = "dongman"
    const val CATEGORY_VARIETY: String = "zongyi"

    /** 需要客户端执行 JS 换取 token 的签名组；线路过滤只认解包后的签名字段，组名仅作说明。 */
    val SIGNATURE_GROUP_NAMES: Set<String> = setOf(
        "xiguam3u8", "modum3u8", "bfzym3u8", "dyttm3u8", "qsvip",
    )

    /** 挑战路径所在主机，指向该主机的 cleanUrl 一律不作首选。 */
    const val CHALLENGE_HOST: String = "back.playerla.com"
    const val BARE_HOST: String = "xingfan.cc"

    /** 控制面重定向只允许这些精确 HTTPS 主机，避免被带到挑战页或外部站点。 */
    val REDIRECT_ALLOWED_HOSTS: Set<String> = setOf(SITE_HOST, BARE_HOST, "new.playerla.com")

    val CATEGORIES: List<VodCategory> = listOf(
        VodCategory(SITE_KEY, CATEGORY_TV, "电视剧"),
        VodCategory(SITE_KEY, CATEGORY_MOVIE, "电影"),
        VodCategory(SITE_KEY, CATEGORY_ANIME, "动漫"),
        VodCategory(SITE_KEY, CATEGORY_VARIETY, "综艺"),
    )

    /** 既有单站能力：保留 xingfan 的播放期媒体头兼容标识，不扩散到新站。 */
    val CAPABILITIES: VodSiteCapabilities = VodSiteCapabilities(
        categories = true,
        paging = true,
        search = true,
        detail = true,
        detailSecondaryEpisodeFetch = false,
        multiProvider = true,
        lineSwitch = true,
    )

    private val CATEGORY_PATHS: Map<String, String> = CATEGORIES.associate { it.categoryId to "/${it.categoryId}" }

    val ENDPOINT: VodSiteEndpointConfig = VodSiteEndpointConfig(
        baseUrl = NORMALIZED_HOST,
        categoryPaths = CATEGORY_PATHS,
        exactSiteHeaderHosts = setOf(SITE_HOST),
    )

    fun defaultSiteHeaders(userAgent: String = DEFAULT_SITE_USER_AGENT): Map<String, String> =
        linkedMapOf(USER_AGENT_HEADER to userAgent, ACCEPT_ENCODING_HEADER to ACCEPT_ENCODING_GZIP)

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

    /** A0-2b：与三站同构的注册项；是否进入运行时注册表仍由 VodSiteGate 决定。 */
    fun createRegistration(
        siteHeaders: Map<String, String> = defaultSiteHeaders(),
        capabilities: VodSiteCapabilities = CAPABILITIES,
    ): VodSiteRegistration = VodSiteRegistration(
        profile = VodSiteProfileValidator.requireAccepted(profile(), registry()),
        endpoint = ENDPOINT,
        requestPolicy = requestPolicies(siteHeaders),
        capabilities = capabilities,
    )

    const val USER_AGENT_HEADER: String = "User-Agent"
    const val ACCEPT_ENCODING_HEADER: String = "Accept-Encoding"
    const val ACCEPT_ENCODING_GZIP: String = "gzip"
    const val DEFAULT_SITE_USER_AGENT: String =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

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

    /** 站点自带策略注册表：只登记本解析器实际支持的版本与策略 ID。 */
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

    /** 分类首页：/&lt;栏目&gt;/。 */
    fun categoryFirstPageUrl(categoryId: String): String =
        "$NORMALIZED_HOST/$categoryId/"

    /** 第 page 页：首页为分类根路径，其余为 /&lt;栏目&gt;/index-N.html（N 从 2 起）。 */
    fun pageUrl(categoryId: String, page: Int): String {
        require(page >= 1) { "page must be >= 1" }
        return if (page == 1) categoryFirstPageUrl(categoryId)
        else "$NORMALIZED_HOST/$categoryId/index-$page.html"
    }

    /**
     * 站内搜索页 URL：
     * - 第 1 页：`GET /search/?wd=<UTF-8 百分号编码关键词>`；
     * - 第 N 页（N >= 2）：路径分页 `/search/<UTF-8 百分号编码关键词>-<N>.html`
     *   （服务端忽略 `?page=N` 查询参数，路径段额外转义 `/` 与 `-` 避免破坏分页分隔符）。
     */
    fun searchPageUrl(query: String, page: Int): String {
        require(page >= 1) { "page must be >= 1" }
        val normalized = query.trim()
        require(normalized.isNotEmpty()) { "query must not be blank" }
        return if (page == 1) {
            "$NORMALIZED_HOST/search/?wd=${percentEncodeUtf8(normalized, encodeHyphen = false)}"
        } else {
            "$NORMALIZED_HOST/search/${percentEncodeUtf8(normalized, encodeHyphen = true)}-$page.html"
        }
    }

    /** 标准 RFC 3986 UTF-8 百分号编码（空格编码为 %20，路径段模式额外编码 `-` 为 %2D）。 */
    internal fun percentEncodeUtf8(value: String, encodeHyphen: Boolean): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size * 2)
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            val isUnreserved = (b in 'A'.code..'Z'.code) ||
                (b in 'a'.code..'z'.code) ||
                (b in '0'.code..'9'.code) ||
                b == '_'.code ||
                b == '.'.code ||
                b == '~'.code ||
                (!encodeHyphen && b == '-'.code)
            if (isUnreserved) {
                out.append(b.toChar())
            } else {
                out.append('%')
                out.append(HEX_DIGITS[b ushr 4])
                out.append(HEX_DIGITS[b and 0x0F])
            }
        }
        return out.toString()
    }

    private const val HEX_DIGITS = "0123456789ABCDEF"
}
