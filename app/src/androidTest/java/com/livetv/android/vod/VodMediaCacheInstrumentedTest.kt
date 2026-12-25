package com.livetv.android.vod

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.stream.StaticStreamResolver
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSourceResolver
import com.livetv.android.media.NoRetryOnClientErrorPolicy
import com.livetv.android.media.ScopedHeaderDataSourceFactory
import com.livetv.android.media.VodCacheIdentity
import com.livetv.android.media.VodCacheKeyFactory
import com.livetv.android.media.VodHlsDataSourceFactory
import com.livetv.android.media.VodMediaCache
import com.livetv.android.media.VodNonRedirectingHttpDataSourceFactory
import com.livetv.android.media.VodUrlValidatingDataSourceFactory
import com.livetv.android.player.NativePlayerUiState
import com.livetv.android.player.PlaybackState
import com.livetv.android.player.PlayerEvent
import com.livetv.android.player.PlayerManager
import com.livetv.android.player.PlayerManagerListener
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Step 3b 点播媒体缓存 12 条真实本机回环验收测试。
 *
 * 全部使用真实 [SimpleCache] + [StandaloneDatabaseProvider] + [MetadataSanitizingCache]
 * + [CacheDataSource]，在隔离的 `cacheDir/vod_media_cache_test_<uuid>` 下运行，
 * 使用 `vod-test-loopback.p12` 自签 TLS 回环服务，并仅注入测试依赖
 * （自定义目录/容量/故障 Cache 与回环 urlSafetyCheck），不修改任何全局 TLS 默认值。
 *
 * 每次用例结束释放 PlayerManager / ExoPlayer / SimpleCache 并删除隔离目录与索引行。
 */
@RunWith(AndroidJUnit4::class)
@UnstableApi
class VodMediaCacheInstrumentedTest {

    private lateinit var appContext: Context
    private lateinit var assetContext: Context
    private lateinit var server: VodLoopbackServer
    private lateinit var cacheDir: File
    private lateinit var dbProvider: StandaloneDatabaseProvider
    private lateinit var rawCache: SimpleCache
    private lateinit var faultCache: VodLoopbackFaultCache
    private lateinit var cache: Cache
    private lateinit var cacheManager: VodMediaCache
    private lateinit var clientConfigurator: (HttpURLConnection) -> Unit
    private lateinit var identity: VodCacheIdentity

    private lateinit var mp4: ByteArray
    private lateinit var ts: ByteArray
    private lateinit var largeBody: ByteArray
    private val managers = mutableListOf<PlayerManager>()
    private val exoPlayers = mutableListOf<ExoPlayer>()

    @Before
    fun setUp() {
        appContext = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        assetContext = InstrumentationRegistry.getInstrumentation().context
        assetContext.assets.open("vod-test-loopback.p12").use { VodLoopbackTls.init(it) }
        clientConfigurator = VodLoopbackTls.createClientConfigurator()
        mp4 = assetContext.assets.open("vod-sample.mp4").readBytes()
        ts = assetContext.assets.open("vod-sample0.ts").readBytes()
        // 保留首个完整 MP4 头与 sample table，仅在其后的填充区做字节扰动，
        // 使 ProgressiveMediaPeriod 的时长/ Seek 字节换算保持有效。
        largeBody = ByteArray(192 * 1024) { i ->
            if (i < mp4.size) mp4[i] else (mp4[i % mp4.size] + (i ushr 8)).toByte()
        }

        server = VodLoopbackServer(
            useTls = true,
            tlsFactory = VodLoopbackTls.createServerSocketFactory(),
        ).apply { start() }

        cacheDir = File(appContext.cacheDir, "vod_media_cache_test_${UUID.randomUUID()}")
        dbProvider = StandaloneDatabaseProvider(appContext)
        rawCache = SimpleCache(cacheDir, LeastRecentlyUsedCacheEvictor(16L * 1024 * 1024), dbProvider)
        faultCache = VodLoopbackFaultCache(rawCache)
        cacheManager = VodMediaCache(
            appContext = appContext,
            cacheDir = cacheDir,
            maxBytes = 16L * 1024 * 1024,
            injectedCache = faultCache,
            databaseProvider = dbProvider,
        ).apply { urlSafetyCheck = VodLoopbackTls.loopbackUrlSafetyCheck() }
        VodMediaCache.installForTesting(cacheManager)
        cache = requireNotNull(cacheManager.getCacheOrNull())
        identity = VodCacheIdentity(
            siteKey = "loopback-site",
            workId = "work-media",
            seasonNumber = 1,
            episodeNumber = 1,
            providerId = "prov-loop",
            sourceId = "src-loop",
            episodeId = "ep-loop",
        )
    }

