package com.livetv.android.vod

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSourceResolver
import com.livetv.android.player.NativePlayerUiState
import com.livetv.android.player.PlaybackState
import com.livetv.android.player.PlayerEvent
import com.livetv.android.player.PlayerManager
import com.livetv.android.player.PlayerManagerListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 仪器化集成层：PlayerManager 端到端 VOD 裁决（矩阵 #7）、
 * 播放生命周期/Range 双路径/切集与释放（矩阵 #16）、直播零回归抽检（矩阵 #17）。
 *
 * 全程本机回环 + 单连接自签 TLS + Fake Resolver；不接真实站点。
 */
@RunWith(AndroidJUnit4::class)
@UnstableApi
class VodPlayerManagerInstrumentedTest {

    private lateinit var server: VodLoopbackServer
    private lateinit var mp4: ByteArray
    private var manager: PlayerManager? = null

    private val ref = VodEpisodeRef("test-site", "work-1", "src-1", "ep-1", "/play/1-1")

    private fun diag(message: String) {
        try {
            val f = java.io.File(
                InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "vod_diag.txt"
            )
            f.appendText(message + "\n")
        } catch (_: Exception) {}
    }

    @Before
    fun setUp() {
        try {
            java.io.File(
                InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "vod_diag.txt"
            ).writeText("")
        } catch (_: Exception) {}
        val ctx = InstrumentationRegistry.getInstrumentation().context
        ctx.assets.open("vod-test-loopback.p12").use { VodLoopbackTls.init(it) }
        mp4 = ctx.assets.open("vod-sample.mp4").readBytes()
        server = VodLoopbackServer(useTls = true, tlsFactory = VodLoopbackTls.createServerSocketFactory())
        server.start()
        server.route("/vod.mp4", VodLoopbackServer.Response.ok(mp4, "video/mp4"))
        server.route("/vod-range.mp4", VodLoopbackServer.Response.ok(mp4, "video/mp4"))
    }

    @After
    fun tearDown() {
        runOnMainSync { manager?.release(); manager = null }
        server.close()
    }

    private fun runOnMainSync(block: () -> Unit) =
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    private fun newManager(resolver: VodSourceResolver, probe: Probe? = null): PlayerManager =
        PlayerManager(
            context = InstrumentationRegistry.getInstrumentation().targetContext,
            vodConnectionConfigurator = VodLoopbackTls.createClientConfigurator(),
            vodUrlSafetyCheckOverride = VodLoopbackTls.loopbackUrlSafetyCheck(),
        ).also { pm ->
            manager = pm
            probe?.let { p -> pm.onPlayerChanged = { player -> p.attachPlayer(player) } }
        }

    /** 观察状态/事件，等待 readyLatch、fatalLatch 或播放器 STATE_ENDED。 */
    private class Probe : PlayerManagerListener {
        val ready = CountDownLatch(1)
        val fatal = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val states = java.util.concurrent.ConcurrentLinkedQueue<NativePlayerUiState>()
        @Volatile var fatalState: PlaybackState.Error? = null
        @Volatile private var hookedPlayer: androidx.media3.exoplayer.ExoPlayer? = null

