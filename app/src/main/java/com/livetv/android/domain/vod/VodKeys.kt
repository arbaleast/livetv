package com.livetv.android.domain.vod

/**
 * VOD 稳定定位键（P2 冻结，纯 Kotlin）。
 *
 * 所有内存缓存键以 `siteKey` 为前缀，避免跨站覆盖。定位键与 P1 的 [VodEpisodeRef]
 * 字段一一对应，供后续持久化无损定位，V1 不建表。
 */
object VodKeys {

    fun episodeKey(ref: VodEpisodeRef): String =
        "${ref.siteKey}|${ref.workId}|${ref.sourceId}|${ref.episodeId}"

    fun workKey(siteKey: String, workId: String): String = "$siteKey|$workId"

    fun categoryKey(siteKey: String, categoryId: String): String = "$siteKey|$categoryId"

    fun pageKey(siteKey: String, categoryId: String, page: Int): String =
        "$siteKey|$categoryId|$page"

    fun sitePrefix(siteKey: String): String = "$siteKey|"
}
