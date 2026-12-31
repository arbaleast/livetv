package com.livetv.android.domain.vod.ui

import com.livetv.android.data.vod.PinnedControlConnectResult
import com.livetv.android.data.vod.PinnedControlConnection
import com.livetv.android.data.vod.PinnedControlConnectionOpener
import com.livetv.android.data.vod.PinnedHttp1ControlClient
import com.livetv.android.data.vod.TmdbMetadataClient
import com.livetv.android.data.vod.VodDiscoveryResult
import com.livetv.android.data.vod.VodKeyValueBackend
import com.livetv.android.data.vod.VodMetadataConfigStore
import com.livetv.android.data.vod.VodMetadataDiskCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

class VodSearchHotDiscoveryProviderTest {

    private class InMemoryKv : VodKeyValueBackend {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private fun fakeHttpClient(
        handler: (String) -> String?,
    ): Pair<PinnedHttp1ControlClient, MutableList<String>> {
        val paths = mutableListOf<String>()
        val client = PinnedHttp1ControlClient(
            opener = PinnedControlConnectionOpener { _, _, _ ->
                val reqOut = ByteArrayOutputStream()
                val lazyIn = object : InputStream() {
                    private var delegate: ByteArrayInputStream? = null
                    private fun ensure(): ByteArrayInputStream {
                        val existing = delegate
                        if (existing != null) return existing
                        val reqLine = reqOut.toString(StandardCharsets.UTF_8.name())
                            .lineSequence().firstOrNull().orEmpty()
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        paths += path
                        val body = handler(path)
                        val bytes = if (body == null) {
                            "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                .toByteArray(StandardCharsets.UTF_8)
                        } else {
                            val b = body.toByteArray(StandardCharsets.UTF_8)
                            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n"
                                .toByteArray(StandardCharsets.UTF_8) + b)
                        }
                        return ByteArrayInputStream(bytes).also { delegate = it }
                    }

                    override fun read(): Int = ensure().read()
                    override fun read(b: ByteArray, off: Int, len: Int): Int = ensure().read(b, off, len)
                }
                PinnedControlConnectResult.Opened(PinnedControlConnection(input = lazyIn, output = reqOut))
            },
        )
        return client to paths
    }

    private fun configuredStore(): VodMetadataConfigStore = VodMetadataConfigStore(InMemoryKv()).apply {
        setTmdbReadAccessToken("sample-read-token")
        setCustomApiBaseUrl("https://proxy.example.com")
    }

    @Test
    fun `trending request maps movie and tv but filters person and blank titles`() {
        val dir = Files.createTempDirectory("vod-hot-trending").toFile()
        try {
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { 100_000L })
            val (httpClient, paths) = fakeHttpClient {
                """
                {"page":1,"total_results":1,"results":[
                  {"id":603,"title":"流浪地球2","media_type":"movie","vote_average":7.9,"release_date":"2023-01-22"},
                  {"id":1396,"name":"绝命毒师","media_type":"tv","vote_average":8.9},
                  {"id":287,"name":"布拉德·皮特","media_type":"person"},
                  {"id":999,"title":"","name":"","media_type":"movie"}
                ]}
                """.trimIndent()
            }
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = Executor { it.run() },
            )

            val result = client.discoverTrending() as VodDiscoveryResult.Success

            assertEquals(listOf("/3/trending/all/week?language=zh-CN"), paths)
            assertEquals(listOf("tmdb:movie:603", "tmdb:tv:1396"), result.data.map { it.canonicalId })
            assertEquals(listOf("流浪地球2", "绝命毒师"), result.data.map { it.metadata.titleZh })
            assertEquals(listOf("movie", "tv"), result.data.map { it.mediaType })
            assertFalse(result.data.any { it.metadata.titleZh == "布拉德·皮特" })
            assertFalse(result.fromCache)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `zh hot and trending use dedicated cache keys without cross reading`() {
        val dir = Files.createTempDirectory("vod-hot-cache").toFile()
        try {
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { 100_000L })
            val (httpClient, paths) = fakeHttpClient { null }
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = Executor { it.run() },
            )
            cache.put("tmdb_hot_zh_tv", """{"page":1,"total_results":1,"results":[{"id":101,"name":"华语热剧","vote_average":8.1}]}""")
            cache.put("tmdb_hot_trending", """{"page":1,"total_results":1,"results":[{"id":202,"title":"趋势电影","media_type":"movie"}]}""")

            val zh = client.discoverZhHotTv() as VodDiscoveryResult.Success
            val trending = client.discoverTrending() as VodDiscoveryResult.Success

            assertEquals("华语热剧", zh.data.single().metadata.titleZh)
            assertEquals("tv", zh.data.single().mediaType)
            assertEquals("趋势电影", trending.data.single().metadata.titleZh)
            assertEquals("movie", trending.data.single().mediaType)
            assertTrue(zh.fromCache)
            assertTrue(trending.fromCache)
            assertTrue(paths.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `zh hot request uses discover tv with original language filter`() {
        val dir = Files.createTempDirectory("vod-hot-zh").toFile()
        try {
            val cache = VodMetadataDiskCache(dir = dir, clockMs = { 100_000L })
            val (httpClient, paths) = fakeHttpClient {
                """{"page":1,"total_results":1,"results":[{"id":303,"name":"繁花","vote_average":8.4}]}"""
            }
            val client = TmdbMetadataClient(
                configStore = configuredStore(),
                diskCache = cache,
                httpClient = httpClient,
                backgroundExecutor = Executor { it.run() },
            )

            val result = client.discoverZhHotTv() as VodDiscoveryResult.Success

            assertEquals(
                listOf("/3/discover/tv?language=zh-CN&with_original_language=zh&sort_by=popularity.desc&page=1"),
                paths,
            )
            assertEquals("繁花", result.data.single().metadata.titleZh)
            assertEquals("tmdb:tv:303", result.data.single().canonicalId)
        } finally {
            dir.deleteRecursively()
        }
    }
}