    @After
    fun tearDown() {
        runOnMainSync {
            managers.forEach { it.release() }
            managers.clear()
            exoPlayers.forEach { it.release() }
            exoPlayers.clear()
        }
        VodMediaCache.installForTesting(null)
        server.close()
        rawCache.release()
        SimpleCache.delete(cacheDir, dbProvider)
    }

    // ---------------- 共用接缝 ----------------

    private fun runOnMainSync(block: () -> Unit) =
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    private fun scopedFactory(
        configurator: (HttpURLConnection) -> Unit = clientConfigurator,
    ): ScopedHeaderDataSourceFactory {
        val delegate = VodNonRedirectingHttpDataSourceFactory(10_000, 10_000).apply {
            connectionConfigurator = configurator
        }
        return ScopedHeaderDataSourceFactory(
            delegate = delegate,
            headers = emptyMap(),
            allowedHostSuffixes = setOf("127.0.0.1", "localhost"),
            requireHttps = true,
            urlSafetyCheck = VodLoopbackTls.loopbackUrlSafetyCheck(),
        )
    }

    private fun dataSpec(
        url: String,
        position: Long = 0L,
        length: Long = C.LENGTH_UNSET.toLong(),
        headers: Map<String, String> = emptyMap(),
    ): DataSpec = DataSpec.Builder()
        .setUri(Uri.parse(url))
        .setPosition(position)
        .setLength(length)
        .setHttpRequestHeaders(headers)
        .build()

    private fun readAll(dataSource: DataSource, spec: DataSpec): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        try {
            val declared = dataSource.open(spec)
            val buf = ByteArray(8192)
            while (true) {
                val n = dataSource.read(buf, 0, buf.size)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            assertTrue("open 返回值合法", declared >= 0L || declared == C.LENGTH_UNSET.toLong())
        } finally {
            dataSource.close()
        }
        return out.toByteArray()
    }

    private fun cachedFactory(
        kind: String,
        id: VodCacheIdentity = identity,
        upstream: DataSource.Factory = scopedFactory(),
        activeKeys: MutableCollection<String>? = null,
    ): CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(cache)
        .setUpstreamDataSourceFactory(upstream)
        .setCacheKeyFactory(VodCacheKeyFactory(kind, id, activeKeys ?: mutableListOf()))
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    private fun validatingCachedFactory(
        kind: String,
        id: VodCacheIdentity = identity,
        safetyCheck: (String) -> Boolean = VodLoopbackTls.loopbackUrlSafetyCheck(),
    ): DataSource.Factory = VodUrlValidatingDataSourceFactory(
        delegate = cachedFactory(kind, id),
        requireHttps = true,
        urlSafetyCheck = safetyCheck,
    )

    private fun hlsFactory(
        id: VodCacheIdentity = identity,
        cached: DataSource.Factory = cachedFactory("hls", id),
    ): VodHlsDataSourceFactory = VodHlsDataSourceFactory(
        cachedDataSourceFactory = cached,
        upstreamDataSourceFactory = scopedFactory(),
        requireHttps = true,
        urlSafetyCheck = VodLoopbackTls.loopbackUrlSafetyCheck(),
    )

