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
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * pomo 站点配置（A3）。
 *
 * 本对象只描述站点身份、能力、栏目、路径与端点策略，不发起网络请求。站点门禁由外部
 * [com.livetv.android.domain.vod.VodSiteGate] 判定；本对象不会被注册进 `VodHostWiring`。
 * 站点请求头只能发送到 `pomo.mom` 精确主机；播放期媒体头固定为空。
 */
object PomoSiteProfile {
    const val SITE_KEY: String = "pomo"
    const val SITE_HOST: String = "pomo.mom"
    const val NORMALIZED_HOST: String = "https://pomo.mom"
    const val BASE_URL: String = NORMALIZED_HOST
    const val PARSER_VERSION: String = "pomo-html-1"
    const val SCHEMA_VERSION: Int = 1

    const val PAGING_STRATEGY: String = "pomo-path-page-cursor"
    const val MEDIA_URL_POLICY: String = "pomo-media-https-safe"
    const val HEADER_POLICY: String = "pomo-exact-site-host"
    const val IMAGE_URL_POLICY: String = "pomo-poster-https-safe"

    const val CATEGORY_DIANSHIJU: String = "dianshiju"
    const val CATEGORY_HUAYURM: String = "huayurm"
    const val CATEGORY_JIATING: String = "jiating"
    const val CATEGORY_DONGHUADADIANY: String = "donghuadadiany"
    const val CATEGORY_LENGMENJIAPIAN: String = "lengmenjiapian"
    const val CATEGORY_PAIHANGBANG: String = "paihangbang"
    const val CATEGORY_SORT12: String = "sort12"

    const val DIANSHIJU_PATH: String = "/dianshiju"
    const val HUAYURM_PATH: String = "/huayurm"
    const val JIATING_PATH: String = "/jiating"
    const val DONGHUADADIANY_PATH: String = "/donghuadadiany"
    const val LENGMENJIAPIAN_PATH: String = "/lengmenjiapian"
    const val PAIHANGBANG_PATH: String = "/paihangbang"
    const val SORT12_PATH: String = "/sort/12"

    const val SEARCH_PATH: String = "/"
    const val SEARCH_KEYWORD_PARAM: String = "keyword"
    const val AUTO_SEARCH_PATH: String = "/api.php"
    const val AUTO_SEARCH_TYPE: String = "auto_search"
    const val AUTO_DETAIL_TYPE: String = "auto_detail"
    const val PLAYBACK_PLUGIN_PARAM: String = "plyr_player"
    const val PLAYBACK_GID_PARAM: String = "gid"

    const val PROVIDER_FENGBAO: String = "fengbao"
    const val PROVIDER_XIGUA: String = "xigua"
    const val PROVIDER_TIANTANG: String = "tiantang"
    const val PROVIDER_FEIFAN: String = "feifan"

    const val USER_AGENT_HEADER: String = "User-Agent"
    const val ACCEPT_ENCODING_HEADER: String = "Accept-Encoding"
    const val ACCEPT_ENCODING_GZIP: String = "gzip"

    /** 合成夹具与默认请求使用的通用移动浏览器 UA，不含设备标识或凭据。 */
    const val DEFAULT_SITE_USER_AGENT: String =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36"

    val SUPPORTED_CONTENT_ENCODINGS: Set<String> = setOf("gzip", "identity")
    val REJECTED_CONTENT_ENCODINGS: Set<String> = setOf("zstd", "br", "deflate")

    /** 新站不得携带播放期媒体头；站点请求头也不能泄漏到媒体、密钥或分片请求。 */
    val PLAYBACK_MEDIA_HEADERS: Map<String, String> = emptyMap()

    val CATEGORY_PATHS: Map<String, String> = linkedMapOf(
        CATEGORY_DIANSHIJU to DIANSHIJU_PATH,
        CATEGORY_HUAYURM to HUAYURM_PATH,
        CATEGORY_JIATING to JIATING_PATH,
        CATEGORY_DONGHUADADIANY to DONGHUADADIANY_PATH,
        CATEGORY_LENGMENJIAPIAN to LENGMENJIAPIAN_PATH,
        CATEGORY_PAIHANGBANG to PAIHANGBANG_PATH,
        CATEGORY_SORT12 to SORT12_PATH,
    )

    val CATEGORIES: List<VodCategory> = listOf(
        VodCategory(SITE_KEY, CATEGORY_DIANSHIJU, "电视剧"),
        VodCategory(SITE_KEY, CATEGORY_HUAYURM, "华语热门"),
        VodCategory(SITE_KEY, CATEGORY_JIATING, "家庭"),
        VodCategory(SITE_KEY, CATEGORY_DONGHUADADIANY, "动画大电影"),
        VodCategory(SITE_KEY, CATEGORY_LENGMENJIAPIAN, "冷门佳片"),
        VodCategory(SITE_KEY, CATEGORY_PAIHANGBANG, "排行榜"),
        VodCategory(SITE_KEY, CATEGORY_SORT12, "分类"),
    )

