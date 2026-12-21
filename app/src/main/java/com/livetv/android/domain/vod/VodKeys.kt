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

    /**
     * 策略版本戳：schema/parser 与四类策略 ID 任一变化都会生成新键，避免旧会话/
     * 目录/海报结果被新策略误用。
     */
    fun policyStamp(profile: VodSiteProfile): String = encodeFields(
        "policy",
        profile.schemaVersion.toString(),
        profile.parserVersion,
        profile.pagingStrategyId,
        profile.mediaUrlPolicyId,
        profile.headerPolicyId,
        profile.imageUrlPolicyId,
    )

    /**
     * 多站会话键：跨站同 `workId`、同源多 `providerId` 与同 `flag` 多 `sourceId`
     * 必须区分，并纳入策略版本戳。
     */
    fun sessionKey(
        siteKey: String,
        workId: String,
        providerId: String,
        sourceId: String,
        episodeId: String,
        policyStamp: String,
    ): String = encodeFields(
        "session",
        siteKey,
        workId,
        providerId,
        sourceId,
        episodeId,
        policyStamp,
    )

    fun sessionKey(ref: VodEpisodeRef, providerId: String, policyStamp: String): String =
        sessionKey(
            siteKey = ref.siteKey,
            workId = ref.workId,
            providerId = providerId,
            sourceId = ref.sourceId,
            episodeId = ref.episodeId,
            policyStamp = policyStamp,
        )

    fun sessionKey(ref: VodEpisodeRef, policyStamp: String): String =
        sessionKey(ref, ref.providerId, policyStamp)

    /** 多站栏目页缓存键：游标与筛选摘要均参与，防止翻页/筛选互相覆盖。 */
    fun catalogKey(
        siteKey: String,
        categoryId: String,
        pageCursor: String?,
        filterDigest: String,
    ): String = listOf(
        encode("catalog"),
        encode(siteKey),
        encode(categoryId),
        encodeNullable(pageCursor),
        encode(filterDigest),
    ).joinToString("|")

    /** 海报缓存键；站点 key 与 URL 同时参与，避免跨站海报串用。 */
    fun posterKey(siteKey: String, url: String): String =
        encodeFields("poster", siteKey, url)

    private fun encode(value: String): String = "${value.length}:$value"

    private fun encodeFields(vararg values: String): String =
        values.joinToString("|") { encode(it) }

    private fun encodeNullable(value: String?): String =
        if (value == null) "N" else "S${value.length}:$value"
}