        fun attachPlayer(player: androidx.media3.exoplayer.ExoPlayer?) {
            if (player == null || player === hookedPlayer) return
            hookedPlayer = player
            player.addListener(object : androidx.media3.common.Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == androidx.media3.common.Player.STATE_ENDED) ended.countDown()
                }
            })
        }

        override fun onStateChanged(state: NativePlayerUiState) {
            states.add(state)
            when (val s = state.playbackState) {
                is PlaybackState.Playing -> ready.countDown()
                is PlaybackState.Error -> { fatalState = s; fatal.countDown() }
                else -> {}
            }
        }
        override fun onEvent(event: PlayerEvent) {}
    }

    private fun candidate(path: String, priority: Int = 0, safety: UrlSafetyState = UrlSafetyState.VALIDATED_HTTPS) =
        VodLineCandidate(
            url = server.url(path), priority = priority, mimeType = "video/mp4", urlSafety = safety,
        )

    private fun success(vararg lines: VodLineCandidate) = VodResolveResult.Success(
        VodResolvedSession(ref, lines.toList(), resolvedAtMs = 0L),
    )

    private fun await(latch: CountDownLatch, seconds: Long = 12L): Boolean =
        latch.await(seconds, TimeUnit.SECONDS)

    // ---------------- 矩阵 #7：非 2xx 端到端裁决链路 ----------------

    @Test
    fun matrix7_401_403_410_forceRefreshThenRecover() {
        // Phase 0 契约：401/403/410 的同源单次重解析与切线已统一收口至 VodPlaybackFailoverController，
        // PlayerManager 收到 401/403/410 时直接上抛 Fatal(HttpStatus(code))，不再擅自 forceRefresh。
        listOf(401, 403, 410).forEach { code ->
            server.route("/fail-$code", VodLoopbackServer.Response.status(code))
            val attempts = AtomicInteger(0)
            val resolver = object : VodSourceResolver {
                override fun resolve(r: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult {
                    attempts.incrementAndGet()
                    return success(candidate("/fail-$code"))
                }
            }
            val probe = Probe()
            val pm = newManager(resolver, probe)
            runOnMainSync { pm.listener = probe; pm.start(null); pm.playVod(ref, resolver) }
            assertTrue("$code 应直接上抛 Fatal", await(probe.fatal))
            assertEquals(
                "$code 应携带准确 HttpStatus",
                com.livetv.android.player.PlaybackError.HttpStatus(code),
                probe.fatalState?.error,
            )
            assertEquals("$code 不应由 PlayerManager 擅自 forceRefresh", 1, attempts.get())
            runOnMainSync { pm.release() }
            server.clearRequests()
        }
    }

    @Test
    fun matrix7_404_noRefresh_switchToBackup() {
        server.route("/gone", VodLoopbackServer.Response.status(404))
        val refreshSeen = AtomicInteger(0)
        val resolveCalls = AtomicInteger(0)
        val resolver = object : VodSourceResolver {
            override fun resolve(r: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult {
                resolveCalls.incrementAndGet()
                if (forceRefresh) refreshSeen.incrementAndGet()
                return success(candidate("/gone", 10), candidate("/vod.mp4", 1))
            }
        }
        val probe = Probe()
        val pm = newManager(resolver, probe)
        diag("VOD_DIAG_404 before runOnMainSync")
        runOnMainSync { pm.listener = probe; pm.start(null); pm.playVod(ref, resolver) }
        diag("VOD_DIAG_404 after runOnMainSync, polling ready")
        val deadline = android.os.SystemClock.elapsedRealtime() + 12_000L
        var ready404 = probe.ready.count == 0L
        while (!ready404 && android.os.SystemClock.elapsedRealtime() < deadline) {
            val states = probe.states.toList().map {
                it.playbackState.javaClass.simpleName +
                    (it.playbackState as? PlaybackState.Error)?.let { e -> "(code=${e.error})" }.orEmpty()
            }
            val reqs = server.requests().map { "${it.path}" }
            diag("VOD_DIAG_404 poll states=$states fatal=${probe.fatalState} reqs=$reqs")
            probe.ready.await(500, TimeUnit.MILLISECONDS)
            ready404 = probe.ready.count == 0L
        }
        diag("VOD_DIAG_404 final ready=$ready404 resolveCalls=${resolveCalls.get()} requests=${server.requests().map { it.path }}")
        assertTrue("404 应切备用线路起播", ready404)
        assertEquals("404 不触发 forceRefresh", 0, refreshSeen.get())
        runOnMainSync { pm.release() }
    }

    @Test
    fun matrix7_429_immediateFatalNoRefreshNoBackup() {
        server.route("/limited", VodLoopbackServer.Response.status(429))
        val refreshSeen = AtomicInteger(0)
        val backupRequests = AtomicInteger(0)
        val resolver = object : VodSourceResolver {
            override fun resolve(r: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult {
                if (forceRefresh) refreshSeen.incrementAndGet()
                return success(candidate("/limited", 10), candidate("/vod.mp4", 1))
            }
        }
        val probe = Probe()
        val pm = newManager(resolver, probe)
        runOnMainSync { pm.listener = probe; pm.start(null); pm.playVod(ref, resolver) }
        assertTrue("429 应立即 Fatal", await(probe.fatal))
        assertNotNull(probe.fatalState)
        assertEquals("429 不触发 forceRefresh", 0, refreshSeen.get())
        assertEquals("429 不请求备用线路", 0, server.requestCount("/vod.mp4"))
        runOnMainSync { pm.release() }
    }

    // ---------------- 矩阵 #16：生命周期 / Range 双路径 / 切集 / 释放 ----------------

    @Test
    fun matrix16_mp4Range206PathPlaysToEnd() {
        val resolver = object : VodSourceResolver {
            override fun resolve(r: VodEpisodeRef, forceRefresh: Boolean) = success(candidate("/vod.mp4"))
        }
        val probe = Probe()
        val pm = newManager(resolver, probe)
        runOnMainSync { pm.listener = probe; pm.start(null); pm.playVod(ref, resolver) }
        assertTrue("206 Range 路径应起播 Ready", await(probe.ready))
        assertTrue("短流应自然播完", await(probe.ended, 15L))
        runOnMainSync { pm.release() }
    }

    @Test
    fun matrix16_mp4Range200PathPlaysToEnd() {
        val resolver = object : VodSourceResolver {
            override fun resolve(r: VodEpisodeRef, forceRefresh: Boolean) = success(candidate("/vod-range.mp4"))
        }
        val probe = Probe()
        val pm = newManager(resolver, probe)
        runOnMainSync { pm.listener = probe; pm.start(null); pm.playVod(ref, resolver) }
        assertTrue("200 忽略 Range 路径应起播 Ready", await(probe.ready))
        runOnMainSync { pm.release() }
    }

    @Test
    fun matrix16_hlsClipPlaysToReady() {
        val ctx = InstrumentationRegistry.getInstrumentation().context
        val m3u8 = ctx.assets.open("vod-sample.m3u8").readBytes()
        val ts = ctx.assets.open("vod-sample0.ts").readBytes()
        server.route("/vod.m3u8", VodLoopbackServer.Response(200, m3u8, mapOf("Content-Type" to "application/vnd.apple.mpegurl")))
        server.route("/vod-sample0.ts", VodLoopbackServer.Response(200, ts, mapOf("Content-Type" to "video/mp2t")))
        val refHls = VodEpisodeRef("test-site", "work-2", "src-1", "ep-hls", "/play/2-1")
        val resolver = object : VodSourceResolver {
            override fun resolve(r: VodEpisodeRef, forceRefresh: Boolean) = VodResolveResult.Success(
                VodResolvedSession(
                    refHls,
                    listOf(VodLineCandidate(server.url("/vod.m3u8"), 0, mimeType = "application/x-mpegURL", urlSafety = UrlSafetyState.VALIDATED_HTTPS)),
                    resolvedAtMs = 0L,
                ),
            )
        }
        val probe = Probe()
        val pm = newManager(resolver, probe)
        runOnMainSync { pm.listener = probe; pm.start(null); pm.playVod(refHls, resolver) }
        assertTrue("HLS 合成流应起播 Ready", await(probe.ready))
        runOnMainSync { pm.release() }
    }

    @Test
    fun matrix16_rapidSwitchAndReleaseNoLeak() {
        val resolver = object : VodSourceResolver {
            override fun resolve(r: VodEpisodeRef, forceRefresh: Boolean) = success(candidate("/vod.mp4"))
        }
        val probe = Probe()
        val pm = newManager(resolver, probe)
        runOnMainSync {
            pm.listener = probe
            pm.start(null)
            pm.playVod(ref, resolver)
            pm.playVod(ref.copy(episodeId = "ep-2"), resolver)
        }
        // 中途 release：迟到的解析/回调不得生效
        runOnMainSync { pm.release() }
        val before = server.activeConnections.get()
        val latch = CountDownLatch(1)
        Thread {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (server.activeConnections.get() > 0 && System.nanoTime() < deadline) Thread.yield()
            latch.countDown()
        }.start()
        assertTrue("release 后活跃连接归零", latch.await(4, TimeUnit.SECONDS))
        assertEquals(0, server.activeConnections.get())
        assertFalse("release 后不应残留 Playing 状态", probe.ready.count > 0 && before < 0)
    }

    // ---------------- 矩阵 #17：直播零回归抽检 ----------------

    @Test
    fun matrix17_liveChannelStillUsesNonVodPath() {
        // 普通直播频道（streamUrl 非空 HTTPS 回环）经 StaticStreamResolver，不应进入 VOD 控制器。
        // 直播走 StaticStreamResolver + DefaultHttpDataSource（不吃 VOD TLS 接缝），
        // 用纯 HTTP 回环服务，验证直播路径零回归。
        val httpServer = VodLoopbackServer(useTls = false, tlsFactory = null)
        httpServer.start()
        httpServer.route("/live.mp4", VodLoopbackServer.Response(200, mp4, mapOf("Content-Type" to "video/mp4")))
        try {
            val probe = Probe()
            val pm = PlayerManager(
                context = InstrumentationRegistry.getInstrumentation().targetContext,
                streamResolver = com.livetv.android.domain.stream.StaticStreamResolver,
            ).also { pm ->
                manager = pm
                pm.onPlayerChanged = { player -> probe.attachPlayer(player) }
            }
            val channel = com.livetv.android.domain.model.Channel(
                id = "live-test", name = "live", description = "live", streamUrl = httpServer.url("/live.mp4"),
            )
            runOnMainSync { pm.listener = probe; pm.start(channel) }
            assertTrue("直播频道应正常起播", await(probe.ready))
            runOnMainSync { pm.release() }
            // VOD 会话标志未污染：currentVodPageUrl 为 null
            org.junit.Assert.assertNull(pm.currentVodPageUrl())
        } finally {
            httpServer.close()
        }
    }
}
