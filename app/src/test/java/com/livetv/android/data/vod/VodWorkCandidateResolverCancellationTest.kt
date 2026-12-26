package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodSearchPageResult
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

/** Fix 1 回归单测：验证 VodWorkCandidateResolver 不吞掉取消/中断异常且不卡死聚合等待。 */
class VodWorkCandidateResolverCancellationTest {

    private fun throwingLoader(throwable: () -> Throwable): VodCatalogLoader = object : VodCatalogLoader {
        override fun loadPage(categoryId: String, page: Int): VodPageResult =
            VodPageResult.PageError(page, VodLoadError.NETWORK)

        override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
            throw throwable()

        override fun searchPage(query: String, page: Int): VodSearchPageResult =
            throw throwable()
    }

    @Test
    fun `InterruptedException is not misclassified as failedSite and returns promptly`() {
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { throwingLoader { InterruptedException("cancelled") } },
        )
        val result = resolver.inspectSeasonAvailability(
            VodSeasonAvailabilityRequest(
                workId = "1001",
                titleZh = "测试作品",
                year = 2025,
                mediaType = "tv",
                seasonNumber = 1,
                expectedEpisodeNumbers = listOf(1),
            ),
        )
        assertTrue("中断退出不得误记入 failedSites", result.failedSites.isEmpty())
    }

    @Test
    fun `CancellationException and pre-cancelled token do not mark failedSites or hang`() {
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot", "ncat22"),
            catalogLoaderProvider = { siteKey ->
                if (siteKey == "ikanbot") {
                    throwingLoader { CancellationException("cancelled-by-caller") }
                } else {
                    throwingLoader { IllegalStateException("should not fail when token cancelled") }
                }
            },
        )
        val token = VodPreparationToken().apply { cancel() }
        val result = VodControlCancellation.withScope(VodControlCancellation.Scope(token = token)) {
            resolver.inspectSeasonAvailability(
                VodSeasonAvailabilityRequest(
                    workId = "1002",
                    titleZh = "测试作品2",
                    year = 2025,
                    mediaType = "tv",
                    seasonNumber = 1,
                    expectedEpisodeNumbers = listOf(1),
                ),
            )
        }
        assertTrue("取消退出不得误记入 failedSites", result.failedSites.isEmpty())
    }
}