    private fun playSource(source: androidx.media3.exoplayer.source.MediaSource): PlayResult {
        val result = PlayResult()
        val player = ExoPlayer.Builder(appContext).build()
        exoPlayers.add(player)
        val latch = CountDownLatch(1)
        runOnMainSync {
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                        latch.countDown()
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    result.error = error
                    latch.countDown()
                }
            })
            player.setMediaSource(source)
            player.setPlayWhenReady(false)
            player.prepare()
        }
        assertTrue("播放器应在 20s 内进入 READY/ENDED", latch.await(20L, TimeUnit.SECONDS))
        assertNull("播放器不应报错", result.error)
        if (result.error == null) {
            var state = Player.STATE_IDLE
            runOnMainSync { state = player.playbackState }
            assertEquals("播放器应成功起播", Player.STATE_READY, state)
        }
        return result
    }

    private fun playHls(url: String, factory: VodHlsDataSourceFactory = hlsFactory()) {
        playSource(
            HlsMediaSource.Factory(factory)
                .setLoadErrorHandlingPolicy(NoRetryOnClientErrorPolicy())
                .createMediaSource(MediaItem.fromUri(url)),
        )
    }

    private class PlayResult {
        @Volatile
        var error: PlaybackException? = null
    }

    private class FallbackProbe : PlayerManagerListener {
        val ready = CountDownLatch(1)
        val fatal = CountDownLatch(1)
        val retrying = AtomicInteger(0)
        val fatalStates = AtomicInteger(0)

        override fun onStateChanged(state: NativePlayerUiState) {
            when (state.playbackState) {
                is PlaybackState.Playing -> ready.countDown()
                is PlaybackState.Error -> {
                    fatalStates.incrementAndGet()
                    fatal.countDown()
                }
                else -> Unit
            }
        }

        override fun onEvent(event: PlayerEvent) {
            if (event is PlayerEvent.Retrying) retrying.incrementAndGet()
        }
    }

    private fun newFallbackManager(
        probe: FallbackProbe,
        configurator: (HttpURLConnection) -> Unit,
    ): PlayerManager = PlayerManager(
        context = appContext,
        vodConnectionConfigurator = configurator,
        vodUrlSafetyCheckOverride = VodLoopbackTls.loopbackUrlSafetyCheck(),
        vodMediaCache = cacheManager,
    ).also { pm ->
        managers.add(pm)
        pm.onPlayerChanged = { /* 回环测试无需 Surface 绑定 */ }
        pm.listener = probe
    }

    private fun fixedResolver(url: String): VodSourceResolver = object : VodSourceResolver {
        override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean) = VodResolveResult.Success(
            VodResolvedSession(
                ref,
                listOf(
                    VodLineCandidate(
                        url,
                        0,
                        mimeType = "video/mp4",
                        urlSafety = UrlSafetyState.VALIDATED_HTTPS,
                    ),
                ),
                resolvedAtMs = 0L,
            ),
        )
    }

    private val fallbackRef = VodEpisodeRef("loopback-site", "work-media", "src-loop", "ep-loop", "/play/loop")

    /** 断言 SQLite 索引与缓存目录元数据中不含 exo_redir 或指定明文签名。 */
    private fun assertNoForbiddenMetadataInDisk(vararg forbiddenTokens: String) {
        val dbFile = appContext.getDatabasePath(StandaloneDatabaseProvider.DATABASE_NAME)
        if (dbFile.exists()) {
            // Media3 1.4.1 按每个缓存实例 UID 后缀建表（ExoPlayerCacheIndex<hexUid>），
            // 因此从 sqlite_master 枚举全部索引表，确保旧表与当前表都被扫描。
            val rows = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                val tables = mutableListOf<String>()
                db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type = 'table' AND name LIKE 'ExoPlayerCacheIndex%'",
                    null,
                ).use { cursor ->
                    while (cursor.moveToNext()) tables.add(cursor.getString(0))
                }
                val result = mutableListOf<ByteArray>()
                for (table in tables) {
                    db.rawQuery("SELECT key, metadata FROM \"$table\"", null).use { cursor ->
                        while (cursor.moveToNext()) {
                            result.add(cursor.getString(0).toByteArray(Charsets.UTF_8))
                            result.add(cursor.getBlob(1) ?: ByteArray(0))
                        }
                    }
                }
                result
            }
            for (row in rows) {
                for (token in forbiddenTokens.asList() + "exo_redir") {
                    assertFalse(
                        "SQLite 索引不得包含明文 $token",
                        row.asciiContains(token),
                    )
                }
            }
        }
        cacheDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val bytes = file.readBytes()
            for (token in forbiddenTokens.asList() + "exo_redir") {
                assertFalse(
                    "缓存目录文件 ${file.name} 不得包含明文 $token",
                    bytes.asciiContains(token),
                )
            }
        }
    }

    private fun ByteArray.asciiContains(token: String): Boolean =
        String(this, Charsets.ISO_8859_1).contains(token)

    // ---------------- 12 条验收场景 ----------------

    /** 1. MP4 首次播放写盘，exo_len 落库，exo_redir 缺失，缓存命中前真实请求一次。 */
    @Test
    fun scenario01_mp4FirstPlayWritesDiskWithContentLength() {
        server.route("/vod.mp4", VodLoopbackServer.Response.ok(mp4, "video/mp4"))
        val url = server.url("/vod.mp4?token=first_sig&expires=100")
        val key = VodCacheKeyFactory("prog", identity).buildCacheKey(dataSpec(url))

        val got = readAll(validatingCachedFactory("prog", identity).createDataSource(), dataSpec(url))
        assertArrayEquals(mp4, got)
        assertEquals(1, server.requestCount("/vod.mp4"))
        assertTrue(server.requestsTo("/vod.mp4").first().rawQuery.contains("first_sig"))

        assertTrue("应写入磁盘缓存", cache.isCached(key, 0L, mp4.size.toLong()))
        assertEquals(mp4.size.toLong(), ContentMetadata.getContentLength(cache.getContentMetadata(key)))
        assertNull(ContentMetadata.getRedirectedUri(cache.getContentMetadata(key)))
        assertTrue(cache.cacheSpace >= mp4.size.toLong())
        assertNoForbiddenMetadataInDisk("first_sig")
    }

    /** 2. 仅动态签名变化：Key 不变，命中缓存，服务端零请求。 */
    @Test
    fun scenario02_mp4SignatureChangeReusesCacheWithZeroRequests() {
        server.route("/vod.mp4", VodLoopbackServer.Response.ok(mp4, "video/mp4"))
        val first = server.url("/vod.mp4?token=sig_1&expires=100")
        val second = server.url("/vod.mp4?token=sig_2&expires=999&t=888888")
        val keyFactory = VodCacheKeyFactory("prog", identity)
        val firstKey = keyFactory.buildCacheKey(dataSpec(first))
        val secondKey = keyFactory.buildCacheKey(dataSpec(second))
        assertEquals(firstKey, secondKey)

        assertArrayEquals(mp4, readAll(validatingCachedFactory("prog", identity).createDataSource(), dataSpec(first)))
        assertEquals(1, server.requestCount("/vod.mp4"))
        server.clearRequests()

        assertArrayEquals(mp4, readAll(validatingCachedFactory("prog", identity).createDataSource(), dataSpec(second)))
        assertEquals("换签名后应零网络请求", 0, server.requests().size)
        assertTrue(cache.isCached(secondKey, 0L, mp4.size.toLong()))
    }

    /** 3. 向前读取后回退到 [0,4096)，命中已缓存前缀且零网络请求。 */
    @Test
    fun scenario03_mp4BackSeekUsesCachedPrefixWithZeroNetwork() {
        server.route("/seek.mp4", VodLoopbackServer.Response.ok(largeBody, "video/mp4"))
        val url = server.url("/seek.mp4?token=seek_sig")
        val factory = validatingCachedFactory("prog", identity)
        val key = VodCacheKeyFactory("prog", identity).buildCacheKey(dataSpec(url))

        val prefix = readAll(factory.createDataSource(), dataSpec(url, position = 0L, length = 65536L))
        assertArrayEquals(largeBody.copyOfRange(0, 65536), prefix)
        val later = readAll(factory.createDataSource(), dataSpec(url, position = 65536L, length = 8192L))
        assertArrayEquals(largeBody.copyOfRange(65536, 73728), later)
        assertTrue(cache.isCached(key, 0L, 73728L))
        server.clearRequests()

        val backSeek = readAll(factory.createDataSource(), dataSpec(url, position = 0L, length = 4096L))
        assertArrayEquals(largeBody.copyOfRange(0, 4096), backSeek)
        assertEquals("回退到已缓存前缀应零网络请求", 0, server.requests().size)
    }

    /** 4. 跳到未缓存区间时按新签名向服务端请求，不带旧签名。 */
    @Test
    fun scenario04_mp4UncachedRangeFetchesWithFreshSignature() {
        server.route("/jump.mp4", VodLoopbackServer.Response.ok(largeBody, "video/mp4"))
        val firstUrl = server.url("/jump.mp4?token=old_token&expires=1")
        val factory = validatingCachedFactory("prog", identity)
        val first = readAll(factory.createDataSource(), dataSpec(firstUrl, position = 0L, length = 65536L))
        assertArrayEquals(largeBody.copyOfRange(0, 65536), first)
        server.clearRequests()

        val freshUrl = server.url("/jump.mp4?token=fresh_token&expires=99999")
        val second = readAll(factory.createDataSource(), dataSpec(freshUrl, position = 131072L, length = 4096L))
        assertArrayEquals(largeBody.copyOfRange(131072, 135168), second)
        assertEquals(1, server.requests().size)
        val req = server.requests().first()
        assertEquals("/jump.mp4", req.path)
        assertTrue("未缓存区间应携带新签名", req.rawQuery.contains("fresh_token"))
        assertFalse("未缓存区间不得携带旧签名", req.rawQuery.contains("old_token"))
        assertTrue("新区间应落盘", cache.cacheSpace >= 65536L + 4096L)
    }

    /** 5. P0：CDN 302 重定向绝不把 exo_redir 或明文签名落盘（含原始 SimpleCache 与 SQLite 扫描）。 */
    @Test
    fun scenario05_cdn302WritesNoExoRedirOrPlaintextSignature() {
        val redirectTarget = "/cdn-edge/media.mp4?token=secret_cdn_sig&expires=99999"
        server.route("/cdn-entry.mp4", VodLoopbackServer.Response.redirect(redirectTarget))
        server.route("/cdn-edge/media.mp4", VodLoopbackServer.Response.ok(mp4, "video/mp4"))

        val url = server.url("/cdn-entry.mp4?token=entry_sig")
        val key = VodCacheKeyFactory("prog", identity).buildCacheKey(dataSpec(url))
        val got = readAll(validatingCachedFactory("prog", identity).createDataSource(), dataSpec(url))
        assertArrayEquals(mp4, got)
        assertEquals(1, server.requestCount("/cdn-entry.mp4"))
        assertEquals(1, server.requestCount("/cdn-edge/media.mp4"))

        val rawMetadata = rawCache.getContentMetadata(key)
        assertNull("原始 SimpleCache 元数据不得有 exo_redir", ContentMetadata.getRedirectedUri(rawMetadata))
        assertFalse("原始 SimpleCache 不得存在 exo_redir 键", rawMetadata.contains(ContentMetadata.KEY_REDIRECTED_URI))
        assertEquals(mp4.size.toLong(), ContentMetadata.getContentLength(rawMetadata))
        assertNull(ContentMetadata.getRedirectedUri(cache.getContentMetadata(key)))
        assertFalse("最终缓存 Key 不得包含明文签名或 URL", key.contains("secret_cdn_sig") || key.contains("cdn-edge"))
        assertNoForbiddenMetadataInDisk("secret_cdn_sig", "entry_sig")
    }

    /** 6. CDN A 302 后相对路径分片与 CDN B  replay 完全隔离，不被旧 CDN 污染。 */
    @Test
    fun scenario06_cdnAToCdnBRelativeSegmentNotPolluted() {
        val playlist = VodLoopbackHlsFixtures.mediaPlaylist("seg0.ts")
        val entry = "/hls-ab/entry.m3u8"
        server.route(entry, VodLoopbackServer.Response.redirect("/cdnA/live/index.m3u8?cdn=A&sig=old_auth"))
        server.route("/cdnA/live/index.m3u8", VodLoopbackServer.Response.ok(playlist, "application/vnd.apple.mpegurl"))
        server.route("/cdnA/live/seg0.ts", VodLoopbackServer.Response.ok(ts, "video/mp2t"))

        playHls(server.url(entry))
        assertEquals(1, server.requestCount("/cdnA/live/index.m3u8"))
        assertEquals(1, server.requestCount("/cdnA/live/seg0.ts"))
        val keysAfterA = cache.keys.toList()
        assertEquals(1, keysAfterA.size)

        server.route(entry, VodLoopbackServer.Response.redirect("/cdnB/live/index.m3u8?cdn=B&sig=new_auth"))
        server.route("/cdnB/live/index.m3u8", VodLoopbackServer.Response.ok(playlist, "application/vnd.apple.mpegurl"))
        server.route("/cdnB/live/seg0.ts", VodLoopbackServer.Response.ok(ts, "video/mp2t"))
        server.clearRequests()

        playHls(server.url(entry))
        assertEquals(1, server.requestCount("/cdnB/live/index.m3u8"))
        assertEquals(1, server.requestCount("/cdnB/live/seg0.ts"))
        assertEquals("不得回连 CDN A 分片", 0, server.requestCount("/cdnA/live/seg0.ts"))
        assertTrue("CDN B 请求不得携带旧签名", server.requests().none { "old_auth" in it.rawQuery })
        assertEquals(2, cache.keys.size)
        assertTrue("两 CDN 分片 Key 必须不同", keysAfterA.first() !in cache.keys.minus(keysAfterA.toSet()))
    }

    /** 7. HLS 主/媒体清单每次必走网络（2 次），.ts 分片仅请求 1 次并落盘。 */
    @Test
    fun scenario07_hlsPlaylistsAlwaysNetworkSegmentsCached() {
        server.route(
            "/hls/master.m3u8",
            VodLoopbackServer.Response.ok(
                VodLoopbackHlsFixtures.masterPlaylist("media.m3u8?sig=master_sig"),
                "application/vnd.apple.mpegurl",
            ),
        )
        server.route(
            "/hls/media.m3u8",
            VodLoopbackServer.Response.ok(VodLoopbackHlsFixtures.mediaPlaylist("seg0.ts"), "application/vnd.apple.mpegurl"),
        )
        server.route("/hls/seg0.ts", VodLoopbackServer.Response.ok(ts, "video/mp2t"))

        val url = server.url("/hls/master.m3u8?token=entry_sig")
        playHls(url)
        playHls(url)

        assertEquals("主清单每次播放必回源", 2, server.requestCount("/hls/master.m3u8"))
        assertEquals("媒体清单每次播放必回源", 2, server.requestCount("/hls/media.m3u8"))
        assertEquals("同一分片仅回源一次", 1, server.requestCount("/hls/seg0.ts"))
        val segKey = VodCacheKeyFactory("hls", identity).buildCacheKey(dataSpec(server.url("/hls/seg0.ts")))
        assertEquals(setOf(segKey), cache.keys)
        assertEquals(ts.size.toLong(), ContentMetadata.getContentLength(cache.getContentMetadata(segKey)))
        assertTrue(cache.cacheSpace >= ts.size.toLong())
    }

    /** 8. EXT-X-MAP 初始化段被 Media3 识别且 DATA_TYPE_MEDIA 缓存命中，清单仍每次回源。 */
    @Test
    fun scenario08_hlsExtXMapInitSegmentCached() {
        val playlist = VodLoopbackHlsFixtures.mediaPlaylist("seg0.ts", mapUri = "init.mp4")
        server.route("/hls-map/media.m3u8", VodLoopbackServer.Response.ok(playlist, "application/vnd.apple.mpegurl"))
        server.route("/hls-map/init.mp4", VodLoopbackServer.Response.ok(mp4, "video/mp4"))
        server.route("/hls-map/seg0.ts", VodLoopbackServer.Response.ok(ts, "video/mp2t"))

        val parsed = HlsPlaylistParser().parse(
            Uri.parse(server.url("/hls-map/media.m3u8")),
            playlist.inputStream(),
        ) as HlsMediaPlaylist
        assertEquals("init.mp4", parsed.segments.first().initializationSegment?.url)

        val factory = hlsFactory()
        val manifestUrl = server.url("/hls-map/media.m3u8?token=map_manifest_sig")
        val initUrl = server.url("/hls-map/init.mp4?token=map_init_sig")
        assertArrayEquals(
            playlist,
            readAll(factory.createDataSource(C.DATA_TYPE_MANIFEST), dataSpec(manifestUrl)),
        )
        assertArrayEquals(
            playlist,
            readAll(factory.createDataSource(C.DATA_TYPE_MANIFEST), dataSpec(manifestUrl)),
        )
        assertEquals(2, server.requestCount("/hls-map/media.m3u8"))
        assertTrue("清单不得入缓存", cache.keys.isEmpty())

        val initKey = VodCacheKeyFactory("hls", identity).buildCacheKey(dataSpec(initUrl))
        val firstInit = readAll(factory.createDataSource(C.DATA_TYPE_MEDIA), dataSpec(initUrl))
        assertArrayEquals(mp4, firstInit)
        assertEquals(1, server.requestCount("/hls-map/init.mp4"))
        server.clearRequests()
        val secondInit = readAll(factory.createDataSource(C.DATA_TYPE_MEDIA), dataSpec(initUrl))
        assertArrayEquals(mp4, secondInit)
        assertEquals("EXT-X-MAP 初始化段应命中缓存", 0, server.requests().size)
        assertEquals(setOf(initKey), cache.keys)
    }

    /** 9. HLS AES-128 密文分片缓存命中，enc.key 每次必走 DATA_TYPE_DRM 网络通道。 */
    @Test
    fun scenario09_hlsAes128CiphertextCachedKeyAlwaysNetwork() {
        val keyBytes = VodLoopbackHlsFixtures.aesKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        server.route(
            "/aes/master.m3u8",
            VodLoopbackServer.Response.ok(
                VodLoopbackHlsFixtures.masterPlaylist("media.m3u8?sig=aes_master"),
                "application/vnd.apple.mpegurl",
            ),
        )
        server.route(
            "/aes/media.m3u8",
            VodLoopbackServer.Response.ok(
                VodLoopbackHlsFixtures.mediaPlaylist(
                    "seg0.ts",
                    keyUri = "/aes/enc.key?token=key_sig",
                    ivHex = VodLoopbackHlsFixtures.aesIvHex,
                ),
                "application/vnd.apple.mpegurl",
            ),
        )
        server.route("/aes/enc.key", VodLoopbackServer.Response.ok(keyBytes, "application/octet-stream"))
        server.route(
            "/aes/seg0.ts",
            VodLoopbackServer.Response.ok(VodLoopbackHlsFixtures.encryptAes128(ts), "video/mp2t"),
        )

        val url = server.url("/aes/master.m3u8?token=aes_entry")
        playHls(url)
        playHls(url)

        assertEquals("AES Key 每次播放必回源", 2, server.requestCount("/aes/enc.key"))
        assertEquals("密文分片只回源一次", 1, server.requestCount("/aes/seg0.ts"))
        val segKey = VodCacheKeyFactory("hls", identity).buildCacheKey(dataSpec(server.url("/aes/seg0.ts")))
        assertEquals(setOf(segKey), cache.keys)
        assertNoForbiddenMetadataInDisk("key_sig")
    }

    /** 10. P0：业务 query / host / 非默认端口 / 身份字段均隔离 Key，安全闸门在查缓存前零磁盘读取。 */
    @Test
    fun scenario10_keyIsolationAndUrlSafetyGateZeroDiskRead() {
        val keyFactory = VodCacheKeyFactory("prog", identity)
        val uri1080 = server.url("/iso.mp4?quality=1080&token=sigA")
        val uri720 = server.url("/iso.mp4?quality=720&token=sigA")
        assertNotEquals(keyFactory.buildCacheKey(dataSpec(uri1080)), keyFactory.buildCacheKey(dataSpec(uri720)))

        val secondServer = VodLoopbackServer(
            useTls = true,
            tlsFactory = VodLoopbackTls.createServerSocketFactory(),
        ).apply {
            start()
            route("/iso.mp4", VodLoopbackServer.Response.ok(mp4, "video/mp4"))
        }
        try {
            val altPortUrl = secondServer.url("/iso.mp4?quality=1080&token=sigA")
            val altPortKey = keyFactory.buildCacheKey(dataSpec(altPortUrl))
            assertNotEquals("非默认端口必须参与 Key", keyFactory.buildCacheKey(dataSpec(uri1080)), altPortKey)
            assertArrayEquals(mp4, readAll(validatingCachedFactory("prog", identity).createDataSource(), dataSpec(altPortUrl)))
            assertEquals(1, secondServer.requestCount("/iso.mp4"))
        } finally {
            secondServer.close()
        }

        val identityDiffs = listOf(
            identity.copy(episodeId = "ep-other"),
            identity.copy(providerId = "prov-other"),
            identity.copy(workId = "work-other"),
            identity.copy(siteKey = "site-other"),
        )
        val baseKey = keyFactory.buildCacheKey(dataSpec(uri1080))
        for (other in identityDiffs) {
            assertNotEquals("身份字段必须隔离 Key", baseKey, VodCacheKeyFactory("prog", other).buildCacheKey(dataSpec(uri1080)))
        }
        assertNotEquals("hls/prog 必须隔离", baseKey, VodCacheKeyFactory("hls", identity).buildCacheKey(dataSpec(uri1080)))
        assertFalse(baseKey.contains("sigA") || baseKey.contains("iso.mp4") || baseKey.contains("127.0.0.1"))

        // 已缓存合法 HTTPS 资源后，尝试用 http:// 或被 urlSafetyCheck 拒绝的同 Key 地址绕过缓存。
        server.route("/iso.mp4", VodLoopbackServer.Response.ok(mp4, "video/mp4"))
        val legalUrl = server.url("/iso.mp4?token=secret_token_value")
        val legalKey = keyFactory.buildCacheKey(dataSpec(legalUrl))
        assertArrayEquals(mp4, readAll(validatingCachedFactory("prog", identity).createDataSource(), dataSpec(legalUrl)))
        assertTrue(cache.isCached(legalKey, 0L, mp4.size.toLong()))

        val diskReadsBefore = faultCache.startReadWriteCount.get() +
            faultCache.startFileCount.get() + faultCache.metadataReadCount.get()
        val counting = CountingDataSourceFactory(
            CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(scopedFactory())
                .setCacheKeyFactory { legalKey },
        )
        val guarded = VodUrlValidatingDataSourceFactory(
            delegate = counting,
            requireHttps = true,
            urlSafetyCheck = { false },
        )
        val blockedUrls = listOf(
            "http://127.0.0.1:${server.port}/iso.mp4?token=secret_token_value",
            server.url("/iso.mp4?token=secret_token_value"),
        )
        for (blocked in blockedUrls) {
            try {
                readAll(guarded.createDataSource(), dataSpec(blocked))
                fail("被安全策略拒绝或明文的地址必须立即抛 IOException")
            } catch (_: IOException) {
                // 预期快失败
            }
        }
        assertEquals("底层 CacheDataSource.open 调用次数必须为 0", 0, counting.opened.get())
        assertEquals("底层磁盘缓存读取次数必须为 0", diskReadsBefore,
            faultCache.startReadWriteCount.get() + faultCache.startFileCount.get() + faultCache.metadataReadCount.get())
        assertTrue("已缓存内容应保持完整", cache.getCachedBytes(legalKey, 0L, mp4.size.toLong()) > 0L)
    }

    /** 11. 注入 CacheException 触发单次有界降级并保留续播点；降级后再报错不再循环降级。 */
    @Test
    fun scenario11_cacheExceptionSingleBoundedFallback() {
        server.route("/fallback.mp4", VodLoopbackServer.Response.ok(largeBody, "video/mp4"))
        val url = server.url("/fallback.mp4?token=fallback_sig")
        val resolver = fixedResolver(url)

        // 阶段一：首次 CacheDataSinkException 触发一次在线降级，保留 1200ms 续播点（小于样例 MP4 2224ms 时长）。
        faultCache.failStartReadWriteOnCall = 1
        faultCache.failWithDataSinkException = true
        val probeA = FallbackProbe()
        newFallbackManager(probeA, clientConfigurator).apply {
            runOnMainSync {
                listener = probeA
                start(null)
                playVod(fallbackRef, resolver, startPositionMs = 1200L, vodCacheIdentity = identity)
            }
        }
        assertTrue("缓存异常后应通过纯在线降级起播", probeA.ready.await(20L, TimeUnit.SECONDS))
        assertEquals("降级后不得再触发普通重试", 0, probeA.retrying.get())
        assertEquals("只允许一次缓存故障读取", 1, faultCache.startReadWriteCount.get())
        val requests = server.requestsTo("/fallback.mp4")
        assertEquals("缓存读取请求 + 纯在线降级请求共两次", 2, requests.size)
        val range = requests.last().headers["range"]
        assertNotNull("降级请求应携带续播 Range", range)
        assertTrue("续播点必须大于 0", range!!.removePrefix("bytes=").substringBefore('-').toLong() > 0L)
        assertEquals("降级请求应携带当前签名", "fallback_sig", requests.last().rawQuery.substringAfter("token=").substringBefore('&'))
        runOnMainSync { managers.removeAt(managers.lastIndex).release() }

        // 阶段二：降级后在线链路再次出现 CacheException，必须走正常错误路径，不循环降级。
        faultCache.failStartReadWriteOnCall = 0
        faultCache.failWithDataSinkException = false
        val readsBefore = faultCache.startReadWriteCount.get()
        val failingConfigurator: (HttpURLConnection) -> Unit = { _ ->
            throw Cache.CacheException("post-fallback injected cache failure")
        }
        val probeB = FallbackProbe()
        newFallbackManager(probeB, failingConfigurator).apply {
            runOnMainSync {
                listener = probeB
                start(null)
                playVod(fallbackRef, resolver, vodCacheIdentity = identity)
            }
        }
        assertTrue("降级后再报错应上抛 Fatal", probeB.fatal.await(20L, TimeUnit.SECONDS))
        assertEquals("不得进入普通重试循环", 0, probeB.retrying.get())
        assertEquals("降级后不得再次访问缓存", readsBefore + 1, faultCache.startReadWriteCount.get())
    }

    /** 12. 直播频道完全走纯在线链路，缓存零写入、零读取。 */
    @Test
    fun scenario12_liveChannelWritesZeroCache() {
        val httpServer = VodLoopbackServer(useTls = false).apply {
            start()
            route("/live.mp4", VodLoopbackServer.Response.ok(mp4, "video/mp4"))
        }
        try {
            val probe = FallbackProbe()
            val pm = PlayerManager(
                context = appContext,
                streamResolver = StaticStreamResolver,
                vodConnectionConfigurator = clientConfigurator,
                vodUrlSafetyCheckOverride = VodLoopbackTls.loopbackUrlSafetyCheck(),
                vodMediaCache = cacheManager,
            ).also { managers.add(it) }
            val channel = Channel(
                id = "live-loop",
                name = "live",
                description = "live",
                streamUrl = httpServer.url("/live.mp4"),
            )
            runOnMainSync {
                pm.onPlayerChanged = { /* 无需 Surface 绑定 */ }
                pm.listener = probe
                pm.start(channel)
            }
            assertTrue("直播频道应正常起播", probe.ready.await(20L, TimeUnit.SECONDS))
            assertEquals(1, httpServer.requestCount("/live.mp4"))
            assertTrue("直播不得写入缓存", cache.keys.isEmpty())
            assertEquals("直播缓存占用必须为 0", 0L, cache.cacheSpace)
            assertEquals("直播不得访问缓存读写路径", 0, faultCache.startReadWriteCount.get())
            assertEquals("直播不得写入缓存元数据", 0, faultCache.metadataWriteCount.get())
        } finally {
            httpServer.close()
        }
    }

    private class CountingDataSourceFactory(
        private val delegate: DataSource.Factory,
    ) : DataSource.Factory {
        val opened = AtomicInteger(0)

        override fun createDataSource(): DataSource {
            val inner = delegate.createDataSource()
            return object : DataSource by inner {
                override fun open(dataSpec: DataSpec): Long {
                    opened.incrementAndGet()
                    return inner.open(dataSpec)
                }
            }
        }
    }
}
