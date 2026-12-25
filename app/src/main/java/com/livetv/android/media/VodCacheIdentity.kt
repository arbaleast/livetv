package com.livetv.android.media

/**
 * 点播媒体缓存的业务身份。
 *
 * 与播放会话、剧集定位完全绑定：站源、作品、季、集、provider、source、episode
 * 七元组共同决定一份缓存的归属，任何一维变化都必须落到不同的缓存 key。
 */
data class VodCacheIdentity(
    val siteKey: String,
    val workId: String,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val providerId: String,
    val sourceId: String,
    val episodeId: String,
)
