package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkLookupSummary
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.XingfanParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VOD 检索 P0/P1 加固回归纯 JVM 单测：
 * - P0-1 Ikanbot sourceId 稳定化（增集 / 第 1 集失效 / 同 providerId 重名 flag 消歧）；
 * - P0-3 区分 NotFound 与 Failed（超时 / 网络失败不得伪装为 NotFound）；
 * - P0-4 XingfanParser 搜索卡片年份提取；
 * - P0-6 跨季防静默回退（请求 S2 时来源仅有 S1 必须拒绝）；
 * - P1-5 Stage B 独立超时收敛返回 Failed 而非永久挂起。
 */
class VodRetrievalHardeningTest {

    @Test
    fun `ikanbot sourceId stays stable across episode additions first-episode drop and duplicate flags`() {
        val jsonV1 = """
            {"state":1,"data":{"list":[{"siteId":"siteA","id":"9001","resData":"[{\"flag\":\"jsm3u8\",\"url\":\"第1集${'$'}https://cdn.example.test/e1.m3u8#第2集${'$'}https://cdn.example.test/e2.m3u8\"},{\"flag\":\"jsm3u8\",\"url\":\"第1集${'$'}https://cdn.example.test/b1.m3u8\"}]"}]}}
        """.trimIndent()
        val jsonV2 = """
            {"state":1,"data":{"list":[{"siteId":"siteA","id":"9001","resData":"[{\"flag\":\"jsm3u8\",\"url\":\"第2集${'$'}https://cdn.example.test/e2.m3u8#第3集${'$'}https://cdn.example.test/e3.m3u8\"},{\"flag\":\"jsm3u8\",\"url\":\"第1集${'$'}https://cdn.example.test/b1.m3u8#第2集${'$'}https://cdn.example.test/b2.m3u8\"}]"}]}}
        """.trimIndent()

        val r1 = IkanbotParser.parseGetResN(jsonV1, "9001", "ikanbot", "https://www2.ikanbot.com") as IkanbotResolveParseResult.Success
        val r2 = IkanbotParser.parseGetResN(jsonV2, "9001", "ikanbot", "https://www2.ikanbot.com") as IkanbotResolveParseResult.Success

        assertEquals(2, r1.groups.size)
        assertEquals(2, r2.groups.size)
        // 连载更新 + 第 1 集消失后，sourceId 保持完全一致
        assertEquals(r1.groups[0].sourceId, r2.groups[0].sourceId)
        assertEquals(r1.groups[1].sourceId, r2.groups[1].sourceId)
        assertNotEquals(r1.groups[0].sourceId, r1.groups[1].sourceId)
    }

