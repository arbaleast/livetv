package com.livetv.android.data.vod.jisuzhuiju

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult

/** 极速追剧目录加载器：分类、搜索与详情共用同一受控 HTTP 取数入口。 */
class JisuzhuijuCatalogLoader(
    private val fetcher: JisuzhuijuHttpFetcher = JisuzhuijuPinnedHttpFetcher(),
    private val logSink: LogSink = NoOpLogSink,
) {

    fun loadPage(categoryId: String, page: Int): VodPageResult {
        val url = JisuzhuijuProtocol.categoryPageUrl(categoryId, page)
            ?: return VodPageResult.PageError(page, VodLoadError.PARSE)
        val result = when (val fetched = safeGet(url, "catalog")) {
            is FetchResult.Failure -> return VodPageResult.PageError(page, fetched.error)
            is FetchResult.Response -> fetched.response
        }
        if (result.status !in 200..299 || JisuzhuijuProtocol.isChallenge(result.headers, result.body)) {
            logOutcome("catalog", result.status)
            return VodPageResult.PageError(page, VodLoadError.UPSTREAM)
        }
        val parsed = JisuzhuijuCatalogParser.parseCategoryPage(result.body, categoryId, page)
        return VodPageResult.Success(
            page = page,
            works = parsed.works,
            hasMore = parsed.hasMore,
        )
    }

    @Suppress("UNUSED_PARAMETER")
    fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult {
        val canonical = JisuzhuijuProtocol.detailPageUrl(workId)
            ?: return VodDetailResult.Failure(VodLoadError.PARSE)
        val result = when (val fetched = safeGet(canonical, "detail")) {
            is FetchResult.Failure -> return VodDetailResult.Failure(fetched.error)
            is FetchResult.Response -> fetched.response
        }
        if (result.status !in 200..299 || JisuzhuijuProtocol.isChallenge(result.headers, result.body)) {
            logOutcome("detail", result.status)
            return VodDetailResult.Failure(VodLoadError.UPSTREAM)
        }
        return JisuzhuijuDetailParser.parseDetailPage(
            result.body,
            JisuzhuijuSiteProfile.SITE_KEY,
            workId,
            canonical,
        )
    }

    fun searchPage(query: String, page: Int): VodSearchPageResult {
        val normalized = query.trim()
        if (normalized.isEmpty() || page < 1) {
            return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        }
        val url = JisuzhuijuProtocol.searchPageUrl(normalized, page)
            ?: return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        val result = when (val fetched = safeGet(url, "search")) {
            is FetchResult.Failure -> return VodSearchPageResult.PageError(page, fetched.error)
            is FetchResult.Response -> fetched.response
        }
        if (result.status !in 200..299 || JisuzhuijuProtocol.isChallenge(result.headers, result.body)) {
            logOutcome("search", result.status)
            return VodSearchPageResult.PageError(page, VodLoadError.UPSTREAM)
        }
        val parsed = JisuzhuijuCatalogParser.parseSearchPage(result.body, page)
        return VodSearchPageResult.Success(
            page = page,
            works = parsed.works,
            hasMore = parsed.hasMore,
            totalCount = parsed.totalCount,
        )
    }

    private sealed interface FetchResult {
        data class Response(val response: JisuzhuijuHttpResult) : FetchResult
        data class Failure(val error: VodLoadError) : FetchResult
    }

    private fun safeGet(url: String, stage: String): FetchResult = try {
        FetchResult.Response(fetcher.get(url))
    } catch (e: JisuzhuijuBodyTooLargeException) {
        logSink.w(TAG) { "jisuzhuiju $stage response too large" }
        FetchResult.Failure(VodLoadError.PARSE)
    } catch (e: JisuzhuijuControlRejectedException) {
        logSink.w(TAG) { "jisuzhuiju $stage control rejected" }
        FetchResult.Failure(VodLoadError.UPSTREAM)
    } catch (e: java.net.SocketTimeoutException) {
        logSink.w(TAG) { "jisuzhuiju $stage timeout" }
        FetchResult.Failure(VodLoadError.TIMEOUT)
    } catch (e: java.io.IOException) {
        logSink.w(TAG) { "jisuzhuiju $stage network failure" }
        FetchResult.Failure(VodLoadError.NETWORK)
    } catch (e: Exception) {
        logSink.w(TAG) { "jisuzhuiju $stage parse failure" }
        FetchResult.Failure(VodLoadError.PARSE)
    }

    private fun logOutcome(stage: String, status: Int) {
        logSink.w(TAG) { "jisuzhuiju $stage status=$status" }
    }

    companion object {
        private val TAG = LogTag.HTTP
    }
}