    /**
     * 文档尚未完成搜索字段与响应结构复核，因此搜索能力保持关闭；复核完成并加入
     * Fixture 后再切换为 true，不能因入口存在就默认开放。
     */
    const val SEARCH_CONTRACT_VERIFIED: Boolean = false

    val CAPABILITIES: VodSiteCapabilities = VodSiteCapabilities(
        categories = true,
        paging = true,
        search = SEARCH_CONTRACT_VERIFIED,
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

    private val ID_PATTERN: Regex = Regex("[A-Za-z0-9_-]+")
    private val DETAIL_PATH_PATTERN: Regex = Regex("^/([A-Za-z0-9_-]+)$")
    private val PROVIDER_ALIASES: Map<String, String> = mapOf(
        "fengbao" to PROVIDER_FENGBAO,
        "暴风" to PROVIDER_FENGBAO,
        "xigua" to PROVIDER_XIGUA,
        "西瓜" to PROVIDER_XIGUA,
        "tiantang" to PROVIDER_TIANTANG,
        "天堂" to PROVIDER_TIANTANG,
        "feifan" to PROVIDER_FEIFAN,
        "非凡" to PROVIDER_FEIFAN,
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

    fun isKnownCategory(categoryId: String): Boolean =
        categoryId in CATEGORY_PATHS || categoryId.substringBefore('?').trim() in CATEGORY_PATHS.values

    fun categoryPath(categoryId: String): String {
        CATEGORY_PATHS[categoryId]?.let { return it }
        val normalized = categoryId.trim().substringBefore('?').substringBefore('#')
        if (normalized in CATEGORY_PATHS.values) return normalized
        throw IllegalArgumentException("Unknown pomo category: $categoryId")
    }

    fun isValidId(raw: String): Boolean = raw.isNotEmpty() && ID_PATTERN.matches(raw)

    fun detailPagePath(gid: String): String {
        require(isValidId(gid)) { "invalid gid" }
        val path = "/$gid"
        require(path !in CATEGORY_PATHS.values) { "category path is not a detail gid" }
        return path
    }

    fun detailPageUrl(gid: String): String = BASE_URL + detailPagePath(gid)

    fun playbackPagePath(gid: String): String {
        require(isValidId(gid)) { "invalid gid" }
        return "/?plugin=$PLAYBACK_PLUGIN_PARAM&$PLAYBACK_GID_PARAM=$gid"
    }

    fun playbackPageUrl(gid: String): String = BASE_URL + playbackPagePath(gid)

    /** 把整数页码编码为不透明游标；首页 1 返回 null，其余返回十进制页码。 */
    fun encodePageCursor(page: Int): String? {
        require(page >= 1) { "page must be >= 1" }
        return if (page == 1) null else page.toString()
    }

    /** 空白/null 代表首页；非法游标抛出异常，调用方必须 fail-closed。 */
    fun decodePageCursor(cursor: String?): Int {
        val value = cursor?.trim().orEmpty()
        if (value.isEmpty()) return 1
        require(value.all(Char::isDigit)) { "invalid page cursor: $cursor" }
        val page = value.toIntOrNull()
        require(page != null && page >= 1) { "invalid page cursor: $cursor" }
        return page
    }

    fun categoryPagePath(categoryId: String, pageCursor: String? = null): String {
        val base = categoryPath(categoryId)
        val page = decodePageCursor(pageCursor)
        return if (page <= 1) base else "$base/page/$page"
    }

    fun categoryPageUrl(categoryId: String, pageCursor: String? = null): String =
        BASE_URL + categoryPagePath(categoryId, pageCursor)

    /** 从栏目内的下一页链接提取游标；跨站、跨栏目或非法页码返回 null。 */
    fun parseCatalogPageCursor(href: String?, categoryId: String): String? {
        val path = normalizeSameSitePath(href) ?: return null
        val base = categoryPath(categoryId)
        if (path == base) return null
        val match = Regex("^${Regex.escape(base)}/page/(\\d+)$").matchEntire(path) ?: return null
        val page = match.groupValues[1].toIntOrNull() ?: return null
        return if (page >= 2) page.toString() else null
    }

    fun searchUrl(keyword: String): String {
        require(keyword.isNotBlank()) { "keyword must not be blank" }
        val encodedKeyword = URLEncoder.encode(keyword.trim(), Charsets.UTF_8.name())
        return "$BASE_URL$SEARCH_PATH?$SEARCH_KEYWORD_PARAM=$encodedKeyword"
    }

    fun autoSearchUrl(keyword: String): String {
        require(keyword.isNotBlank()) { "keyword must not be blank" }
        val encodedKeyword = URLEncoder.encode(keyword.trim(), Charsets.UTF_8.name())
        return "$BASE_URL$AUTO_SEARCH_PATH?type=$AUTO_SEARCH_TYPE&wd=$encodedKeyword"
    }

    fun autoDetailUrl(source: String, id: String): String {
        require(isValidId(source)) { "invalid source" }
        require(id.isNotBlank()) { "id must not be blank" }
        val encodedSource = URLEncoder.encode(source.trim(), Charsets.UTF_8.name())
        val encodedId = URLEncoder.encode(id.trim(), Charsets.UTF_8.name())
        return "$BASE_URL$AUTO_SEARCH_PATH?type=$AUTO_DETAIL_TYPE&site=$encodedSource&id=$encodedId"
    }

    fun isKnownProvider(providerId: String): Boolean = normalizeProvider(providerId) != null

    fun isPlayableProvider(providerId: String): Boolean = when (normalizeProvider(providerId)) {
        PROVIDER_FENGBAO, PROVIDER_XIGUA -> true
        else -> false
    }

    fun normalizeProvider(raw: String?): String? {
        val value = raw?.trim()?.lowercase(Locale.US) ?: return null
        if (value.isEmpty()) return null
        return PROVIDER_ALIASES[value] ?: PROVIDER_ALIASES[raw.trim()]
    }

    fun providerDisplayName(providerId: String): String = when (normalizeProvider(providerId)) {
        PROVIDER_FENGBAO -> "暴风"
        PROVIDER_XIGUA -> "西瓜"
        PROVIDER_TIANTANG -> "天堂"
        PROVIDER_FEIFAN -> "非凡"
        else -> "未知来源"
    }

    /**
     * 从相对或同站绝对链接中提取规范详情路径。带查询参数、片段、用户信息或跨站绝对地址
     * 一律拒绝；栏目路径不是详情 gid。
     */
    fun parseDetailPath(href: String?): String? {
        val path = normalizeSameSitePath(href) ?: return null
        if (path in CATEGORY_PATHS.values) return null
        val match = DETAIL_PATH_PATTERN.matchEntire(path) ?: return null
        val gid = match.groupValues[1]
        if (!isValidId(gid)) return null
        return detailPagePath(gid)
    }

    /**
     * 仅接受无 userinfo、无 query/fragment、非媒体文件、地址策略允许的 HTTPS 播放页引用。
     * 带签名/令牌查询串的地址不能写入 `VodEpisodeRef.playPageUrl`。
     */
    fun isNonSignedPlaybackPageUrl(raw: String?): Boolean {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.rawUserInfo != null) return false
        if (uri.rawFragment != null) return false
        // 仅允许无查询串或规范的非签名播放页参数；任何 token/sign/expires 等参数均拒绝。
        val query = uri.rawQuery
        if (!query.isNullOrEmpty()) {
            val pairs = query.split('&').map { part ->
                val pieces = part.split('=', limit = 2)
                val key = java.net.URLDecoder.decode(pieces[0], Charsets.UTF_8.name())
                val value = if (pieces.size == 2) {
                    java.net.URLDecoder.decode(pieces[1], Charsets.UTF_8.name())
                } else {
                    ""
                }
                key to value
            }
            val allowedKeys = setOf("plugin", PLAYBACK_GID_PARAM)
            if (pairs.any { it.first !in allowedKeys }) return false
            val plugin = pairs.firstOrNull { it.first == "plugin" }?.second
            val gid = pairs.firstOrNull { it.first == PLAYBACK_GID_PARAM }?.second
            if (plugin != null && plugin != PLAYBACK_PLUGIN_PARAM) return false
            if (gid == null || !isValidId(gid)) return false
        }
        if (uri.port != -1 && uri.port != 443) return false
        val path = uri.rawPath.orEmpty()
        if (path.isEmpty()) return false
        val lower = path.lowercase(Locale.US)
        if (lower.endsWith(".m3u8") || lower.endsWith(".mp4") || lower.endsWith(".ts")) return false
        return VodUrlSafetyPolicy.isAllowed(value)
    }

    fun isDirectHlsUrl(raw: String?): Boolean {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (uri.rawUserInfo != null) return false
        if (!uri.rawPath.orEmpty().endsWith(".m3u8", ignoreCase = true)) return false
        return VodUrlSafetyPolicy.isAllowed(value)
    }

    fun isNetdiskLink(raw: String?): Boolean {
        val value = raw?.trim()?.lowercase(Locale.US).orEmpty()
        if (value.isEmpty()) return false
        return value.startsWith("magnet:") ||
            value.startsWith("ed2k:") ||
            value.startsWith("thunder:") ||
            value.startsWith("baidu:") ||
            value.startsWith("aliyundrive:") ||
            value.startsWith("quark:") ||
            value.contains("pan.baidu.com") ||
            value.contains("网盘") ||
            value.contains("提取码")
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
        )

        return VodSiteRequestPolicies(
            catalog = control(VodRequestStage.CATALOG),
            detail = control(VodRequestStage.DETAIL),
            resolve = control(VodRequestStage.RESOLVE),
            playbackPage = control(VodRequestStage.PLAYBACK_PAGE),
            media = VodRequestPolicy(stage = VodRequestStage.MEDIA),
            poster = VodRequestPolicy(stage = VodRequestStage.POSTER),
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

    fun normalizedPath(raw: String?): String? = normalizeSameSitePath(raw)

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