    @Test
    fun `resolve distinguishes Failed on upstream error from NotFound on clean empty`() {
        val failingLoader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int) = VodPageResult.PageError(page, VodLoadError.TIMEOUT)
            override fun loadDetail(workId: String, detailPageUrl: String) = VodDetailResult.Failure(VodLoadError.TIMEOUT)
            override fun searchPage(query: String, page: Int) = VodSearchPageResult.PageError(page, VodLoadError.TIMEOUT)
        }
        val resolverFailed = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { failingLoader },
        )
        val failedResult = resolverFailed.resolve(VodWorkLookupRequest(workId = "t1", titleZh = "测试剧", year = 2024, mediaType = "tv"))
        assertTrue("站点超时不得伪装为 NotFound", failedResult is VodWorkLookupResult.Failed)

        val emptyLoader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int) = VodPageResult.PageError(page, VodLoadError.UPSTREAM)
            override fun loadDetail(workId: String, detailPageUrl: String) = VodDetailResult.Failure(VodLoadError.UPSTREAM)
            override fun searchPage(query: String, page: Int) = VodSearchPageResult.Success(page, emptyList(), false)
        }
        val resolverEmpty = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { emptyLoader },
        )
        val emptyResult = resolverEmpty.resolve(VodWorkLookupRequest(workId = "t2", titleZh = "冷门剧", year = 2024, mediaType = "tv"))
        assertTrue("全站成功无匹配才允许返回 NotFound", emptyResult is VodWorkLookupResult.NotFound)
    }

    @Test
    fun `xingfan search parser extracts year from subtitle paragraph`() {
        val html = """
            <main>
              <a class="rim-card" href="/tv/12345/">
                <img src="/poster.jpg" alt="花千骨" />
                <span class="vtag">完结</span>
                <p>花千骨</p>
                <p>2015 / 中国大陆 / 古装</p>
              </a>
            </main>
        """.trimIndent()
        val parsed = XingfanParser.parseSearchPage(html, "xingfan", 1) as VodSearchPageResult.Success
        assertEquals(1, parsed.works.size)
        assertEquals(2015, parsed.works.first().year)
    }

    @Test
    fun `cross-season request S2 rejects source that only has S1 without silent fallback`() {
        val s1OnlyDetail = VodWorkDetail(
            siteKey = "xingfan",
            workId = "xf-1",
            title = "庆余年",
            posterUrl = "",
            synopsis = "",
            seasons = listOf(
                VodSeason(
                    seasonNumber = 1,
                    title = "第 1 季",
                    episodes = listOf(
                        VodEpisode("第01集", VodEpisodeRef("xingfan", "xf-1", "s1", "e1", null, "xingfan")),
                    ),
                ),
            ),
        )
        val loader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int) = VodPageResult.PageError(page, VodLoadError.UPSTREAM)
            override fun loadDetail(workId: String, detailPageUrl: String) = VodDetailResult.Success(s1OnlyDetail)
            override fun searchPage(query: String, page: Int) = VodSearchPageResult.Success(
                page,
                listOf(VodWorkSummary("xingfan", "xf-1", "tv", "庆余年", "", "/tv/xf-1.html", year = 2024)),
                false,
            )
        }
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("xingfan"),
            catalogLoaderProvider = { loader },
        )

        val s2Result = resolver.resolve(
            VodWorkLookupRequest(workId = "tmdb-qyn", titleZh = "庆余年", year = 2024, mediaType = "tv", seasonNumber = 2, episodeNumber = 1),
        )
        assertTrue("请求 S2 但来源仅有 S1 必须拒绝映射", s2Result is VodWorkLookupResult.NotFound)
    }

    @Test
    fun `stage B timeout returns Failed promptly instead of hanging forever`() {
        val slowLoader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int) = VodPageResult.PageError(page, VodLoadError.TIMEOUT)
            override fun loadDetail(workId: String, detailPageUrl: String) = VodDetailResult.Failure(VodLoadError.TIMEOUT)
            override fun searchPage(query: String, page: Int): VodSearchPageResult {
                Thread.sleep(1_500)
                return VodSearchPageResult.Success(page, emptyList(), false)
            }
        }
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { slowLoader },
            stageBTimeoutMs = 150L,
        )
        val result = resolver.resolve(VodWorkLookupRequest(workId = "t-slow", titleZh = "慢片", year = 2024, mediaType = "tv"))
        assertTrue("Stage B 超时必须收敛返回 Failed", result is VodWorkLookupResult.Failed)
    }

    @Test
    fun `resolveProgressive honors stageB timeout evicts hung inFlight and recovers on retry`() {
        var blockSearch = true
        val loader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int) = VodPageResult.PageError(page, VodLoadError.TIMEOUT)
            override fun loadDetail(workId: String, detailPageUrl: String) = VodDetailResult.Failure(VodLoadError.TIMEOUT)
            override fun searchPage(query: String, page: Int): VodSearchPageResult {
                if (blockSearch) Thread.sleep(1_500)
                return VodSearchPageResult.Success(page, emptyList(), false)
            }
        }
        val resolver = VodWorkCandidateResolver(
            sitePriority = listOf("ikanbot"),
            catalogLoaderProvider = { loader },
            stageBTimeoutMs = 150L,
        )

        // 1) 首次挂死在 150ms 内超时收敛，isComplete=false 且 failedSites 非空
        val firstLatch = java.util.concurrent.CountDownLatch(1)
        var firstSummary: VodWorkLookupSummary? = null
        resolver.resolveProgressive(
            request = VodWorkLookupRequest(workId = "t-prog-timeout", titleZh = "慢片", year = 2024, mediaType = "tv"),
            onCandidateReady = { _, _ -> },
            onAllCompleted = {
                firstSummary = it
                firstLatch.countDown()
            },
        )
        assertTrue(firstLatch.await(1, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(false, firstSummary?.isComplete)
        assertTrue(firstSummary?.failedSites?.contains("ikanbot") == true)

        // 2) 恢复后第二次重试不被旧 inFlightQueries 毒化，立即成功收敛
        blockSearch = false
        val secondLatch = java.util.concurrent.CountDownLatch(1)
        var secondSummary: VodWorkLookupSummary? = null
        resolver.resolveProgressive(
            request = VodWorkLookupRequest(workId = "t-prog-timeout", titleZh = "慢片", year = 2024, mediaType = "tv"),
            onCandidateReady = { _, _ -> },
            onAllCompleted = {
                secondSummary = it
                secondLatch.countDown()
            },
        )
        assertTrue(secondLatch.await(1, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(true, secondSummary?.isComplete)
    }
}
