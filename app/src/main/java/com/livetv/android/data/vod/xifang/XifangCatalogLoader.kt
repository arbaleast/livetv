package com.livetv.android.data.vod.xifang

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult

/**
 * xifang 目录加载器：分类、搜索与详情都走同一受控 HTTP 取数接缝。
 *
 * 实例不保存跨请求状态，可被并发目录/详情请求复用。
 */
class XifangCatalogLoader(
    private val fetcher: XifangHttpFetcher = XifangPinnedHttpFetcher(),
    private val logSink: LogSink = NoOpLogSink,
) {
    fun loadPage(categoryId: String, page: Int): VodPageResult {
        val url = XifangProtocol.categoryPageUrl(categoryId, page)
            ?: return VodPageResult.PageError(page, VodLoadError.PARSE)
        val result = when (val fetched = safeGet(url, "catalog")) {
            is FetchResult.Failure -> return VodPageResult.PageError(page, fetched.error)
            is FetchResult.Response -> fetched.response
        }
        if (result.status !in 200..299 || XifangProtocol.isChallenge(result.headers, result.body)) {
            logOutcome("catalog", result.status)
            return VodPageResult.PageError(page, VodLoadError.UPSTREAM)
        }
        return XifangCatalogParser.parseCategoryPage(
            result.body,
            XifangSiteProfile.SITE_KEY,
            categoryId,
            page,
        )
    }

    @Suppress("UNUSED_PARAMETER")
    fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult {
        val canonical = XifangProtocol.detailPageUrl(workId)
        if (canonical == null) {
            return VodDetailResult.Failure(VodLoadError.PARSE)
        }
        val result = when (val fetched = safeGet(canonical, "detail")) {
            is FetchResult.Failure -> return VodDetailResult.Failure(fetched.error)
            is FetchResult.Response -> fetched.response
        }
        if (result.status !in 200..299 || XifangProtocol.isChallenge(result.headers, result.body)) {
            logOutcome("detail", result.status)
            return VodDetailResult.Failure(VodLoadError.UPSTREAM)
        }
        return XifangDetailParser.parseDetailPage(
            result.body,
            XifangSiteProfile.SITE_KEY,
            workId,
            canonical,
        )
    }

    fun searchPage(query: String, page: Int): VodSearchPageResult {
        val normalized = query.trim()
        if (normalized.isEmpty() || normalized.contains('/') || page < 1) {
            return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        }
        val url = XifangProtocol.searchPageUrl(normalized, page)
            ?: return VodSearchPageResult.PageError(page, VodLoadError.PARSE)
        val result = when (val fetched = safeGet(url, "search")) {
            is FetchResult.Failure -> return VodSearchPageResult.PageError(page, fetched.error)
            is FetchResult.Response -> fetched.response
        }
        if (result.status !in 200..299 || XifangProtocol.isChallenge(result.headers, result.body)) {
            logOutcome("search", result.status)
            return VodSearchPageResult.PageError(page, VodLoadError.UPSTREAM)
        }
        return XifangCatalogParser.parseSearchPage(
            result.body,
            XifangSiteProfile.SITE_KEY,
            page,
        )
    }

    private sealed interface FetchResult {
        data class Response(val response: XifangHttpResult) : FetchResult
        data class Failure(val error: VodLoadError) : FetchResult
    }

    /** 每次调用返回局部结果，不写入实例字段；日志只记阶段与错误类型。 */
    private fun safeGet(url: String, stage: String): FetchResult = try {
        FetchResult.Response(fetcher.get(url))
    } catch (e: XifangBodyTooLargeException) {
        logSink.w(TAG) { "xifang $stage response too large" }
        FetchResult.Failure(VodLoadError.PARSE)
    } catch (e: XifangControlRejectedException) {
        logSink.w(TAG) { "xifang $stage control rejected" }
        FetchResult.Failure(VodLoadError.UPSTREAM)
    } catch (e: java.net.SocketTimeoutException) {
        logSink.w(TAG) { "xifang $stage timeout" }
        FetchResult.Failure(VodLoadError.TIMEOUT)
    } catch (e: java.io.IOException) {
        logSink.w(TAG) { "xifang $stage network failure" }
        FetchResult.Failure(VodLoadError.NETWORK)
    } catch (e: Exception) {
        logSink.w(TAG) { "xifang $stage parse failure" }
        FetchResult.Failure(VodLoadError.PARSE)
    }

    private fun logOutcome(stage: String, status: Int) {
        logSink.w(TAG) { "xifang $stage status=$status" }
    }

    companion object {
        private val TAG = LogTag.HTTP
    }
}
