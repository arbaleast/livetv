package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.data.vod.xifang.XifangCatalogLoader
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuCatalogLoader

/**
 * 把内置站点的加载器收敛到 [VodCatalogLoader] 接口，供 `VodHostWiring` 按 siteKey 分发。
 *
 * 适配层不缓存清单、不保存请求头、不改写站点特有重载；站点门禁在注册表构建期已生效，
 * 这里只做签名对齐。不支持站内搜索的站点返回 [VodSearchPageResult.PageError]，不发网络请求。
 */
class XingfanCatalogLoaderAdapter(
    private val delegate: XingfanCatalogLoader,
) : VodCatalogLoader {
    override fun loadPage(categoryId: String, page: Int): VodPageResult =
        delegate.loadPage(categoryId, page)

    override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
        delegate.loadDetail(workId, detailPageUrl)

    override fun searchPage(query: String, page: Int): VodSearchPageResult =
        delegate.searchPage(query, page)
}

class XifangCatalogLoaderAdapter(
    private val delegate: XifangCatalogLoader,
) : VodCatalogLoader {
    override fun loadPage(categoryId: String, page: Int): VodPageResult =
        delegate.loadPage(categoryId, page)

    override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
        delegate.loadDetail(workId, detailPageUrl)

    override fun searchPage(query: String, page: Int): VodSearchPageResult =
        delegate.searchPage(query, page)
}

class JisuzhuijuCatalogLoaderAdapter(
    private val delegate: JisuzhuijuCatalogLoader,
) : VodCatalogLoader {
    override fun loadPage(categoryId: String, page: Int): VodPageResult =
        delegate.loadPage(categoryId, page)

    override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
        delegate.loadDetail(workId, detailPageUrl)

    override fun searchPage(query: String, page: Int): VodSearchPageResult =
        delegate.searchPage(query, page)
}

class IkanbotCatalogLoaderAdapter(
    private val delegate: IkanbotCatalogLoader,
) : VodCatalogLoader {
    override fun loadPage(categoryId: String, page: Int): VodPageResult =
        delegate.loadPage(categoryId, page)

    override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
        delegate.loadDetail(workId, detailPageUrl)

    override fun searchPage(query: String, page: Int): VodSearchPageResult =
        delegate.searchPage(query, page)
}

class Ncat22CatalogLoaderAdapter(
    private val delegate: Ncat22CatalogLoader,
) : VodCatalogLoader {
    override fun loadPage(categoryId: String, page: Int): VodPageResult =
        delegate.loadPage(categoryId, page)

    override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
        delegate.loadDetail(workId, detailPageUrl)

    override fun searchPage(query: String, page: Int): VodSearchPageResult {
        if (page != 1) return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        val first = delegate.loadSearchPage(query)
        val result = when {
            first is Ncat22SearchParseResult.Failure -> first
            first is Ncat22SearchParseResult.Success &&
                first.page.works.isEmpty() &&
                first.page.token.isNotBlank() -> delegate.loadSearchPage(query, first.page.token)
            else -> first
        }
        return when (result) {
            is Ncat22SearchParseResult.Failure ->
                VodSearchPageResult.PageError(1, result.error.toLoadError())
            is Ncat22SearchParseResult.Success ->
                VodSearchPageResult.Success(1, result.page.works, hasMore = result.page.hasMore)
        }
    }

    private fun VodSiteError.toLoadError(): VodLoadError = when (this) {
        VodSiteError.NetworkUnavailable -> VodLoadError.NETWORK
        is VodSiteError.Timeout -> VodLoadError.TIMEOUT
        is VodSiteError.ContractMismatch -> VodLoadError.PARSE
        else -> VodLoadError.UPSTREAM
    }
}

class PomoCatalogLoaderAdapter(
    private val delegate: PomoCatalogLoader,
) : VodCatalogLoader {
    // Pomo 以 pageCursor:String? 翻页，没有按 Int 页码取页的能力；page>1 直接返回错误，
    // 不发网络请求，也不把页码误当游标传给上游。
    override fun loadPage(categoryId: String, page: Int): VodPageResult =
        if (page == 1) delegate.loadPage(categoryId)
        else VodPageResult.PageError(page, VodLoadError.PARSE)

    override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
        delegate.loadDetail(workId, detailPageUrl)

    override fun searchPage(query: String, page: Int): VodSearchPageResult =
        if (page == 1) delegate.searchPage(query)
        else VodSearchPageResult.PageError(page, VodLoadError.PARSE)
}
