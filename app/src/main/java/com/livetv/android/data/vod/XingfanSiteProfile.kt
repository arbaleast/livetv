package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.VodSiteProfile
import com.livetv.android.domain.vod.VodSiteProfileValidator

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

    val CATEGORIES: List<VodCategory> = listOf(
        VodCategory(SITE_KEY, CATEGORY_TV, "电视剧"),
        VodCategory(SITE_KEY, CATEGORY_MOVIE, "电影"),
        VodCategory(SITE_KEY, CATEGORY_ANIME, "动漫"),
        VodCategory(SITE_KEY, CATEGORY_VARIETY, "综艺"),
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
}
