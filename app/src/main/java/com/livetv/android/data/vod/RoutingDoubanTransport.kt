package com.livetv.android.data.vod

/**
 * 豆瓣传输极薄路由适配器：每次调用按当前 [DoubanTransportMode] 实时委托给
 * [DirectDoubanTransport] 或 [ProxyDoubanTransport]，不缓存模式、不改写结果。
 *
 * `OFF` 不发起任何网络请求并返回 [DoubanTransportResult.InvalidRequest]；正常链路会先由
 * `DoubanMetadataClient` 的启用判定拦截为 `Disabled`。`supportsImdbQuerySearch` 同步透出
 * 当前委托目标的同名能力：DIRECT 为 true，PROXY / OFF 为 false。
 */
class RoutingDoubanTransport(
    private val modeProvider: () -> DoubanTransportMode,
    private val directTransport: DoubanTransport,
    private val proxyTransport: DoubanTransport,
) : DoubanTransport {

    override val supportsImdbQuerySearch: Boolean
        get() = when (modeProvider()) {
            DoubanTransportMode.DIRECT -> directTransport.supportsImdbQuerySearch
            DoubanTransportMode.PROXY -> proxyTransport.supportsImdbQuerySearch
            DoubanTransportMode.OFF -> false
        }

    override val prefersDetailWithoutHtmlImdb: Boolean
        get() = when (modeProvider()) {
            DoubanTransportMode.DIRECT -> directTransport.prefersDetailWithoutHtmlImdb
            DoubanTransportMode.PROXY -> proxyTransport.prefersDetailWithoutHtmlImdb
            DoubanTransportMode.OFF -> false
        }

    override fun search(
        query: String,
        mediaType: DoubanMediaType,
        year: Int?,
        limit: Int,
    ): DoubanTransportResult = when (modeProvider()) {
        DoubanTransportMode.DIRECT -> directTransport.search(query, mediaType, year, limit)
        DoubanTransportMode.PROXY -> proxyTransport.search(query, mediaType, year, limit)
        DoubanTransportMode.OFF -> DoubanTransportResult.InvalidRequest
    }

    override fun subject(
        doubanId: String,
        mediaType: DoubanMediaType,
    ): DoubanTransportResult = subject(doubanId, mediaType, requireImdbId = false)

    override fun subject(
        doubanId: String,
        mediaType: DoubanMediaType,
        requireImdbId: Boolean,
    ): DoubanTransportResult = when (modeProvider()) {
        DoubanTransportMode.DIRECT ->
            directTransport.subject(doubanId, mediaType, requireImdbId)
        DoubanTransportMode.PROXY ->
            proxyTransport.subject(doubanId, mediaType, requireImdbId)
        DoubanTransportMode.OFF -> DoubanTransportResult.InvalidRequest
    }
}
