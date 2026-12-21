package com.livetv.android.data.vod

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.XingfanParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** 一次原始 HTTP GET 的结果；`headers` 大小写保留原样，供挑战页判定读取 cf-mitigated。 */
data class XingfanHttpResult(
    val status: Int,
    val body: String,
    val headers: Map<String, String>,
)

/** HTTP 取数抽象，便于离线单测注入合成响应；生产默认 [XingfanJdkHttpFetcher]。 */
fun interface XingfanHttpFetcher {
    fun get(url: String): XingfanHttpResult
}

/**
 * 基于 JDK HttpURLConnection 的取数实现（不引入 OkHttp）。
 *
 * - 连接/读取超时与响应体上限均为有限常量；
 * - `instanceFollowRedirects = false`，3xx 一律作为异常重定向交给调用方分级；
 * - 响应流按字节累计，超过上限立即抛 [XingfanBodyTooLargeException]；
 * - 只回传有限的状态/正文/头，不做任何重定向跟随。
 */
object XingfanJdkHttpFetcher : XingfanHttpFetcher {
    const val CONNECT_TIMEOUT_MS: Int = 10_000
    const val READ_TIMEOUT_MS: Int = 10_000
    const val MAX_BODY_BYTES: Int = 512 * 1024
    private const val CHUNK_BYTES: Int = 8 * 1024

    override fun get(url: String): XingfanHttpResult {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = false
        connection.requestMethod = "GET"
        return try {
            val status = connection.responseCode
            val headers = connection.headerFields
                .filterKeys { it != null }
                .mapKeys { it.key!! }
                .mapValues { it.value.firstOrNull().orEmpty() }
            val stream: InputStream? = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { readCapped(it) }.orEmpty()
            XingfanHttpResult(status, body, headers)
        } finally {
            connection.disconnect()
        }
    }

    private fun readCapped(input: InputStream): String {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(CHUNK_BYTES)
        var total = 0
        while (true) {
            val read = input.read(chunk)
            if (read < 0) break
            total += read
            if (total > MAX_BODY_BYTES) throw XingfanBodyTooLargeException()
            buffer.write(chunk, 0, read)
        }
        return buffer.toString("UTF-8")
    }
}

class XingfanBodyTooLargeException : Exception("response body exceeds limit")

/**
 * xingfan.cc 目录 loader：产出 [VodPageResult] / [VodDetailResult]，交给
 * [VodCatalogCoordinator] 的 applyPageResult / applyDetailResult 消费。
 *
 * 只取分类页与详情页 HTML，正文解析交给 [XingfanParser]；任何网络/挑战/超大响应都
 * 转成带 [VodLoadError] 的失败态，不向外泄露完整 URL 或头。
 */
class XingfanCatalogLoader(
    private val fetcher: XingfanHttpFetcher = XingfanJdkHttpFetcher,
    private val logSink: LogSink = NoOpLogSink,
) {
    fun loadPage(categoryId: String, page: Int): VodPageResult {
        if (!XingfanSiteProfile.isKnownCategory(categoryId)) {
            return VodPageResult.PageError(page, VodLoadError.PARSE)
        }
        val url = XingfanSiteProfile.pageUrl(categoryId, page)
        val result = safeGet(url) ?: return VodPageResult.PageError(page, lastError)
        if (result.status !in 200..299 || isChallenge(result)) {
            return VodPageResult.PageError(page, VodLoadError.UPSTREAM)
        }
        return XingfanParser.parseCategoryPage(result.body, XingfanSiteProfile.SITE_KEY, categoryId, page)
    }

    fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult {
        val result = safeGet(detailPageUrl) ?: return VodDetailResult.Failure(lastError)
        if (result.status !in 200..299 || isChallenge(result)) {
            return VodDetailResult.Failure(VodLoadError.UPSTREAM)
        }
        return XingfanParser.parseDetailPage(
            result.body,
            XingfanSiteProfile.SITE_KEY,
            workId,
            detailPageUrl,
        )
    }

    /** L1.5 站内搜索：首页走 `/search/?wd=`，第 2 页起走 `/search/<encoded>-<page>.html`。 */
    fun searchPage(query: String, page: Int): VodSearchPageResult {
        val normalized = query.trim()
        if (normalized.isEmpty() || page < 1) {
            return VodSearchPageResult.PageError(page.coerceAtLeast(1), VodLoadError.PARSE)
        }
        val url = XingfanSiteProfile.searchPageUrl(normalized, page)
        val result = safeGet(url) ?: return VodSearchPageResult.PageError(page, lastError)
        if (result.status !in 200..299 || isChallenge(result)) {
            return VodSearchPageResult.PageError(page, VodLoadError.UPSTREAM)
        }
        return XingfanParser.parseSearchPage(result.body, XingfanSiteProfile.SITE_KEY, page)
    }

    private var lastError: VodLoadError = VodLoadError.NETWORK

    private fun safeGet(url: String): XingfanHttpResult? = try {
        fetcher.get(url)
    } catch (e: XingfanBodyTooLargeException) {
        lastError = VodLoadError.UPSTREAM
        logSink.w(TAG) { "catalog response too large" }
        null
    } catch (e: java.net.SocketTimeoutException) {
        lastError = VodLoadError.TIMEOUT
        null
    } catch (e: java.io.IOException) {
        lastError = VodLoadError.NETWORK
        null
    } catch (e: Exception) {
        lastError = VodLoadError.PARSE
        null
    }

    /** 挑战页：非 2xx 由调用方分级；此处识别 200 假页面（cf-mitigated 头 / Just a moment 正文）。 */
    internal fun isChallenge(result: XingfanHttpResult): Boolean {
        val mitigated = result.headers.entries.firstOrNull {
            it.key.equals("cf-mitigated", ignoreCase = true)
        }?.value.orEmpty()
        return mitigated.equals("challenge", ignoreCase = true) ||
            result.body.contains("Just a moment", ignoreCase = true)
    }

    companion object {
        private val TAG = com.livetv.android.domain.logging.LogTag.HTTP
    }
}

/** 仅供 adapter 复用：把参数编码进查询串，避免手写拼接。 */
internal fun encodeQueryParam(value: String): String = URLEncoder.encode(value, "UTF-8")
