package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodSiteError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** Phase 1 数据层配置安全校验、磁盘缓存与本地零账号收藏/历史纯 JVM 单测。 */
class VodMetadataAndLibraryStoreTest {

    private class InMemoryKv : VodKeyValueBackend {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    @Test
    fun `metadata config store rejects http private ip loopback and resolves entry states`() {
        val kv = InMemoryKv()
        val store = VodMetadataConfigStore(kv)

        assertFalse(store.isConfigured())
        assertEquals(VodDiscoveryEntryState.HIDDEN_UNCONFIGURED, store.resolveEntryState(isOnline = true, hasCache = true))

        assertFalse("拒绝明文 HTTP", store.setCustomApiBaseUrl("http://tmdb-proxy.example.com/3"))
        assertFalse("拒绝回环 IP", store.setCustomApiBaseUrl("https://127.0.0.1/3"))
        assertFalse("拒绝私网 IP", store.setCustomApiBaseUrl("https://192.168.1.10/3"))
        assertFalse("拒绝私网 10 段", store.setCustomImageBaseUrl("https://10.0.0.5/t/p"))
        assertFalse("拒绝 userinfo", store.setCustomApiBaseUrl("https://user:pass@proxy.example.com/3"))
        assertNull(store.getCustomApiBaseUrl())

        // 默认空反代时直连 TMDB 官方 API 与图片域名
        assertEquals(VodMetadataConfigStore.DEFAULT_TMDB_API_BASE_URL, store.effectiveApiBaseUrl())
        assertEquals(VodMetadataConfigStore.DEFAULT_TMDB_IMAGE_BASE_URL, store.effectiveImageBaseUrl())

        assertTrue("接受合法 HTTPS 反代", store.setCustomApiBaseUrl("https://tmdb-proxy.example.com/3/"))
        assertEquals("https://tmdb-proxy.example.com/3", store.effectiveApiBaseUrl())
        assertEquals("https://tmdb-proxy.example.com/t/p", store.effectiveImageBaseUrl())

        // 仅配置根域名反代时（无 /3、无单独图片反代），API 与 /t/p 图片基址均自动对齐且无双斜杠
        assertTrue(store.setCustomApiBaseUrl("https://proxy.example.org/"))
        assertEquals("https://proxy.example.org/3", store.effectiveApiBaseUrl())
        assertEquals("https://proxy.example.org/t/p", store.effectiveImageBaseUrl())

        // 显式图片反代同样去除尾斜杠并补齐 /t/p
        assertTrue(store.setCustomImageBaseUrl("https://img-proxy.example.com/"))
        assertEquals("https://img-proxy.example.com/t/p", store.effectiveImageBaseUrl())
        assertTrue(store.setCustomImageBaseUrl(null))

        // 读取期防御：若磁盘被篡改为非法地址，读取自动忽略回退默认
        kv.map["tmdb_custom_api_base_url"] = "http://127.0.0.1:8080"
        assertNull(store.getCustomApiBaseUrl())
        assertEquals(VodMetadataConfigStore.DEFAULT_TMDB_API_BASE_URL, store.effectiveApiBaseUrl())
        assertEquals(VodMetadataConfigStore.DEFAULT_TMDB_IMAGE_BASE_URL, store.effectiveImageBaseUrl())

        store.setTmdbReadAccessToken("sample-read-token")
        assertTrue(store.isConfigured())
        assertEquals(VodDiscoveryEntryState.READY_ONLINE, store.resolveEntryState(isOnline = true, hasCache = false))
        assertEquals(VodDiscoveryEntryState.OFFLINE_CACHE, store.resolveEntryState(isOnline = false, hasCache = true))
        assertEquals(VodDiscoveryEntryState.OFFLINE_RETRYABLE, store.resolveEntryState(isOnline = false, hasCache = false))
    }

