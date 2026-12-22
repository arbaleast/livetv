package com.livetv.android.domain.vod

/**
 * 四个站点目录加载器的统一接口。
 *
 * 仅用于 `VodHostWiring.catalogLoader(siteKey)` 按站点分发；domain 层不依赖任何
 * data 层实现。加载器仍各自保留站点特有的重载入口，Prepared 阶段不通过本接口
 * 暴露签名 URL、请求头或凭据。
 */
interface VodCatalogLoader {
    fun loadPage(categoryId: String, page: Int): VodPageResult

    fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult

    /** 不支持站内搜索的站点返回 `VodSearchPageResult.PageError`，不发起网络请求。 */
    fun searchPage(query: String, page: Int): VodSearchPageResult
}
