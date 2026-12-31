package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodMetadataSource

/** 冷路径豆瓣匹配所需的 TMDB 锚点（纯数据，不携带任何网络凭据）。 */
data class DoubanMatchAnchor(
    val workKey: String,
    val mediaType: String,
    val tmdbId: String,
    val titleZh: String?,
    val originalTitle: String?,
    val year: Int?,
    val imdbId: String?,
    val directors: List<String> = emptyList(),
    val actors: List<String> = emptyList(),
    val releaseDate: String? = null,
    val tmdbFingerprint: String,
    val matcherVersion: Int,
    val zhTitles: List<String> = listOfNotNull(titleZh),
    val casts: List<String> = actors,
)

/** 豆瓣网关显式结果；只有业务结果允许进入负缓存。 */
sealed interface DoubanGatewayResult {
    data class Success(
        val source: VodMetadataSource,
        val doubanId: String,
        val matchLevel: String,
        val cacheMaxAgeSec: Long? = null,
    ) : DoubanGatewayResult

    data object NotFound : DoubanGatewayResult
    data object Ambiguous : DoubanGatewayResult
    data object SubjectRemoved : DoubanGatewayResult
    data object TransientFailure : DoubanGatewayResult
    data object RateLimited : DoubanGatewayResult
    data object Blocked : DoubanGatewayResult
    data object Disabled : DoubanGatewayResult
}

/**
 * 豆瓣元数据业务接缝（Phase 2 仅有 `NoOp`；Phase 3 接入真实客户端）。
 *
 * 本接口不暴露任何网络协议、签名或缓存写入细节；协调层负责缓存与索引。
 */
interface DoubanMetadataGateway {
    /** 热路径：按 P0 已保存的豆瓣 ID 直接取详情。 */
    fun fetchByDoubanId(
        doubanId: String,
        mediaType: DoubanMediaType = DoubanMediaType.UNKNOWN,
    ): DoubanGatewayResult

    /**
     * 强制刷新入口：默认实现保持既有二参契约；支持网关级缓存的实现必须据此绕过在途/缓存旧结果。
     * 现有测试 fake 无需实现本重载，生产 [DoubanMetadataClient] 单独覆盖。
     */
    fun fetchByDoubanId(
        doubanId: String,
        mediaType: DoubanMediaType,
        forceRefresh: Boolean,
    ): DoubanGatewayResult = fetchByDoubanId(doubanId, mediaType)

    /** 冷路径：按 TMDB 锚点匹配并取详情。 */
    fun matchAndFetch(anchor: DoubanMatchAnchor): DoubanGatewayResult

    /** 冷路径强制刷新入口；默认实现保持既有契约。 */
    fun matchAndFetch(
        anchor: DoubanMatchAnchor,
        forceRefresh: Boolean,
    ): DoubanGatewayResult = matchAndFetch(anchor)
}

/** 默认关闭实现：线上零豆瓣网络请求。 */
object NoOpDoubanMetadataGateway : DoubanMetadataGateway {
    override fun fetchByDoubanId(
        doubanId: String,
        mediaType: DoubanMediaType,
    ): DoubanGatewayResult =
        DoubanGatewayResult.Disabled

    override fun matchAndFetch(anchor: DoubanMatchAnchor): DoubanGatewayResult =
        DoubanGatewayResult.Disabled
}
