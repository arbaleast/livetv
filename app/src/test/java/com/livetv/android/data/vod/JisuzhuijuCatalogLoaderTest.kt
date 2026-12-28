package com.livetv.android.data.vod

import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuBodyTooLargeException
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuCatalogLoader
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuControlRejectedException
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuHttpFetcher
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuHttpResult
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** jisuzhuiju 目录加载器的输入校验、上游失败归一与请求次数约束。 */
class JisuzhuijuCatalogLoaderTest {

    @Test
    fun `invalid catalog search and detail inputs fail before network`() {
        var calls = 0
        val loader = JisuzhuijuCatalogLoader(
            fetcher = JisuzhuijuHttpFetcher {
                calls++
                JisuzhuijuHttpResult(200, "", emptyMap())
            },
        )

        val page = loader.loadPage("unknown", 1) as VodPageResult.PageError
        assertEquals(VodLoadError.PARSE, page.error)
        val zeroPage = loader.loadPage("dianshiju", 0) as VodPageResult.PageError
        assertEquals(VodLoadError.PARSE, zeroPage.error)
        val detail = loader.loadDetail("301/../1", "https://jisuzhuiju.com/detail/1.html")
        assertEquals(VodLoadError.PARSE, (detail as VodDetailResult.Failure).error)
        val emptySearch = loader.searchPage("   ", 1) as VodSearchPageResult.PageError
        assertEquals(VodLoadError.PARSE, emptySearch.error)
        val zeroSearch = loader.searchPage("合成", 0) as VodSearchPageResult.PageError
        assertEquals(VodLoadError.PARSE, zeroSearch.error)
        assertEquals(0, calls)
    }

    @Test
    fun `valid requests use canonical urls and return parsed results`() {
        val urls = mutableListOf<String>()
        val loader = JisuzhuijuCatalogLoader(
            fetcher = JisuzhuijuHttpFetcher { url ->
                urls += url
                when {
                    url.contains("/filter?") -> JisuzhuijuHttpResult(200, readJisuzhuijuFixture("category.html"), emptyMap())
                    url.contains("/search?") -> JisuzhuijuHttpResult(200, readJisuzhuijuFixture("search.html"), emptyMap())
                    else -> JisuzhuijuHttpResult(200, readJisuzhuijuFixture("detail-series.html"), emptyMap())
                }
            },
        )

        val page = loader.loadPage("dianshiju", 2) as VodPageResult.Success
        assertEquals(2, page.page)
        assertEquals(listOf("101", "102"), page.works.map { it.workId })
        assertTrue(page.hasMore)
        val search = loader.searchPage("合成 剧", 2) as VodSearchPageResult.Success
        assertEquals(2, search.page)
        assertEquals(2, search.totalCount)
        assertFalse(search.hasMore)
        val detail = loader.loadDetail("301", "https://jisuzhuiju.com/not-the-canonical-url") as VodDetailResult.Success
        assertEquals("301", detail.detail.workId)
        assertEquals(
            listOf(
                "https://jisuzhuiju.com/filter?channel=1&sort=hot&page=2",
                "https://jisuzhuiju.com/search?keyword=%E5%90%88%E6%88%90%20%E5%89%A7&field=all&page=2&sort=hits",
                "https://jisuzhuiju.com/detail/301.html",
            ),
            urls,
        )
    }

    @Test
    fun `upstream status and challenge map to upstream without leaking request data`() {
        val logs = JisuzhuijuRecordingLogSink()
        val loader = JisuzhuijuCatalogLoader(
            fetcher = JisuzhuijuHttpFetcher { JisuzhuijuHttpResult(503, "busy", emptyMap()) },
            logSink = logs,
        )
        val result = loader.loadPage("dianshiju", 1) as VodPageResult.PageError
        assertEquals(VodLoadError.UPSTREAM, result.error)
        assertTrue(logs.lines.any { it.contains("status=503") })
        assertTrue(logs.lines.none { it.contains("http") || it.contains("?") || it.contains("busy") })

        val challengeLoader = JisuzhuijuCatalogLoader(
            fetcher = JisuzhuijuHttpFetcher {
                JisuzhuijuHttpResult(
                    status = 200,
                    body = "<title>Just a moment...</title>",
                    headers = mapOf("cf-mitigated" to "challenge"),
                )
            },
        )
        assertEquals(
            VodLoadError.UPSTREAM,
            (challengeLoader.loadPage("dianshiju", 1) as VodPageResult.PageError).error,
        )
        assertEquals(
            VodLoadError.UPSTREAM,
            (challengeLoader.searchPage("合成", 1) as VodSearchPageResult.PageError).error,
        )
        assertEquals(
            VodLoadError.UPSTREAM,
            (challengeLoader.loadDetail("301", "https://jisuzhuiju.com/detail/301.html") as VodDetailResult.Failure).error,
        )
    }

    @Test
    fun `catalog loader maps fetch exceptions to normalized load errors`() {
        fun errorFor(throwable: Throwable): VodLoadError {
            val loader = JisuzhuijuCatalogLoader(JisuzhuijuHttpFetcher { throw throwable })
            return (loader.loadPage("dianshiju", 1) as VodPageResult.PageError).error
        }

        assertEquals(VodLoadError.PARSE, errorFor(JisuzhuijuBodyTooLargeException()))
        assertEquals(VodLoadError.UPSTREAM, errorFor(JisuzhuijuControlRejectedException()))
        assertEquals(VodLoadError.TIMEOUT, errorFor(SocketTimeoutException("timeout")))
        assertEquals(VodLoadError.NETWORK, errorFor(IOException("io")))
        assertEquals(VodLoadError.PARSE, errorFor(IllegalStateException("unexpected")))
    }
}
