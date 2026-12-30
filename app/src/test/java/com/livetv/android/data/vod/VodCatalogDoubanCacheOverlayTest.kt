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

    @Test
    fun `second overlay hits in-memory lru without touching disk and expires after local ttl`() {
        val dir = tempDir("l1-overlay-lru")
        try {
            var now = 1_000_000L
            val cacheDir = File(dir, "cache").apply { mkdirs() }
            val cache = VodMetadataDiskCache(dir = cacheDir, clockMs = { now })
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.recordManual("tv:200", "20001", "fp", 1)
            cache.put("douban:detail:20001", """{"titleZh":"内存标题","rating":9.4}""")
            val overlay = VodCatalogDoubanCacheOverlay(link, cache, clockMs = { now })

            val first = overlay.overlay("tv", listOf(work("200"))).single()
            assertEquals("内存标题", first.title)
            assertEquals(9.4, first.doubanRating ?: 0.0, 0.0)

            // 删除磁盘文件后再次叠加：仍应命中内存 LRU，证明第二次没有 getEntry 读盘。
            cacheDir.listFiles()?.forEach { it.delete() }
            val second = overlay.overlay("tv", listOf(work("200"))).single()
            assertEquals("内存标题", second.title)
            assertEquals(9.4, second.doubanRating ?: 0.0, 0.0)

            now += 5L * 60L * 1000L + 1L
            val expired = overlay.overlay("tv", listOf(work("200"))).single()
            assertEquals("本地 LRU 过期后磁盘文件已删除，应回到原始卡片", work("200"), expired)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `lru evicts least recently used entry when exceeding configured capacity`() {
        val dir = tempDir("l1-overlay-lru-evict")
        try {
            var now = 1_000_000L
            val cacheDir = File(dir, "cache").apply { mkdirs() }
            val cache = VodMetadataDiskCache(dir = cacheDir, clockMs = { now })
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            val ids = mapOf("301" to "30001", "302" to "30002", "303" to "30003")
            ids.forEach { (workId, doubanId) ->
                link.recordManual("tv:$workId", doubanId, "fp", 1)
                cache.put("douban:detail:$doubanId", """{"titleZh":"标题$workId","rating":8.8}""")
            }
            val overlay = VodCatalogDoubanCacheOverlay(
                link,
                cache,
                clockMs = { now },
                maxEntries = 2,
            )
            val works = ids.keys.map { work(it) }
            assertEquals(3, overlay.overlay("tv", works).size)

            cacheDir.listFiles()?.forEach { it.delete() }
            val result = overlay.overlay("tv", works).associateBy { it.workId }
            assertEquals("301 已最久未用应被淘汰，磁盘已删则回退原始卡片", work("301"), result["301"])
            assertEquals("标题302", result["302"]?.title)
            assertEquals("标题303", result["303"]?.title)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `put invalidation only refreshes the overwritten douban id`() {
        val dir = tempDir("l1-overlay-invalidate-one")
        try {
            var now = 1_000_000L
            val cacheDir = File(dir, "cache").apply { mkdirs() }
            var overlayRef: VodCatalogDoubanCacheOverlay? = null
            val cache = VodMetadataDiskCache(
                dir = cacheDir,
                clockMs = { now },
                onDoubanDetailInvalidated = { doubanId ->
                    overlayRef?.invalidateDoubanDetail(doubanId)
                },
            )
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.recordManual("tv:401", "40001", "fp", 1)
            link.recordManual("tv:402", "40002", "fp", 1)
            cache.put("douban:detail:40001", """{"titleZh":"旧标题1","rating":8.1}""")
            cache.put("douban:detail:40002", """{"titleZh":"旧标题2","rating":8.2}""")
            val overlay = VodCatalogDoubanCacheOverlay(link, cache, clockMs = { now })
            overlayRef = overlay
            overlay.overlay("tv", listOf(work("401"), work("402")))

            cacheDir.listFiles()?.forEach { it.delete() }
            cache.put("douban:detail:40001", """{"titleZh":"新标题1","rating":9.6}""")

            val result = overlay.overlay("tv", listOf(work("401"), work("402")))
                .associateBy { it.workId }
            assertEquals("仅 40001 失效后重新读盘", "新标题1", result["401"]?.title)
            assertEquals(9.6, result["401"]?.doubanRating ?: 0.0, 0.0)
            assertEquals("40002 仍命中内存 LRU", "旧标题2", result["402"]?.title)
            assertEquals(8.2, result["402"]?.doubanRating ?: 0.0, 0.0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `clear invalidation empties entire overlay lru`() {
        val dir = tempDir("l1-overlay-invalidate-all")
        try {
            var now = 1_000_000L
            val cacheDir = File(dir, "cache").apply { mkdirs() }
            var overlayRef: VodCatalogDoubanCacheOverlay? = null
            val cache = VodMetadataDiskCache(
                dir = cacheDir,
                clockMs = { now },
                onDoubanDetailInvalidated = { doubanId ->
                    overlayRef?.invalidateDoubanDetail(doubanId)
                },
            )
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.recordManual("tv:501", "50001", "fp", 1)
            cache.put("douban:detail:50001", """{"titleZh":"清空前","rating":8.5}""")
            val overlay = VodCatalogDoubanCacheOverlay(link, cache, clockMs = { now })
            overlayRef = overlay
            assertEquals("清空前", overlay.overlay("tv", listOf(work("501"))).single().title)

            cache.clear()
            val after = overlay.overlay("tv", listOf(work("501"))).single()
            assertEquals("clear 后 LRU 必须清空且磁盘无缓存，回到原始卡片", work("501"), after)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `linkIndex douban id switch bypasses old lru entry immediately`() {
        val dir = tempDir("l1-overlay-switch-id")
        try {
            var now = 1_000_000L
            val cacheDir = File(dir, "cache").apply { mkdirs() }
            val cache = VodMetadataDiskCache(dir = cacheDir, clockMs = { now })
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.recordManual("tv:600", "60001", "fp", 1)
            cache.put("douban:detail:60001", """{"titleZh":"旧豆瓣","rating":8.0}""")
            cache.put("douban:detail:60002", """{"titleZh":"新豆瓣","rating":9.0}""")
            val overlay = VodCatalogDoubanCacheOverlay(link, cache, clockMs = { now })
            assertEquals("旧豆瓣", overlay.overlay("tv", listOf(work("600"))).single().title)

            link.recordManual("tv:600", "60002", "fp", 1)
            val switched = overlay.overlay("tv", listOf(work("600"))).single()
            assertEquals("新豆瓣", switched.title)
            assertEquals(9.0, switched.doubanRating ?: 0.0, 0.0)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `local lru ttl expiry re-reads a newer disk payload`() {
        val dir = tempDir("l1-overlay-ttl")
        try {
            var now = 1_000_000L
            val cacheDir = File(dir, "cache").apply { mkdirs() }
            val cache = VodMetadataDiskCache(dir = cacheDir, clockMs = { now })
            val link = DoubanLinkIndex(File(dir, DoubanLinkIndex.FILE_NAME), clockMs = { now })
            link.recordManual("tv:700", "70001", "fp", 1)
            cache.put("douban:detail:70001", """{"titleZh":"旧磁盘标题","rating":8.3}""")
            val overlay = VodCatalogDoubanCacheOverlay(link, cache, clockMs = { now })
            assertEquals("旧磁盘标题", overlay.overlay("tv", listOf(work("700"))).single().title)

            cache.put("douban:detail:70001", """{"titleZh":"新磁盘标题","rating":9.7}""")
            now += 5L * 60L * 1000L + 1L
            val refreshed = overlay.overlay("tv", listOf(work("700"))).single()
            assertEquals("本地 TTL 到期后应回源读盘", "新磁盘标题", refreshed.title)
            assertEquals(9.7, refreshed.doubanRating ?: 0.0, 0.0)
        } finally {
            dir.deleteRecursively()
        }
    }
}