    @Test
    fun `metadata disk cache writes atomically and honors ttl expiration`() {
        val dir = Files.createTempDirectory("vod-meta-cache-test").toFile()
        try {
            var now = 10_000L
            val cache = VodMetadataDiskCache(dir = dir, ttlMs = 5_000L, clockMs = { now })
            assertTrue(cache.put("tmdb:discover:tv:1", """{"page":1,"total_results":1,"results":[]}"""))
            assertEquals("""{"page":1,"total_results":1,"results":[]}""", cache.get("tmdb:discover:tv:1"))

            now += 4_999L
            assertTrue(cache.hasFresh("tmdb:discover:tv:1"))

            now += 1L
            assertNull("TTL 到期后返回 null 并自清", cache.get("tmdb:discover:tv:1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `tmdb client serves fresh disk cache offline and rejects unconfigured requests`() {
        val dir = Files.createTempDirectory("vod-tmdb-client-test").toFile()
        try {
            val store = VodMetadataConfigStore(InMemoryKv())
            val cache = VodMetadataDiskCache(dir = dir, ttlMs = 60_000L, clockMs = { 1_000L })
            val client = TmdbMetadataClient(configStore = store, diskCache = cache)

            val unconfigured = client.discover("tv", 1)
            assertTrue(unconfigured is VodDiscoveryResult.Failure)
            assertEquals(VodSiteError.GeoOrRoleBlocked, (unconfigured as VodDiscoveryResult.Failure).error)

            store.setTmdbReadAccessToken("read-token")
            cache.put(
                "tmdb:discover:tv:1",
                """{"page":1,"total_results":1,"results":[{"id":12345,"name":"测试剧集","original_name":"Test Show","poster_path":"/p.jpg","vote_average":8.5}]}""",
            )
            val result = client.discover("tv", 1)
            assertTrue(result is VodDiscoveryResult.Success)
            val success = result as VodDiscoveryResult.Success
            assertTrue(success.fromCache)
            assertEquals(1, success.data.size)
            assertEquals("测试剧集", success.data.first().metadata.titleZh)
            assertEquals("https://image.tmdb.org/t/p/w342/p.jpg", success.data.first().metadata.posterUrl)
            assertEquals(8.5, success.data.first().metadata.tmdbRating ?: 0.0, 0.0001)
            assertNull(success.data.first().metadata.doubanRating)

            // 配置自定义 HTTPS 反代后，海报 URL 自动切换至反代 /t/p 路径且无双斜杠
            assertTrue(store.setCustomApiBaseUrl("https://proxy.example.org/"))
            val proxied = client.discover("tv", 1) as VodDiscoveryResult.Success
            assertEquals("https://proxy.example.org/t/p/w342/p.jpg", proxied.data.first().metadata.posterUrl)

            // 老剧季集 JSON 含 null name/poster_path 及 canonical 前缀 tmdb:tv:18835 时空安全兜底
            cache.put(
                "tmdb:season:18835:1",
                """{"name":null,"poster_path":null,"episodes":[{"episode_number":1,"name":null,"still_path":null},{"episode_number":2,"name":"第2集","overview":null}]}""",
            )
            val season = client.loadSeason("tmdb:tv:18835", 1) as VodDiscoveryResult.Success
            assertEquals("第 1 季", season.data.title)
            assertEquals("", season.data.posterUrl)
            assertEquals(listOf("第 1 集", "第2集"), season.data.episodes.map { it.title })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `local library store persists zero account favorites and watch history without urls`() {
        var now = 1_000L
        val store = VodLocalLibraryStore(InMemoryKv(), clockMs = { now })

        assertTrue(store.toggleFavorite("tmdb:tv:101"))
        now += 100L
        assertTrue(store.toggleFavorite("tmdb:movie:202"))
        assertEquals(listOf("tmdb:movie:202", "tmdb:tv:101"), store.loadFavorites().map { it.workId })
        assertFalse(store.toggleFavorite("tmdb:tv:101"))
        assertEquals(listOf("tmdb:movie:202"), store.loadFavorites().map { it.workId })

        store.recordWatchProgress("tmdb:tv:101", seasonNumber = 1, episodeNumber = 3, positionMs = 45_000L)
        val history = store.loadWatchHistory()
        assertEquals(1, history.size)
        assertEquals(1, history.first().seasonNumber)
        assertEquals(3, history.first().episodeNumber)
        assertEquals(45_000L, history.first().positionMs)

        assertThrows(IllegalArgumentException::class.java) {
            store.toggleFavorite("https://cdn.example.test/live.m3u8?token=secret")
        }
    }
}
