package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodWorkSummary
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 4 L1 本地豆瓣缓存只读叠加：命中增强、未命中保持、零网络与不写图片字段。 */
class VodCatalogDoubanCacheOverlayTest {

    private fun work(
        id: String,
        title: String = "TMDB 标题",
        categoryId: String = "tv",
        doubanRating: Double? = null,
    ) = VodWorkSummary(
        siteKey = "tmdb",
        workId = id,
        categoryId = categoryId,
        title = title,
        posterUrl = "https://img.example.test/tmdb.jpg",
        detailPageUrl = "",
        backdropUrl = "https://img.example.test/tmdb-bg.jpg",
        tmdbRating = 8.5,
        doubanRating = doubanRating,
    )

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    @Test
    fun `fresh and stale local douban cache overlays title and rating without touching tmdb images`() {
        val dir = tempDir("l1-overlay-hit")
        try {
            var now = 1_000_000L
            val cache = VodMetadataDiskCache(
                dir = File(dir, "cache").apply { mkdirs() },
                clockMs = { now },
            )
            val link = DoubanLinkIndex(
                File(dir, DoubanLinkIndex.FILE_NAME),
                clockMs = { now },
            )
            link.recordManual("tv:100", "1292052", "fp", 1)
            cache.put(
                "douban:detail:1292052",
                """{"titleZh":"豆瓣中文标题","rating":9.1,"posterUrl":"https://img.douban.invalid/p.jpg"}""",
            )
            val original = work("100")
            val overlay = VodCatalogDoubanCacheOverlay(link, cache)

            val fresh = overlay.overlay("tv", listOf(original)).single()
            assertEquals("豆瓣中文标题", fresh.title)
            assertEquals(9.1, fresh.doubanRating ?: 0.0, 0.0)
            assertEquals("https://img.example.test/tmdb.jpg", fresh.posterUrl)
            assertEquals("https://img.example.test/tmdb-bg.jpg", fresh.backdropUrl)
            assertEquals(8.5, fresh.tmdbRating ?: 0.0, 0.0)
            assertEquals("100", fresh.workId)
            assertEquals("tmdb", fresh.siteKey)

            now += VodMetadataDiskCache.DOUBAN_DETAIL_FRESH_TTL_MS + 1L
            val stale = overlay.overlay("tv", listOf(original)).single()
            assertEquals("Stale 缓存仍允许展示增强", "豆瓣中文标题", stale.title)
            assertEquals(9.1, stale.doubanRating ?: 0.0, 0.0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `missing negative or evicted local cache keeps tmdb card untouched`() {
        val dir = tempDir("l1-overlay-miss")
        try {
            var now = 1_000_000L
            val cache = VodMetadataDiskCache(
                dir = File(dir, "cache").apply { mkdirs() },
                clockMs = { now },
            )
            val link = DoubanLinkIndex(
                File(dir, DoubanLinkIndex.FILE_NAME),
                clockMs = { now },
            )
            val overlay = VodCatalogDoubanCacheOverlay(link, cache)

            val noLink = work("100")
            assertEquals(noLink, overlay.overlay("tv", listOf(noLink)).single())

            link.recordNotFound("tv:101", "fp", 1, "2020-01-01")
            val notFound = work("101")
            assertEquals(notFound, overlay.overlay("tv", listOf(notFound)).single())

            link.recordAmbiguous("tv:102", "fp", 1)
            val ambiguous = work("102")
            assertEquals(ambiguous, overlay.overlay("tv", listOf(ambiguous)).single())

            link.recordLinked("tv:103", "333", "P1", "fp", 1)
            val noDetail = work("103")
            assertEquals(noDetail, overlay.overlay("tv", listOf(noDetail)).single())

            link.recordLinked("tv:104", "444", "P1", "fp", 1)
            cache.put("douban:detail:444", """{"titleZh":"会过期","rating":8.8}""")
            now += VodMetadataDiskCache.DEFAULT_MAX_RETENTION_MS
            val expired = work("104")
            assertEquals(expired, overlay.overlay("tv", listOf(expired)).single())

            link.recordManual("tv:105", "555", "fp", 1)
            cache.put("douban:detail:555", """{"titleZh":null,"rating":null}""")
            val nullPayload = work("105")
            assertEquals("null 字段不得污染卡片", nullPayload, overlay.overlay("tv", listOf(nullPayload)).single())
            assertNull(overlay.overlay("tv", listOf(nullPayload)).single().doubanRating)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `list without any enhancement returns same list and zero network calls`() {
        val dir = tempDir("l1-overlay-zero")
        try {
            var now = 1_000_000L
            val cache = VodMetadataDiskCache(
                dir = File(dir, "cache").apply { mkdirs() },
                clockMs = { now },
            )
            val link = DoubanLinkIndex(
                File(dir, DoubanLinkIndex.FILE_NAME),
                clockMs = { now },
            )
            val works = listOf(work("100"), work("200", categoryId = "movie"))
            val overlay = VodCatalogDoubanCacheOverlay(link, cache)

            val gatewayCalls = AtomicInteger(0)
            val transportCalls = AtomicInteger(0)
            val gateway = object : DoubanMetadataGateway {
                override fun fetchByDoubanId(
                    doubanId: String,
                    mediaType: DoubanMediaType,
                ): DoubanGatewayResult {
                    gatewayCalls.incrementAndGet()
                    return DoubanGatewayResult.Disabled
                }

                override fun matchAndFetch(anchor: DoubanMatchAnchor): DoubanGatewayResult {
                    gatewayCalls.incrementAndGet()
                    return DoubanGatewayResult.Disabled
                }
            }
            val transport = object : DoubanTransport {
                override fun search(
                    query: String,
                    mediaType: DoubanMediaType,
                    year: Int?,
                    limit: Int,
                ): DoubanTransportResult {
                    transportCalls.incrementAndGet()
                    return DoubanTransportResult.NotFound
                }

                override fun subject(
                    doubanId: String,
                    mediaType: DoubanMediaType,
                ): DoubanTransportResult {
                    transportCalls.incrementAndGet()
                    return DoubanTransportResult.NotFound
                }
            }

            val result = overlay.overlay("tv", works)
            assertSame(works, result)
            assertEquals(0, gatewayCalls.get())
            assertEquals(0, transportCalls.get())
            assertFalse(result.any { it.doubanRating != null })
            assertTrue(result.all { it.posterUrl.startsWith("https://img.example.test/tmdb") })

            val controller = File(
                "src/main/java/com/livetv/android/ui/vod/VodCatalogPaneController.kt",
            ).readText(Charsets.UTF_8)
            assertFalse("L1 控制器不得引用豆瓣网关", controller.contains("DoubanMetadataGateway"))
            assertFalse("L1 控制器不得引用豆瓣客户端", controller.contains("DoubanMetadataClient"))
            assertFalse("L1 控制器不得引用豆瓣传输", controller.contains("DoubanTransport"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
