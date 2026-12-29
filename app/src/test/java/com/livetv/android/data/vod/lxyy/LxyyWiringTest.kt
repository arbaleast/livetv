package com.livetv.android.data.vod.lxyy

import com.livetv.android.data.vod.LxyyCatalogLoaderAdapter
import com.livetv.android.data.vod.VodBuiltinSitePlugins
import com.livetv.android.data.vod.VodSitePlugin
import com.livetv.android.data.vod.VodSitePluginAssembly
import com.livetv.android.data.vod.VodSitePluginDependencies
import com.livetv.android.data.vod.VodSiteRuntime
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import com.livetv.android.domain.vod.readableVodSourceDisplayName
import com.livetv.android.domain.vod.ui.VodPlayerSubtitleFormatter
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticFormatter
import com.livetv.android.domain.vod.ui.VodStartupEvent
import com.livetv.android.ui.vod.VodHostWiring
import com.livetv.android.ui.vod.buildVodSiteWiring
import com.livetv.android.ui.vod.vodSiteRegistrations
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** lxyy 插件能力、生产门禁关闭态、打开态装配与可读名称接线守卫。 */
class LxyyWiringTest {

    @Test
    fun `profile exposes approved capabilities and control-only request policy`() {
        val registration = LxyySiteProfile.createRegistration()
        assertEquals("lxyy", registration.profile.siteKey)
        assertEquals("https://tv.lxyy.club", registration.profile.normalizedHost)
        assertEquals("lxyy-json-1", registration.profile.parserVersion)
        assertTrue(registration.profile.categories.isEmpty())

        val capabilities = registration.capabilities
        assertFalse(capabilities.categories)
        assertFalse(capabilities.paging)
        assertTrue(capabilities.search)
        assertTrue(capabilities.detail)
        assertFalse(capabilities.detailSecondaryEpisodeFetch)
        assertTrue(capabilities.multiProvider)
        assertTrue(capabilities.lineSwitch)

        assertEquals(setOf(LxyySiteProfile.SITE_HOST), registration.endpoint.exactSiteHeaderHosts)
        listOf(
            registration.requestPolicy.catalog,
            registration.requestPolicy.detail,
            registration.requestPolicy.resolve,
            registration.requestPolicy.playbackPage,
        ).forEach { policy ->
            assertEquals(VodHttpMethod.GET, policy.method)
            assertFalse(policy.followRedirects)
            assertTrue(policy.allowedRedirectHosts.isEmpty())
            assertEquals("*/*", policy.siteHeaders["Accept"])
            assertEquals("zh-CN,zh;q=0.9", policy.siteHeaders["Accept-Language"])
            assertNull(policy.siteHeaders["Referer"])
            assertNull(policy.siteHeaders["Origin"])
            assertNull(policy.siteHeaders["Cookie"])
        }
        assertTrue(registration.requestPolicy.media.siteHeaders.isEmpty())
        assertTrue(registration.requestPolicy.poster.siteHeaders.isEmpty())
        assertNotNull(
            VodSiteProfileValidator.requireAccepted(
                registration.profile,
                LxyySiteProfile.registry(),
            ),
        )
    }

    @Test
    fun `direct hls whitelist uses four probed sources and excludes jl and dytt`() {
        assertEquals(listOf("mj", "360zy", "ik", "md"), LxyyProtocol.DIRECT_SOURCES)
        assertTrue(LxyyProtocol.EXCLUDED_SOURCES.containsAll(listOf("jl", "dytt")))
        assertFalse("jl" in LxyyProtocol.DIRECT_SOURCES)
        assertFalse("dytt" in LxyyProtocol.DIRECT_SOURCES)
    }

    @Test
    fun `builtin registrations append lxyy after the five existing sites`() {
        val expected = listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju", "lxyy")
        assertEquals(expected, VodBuiltinSitePlugins.all.map { it.siteKey })
        assertEquals(expected, vodSiteRegistrations().map { it.profile.siteKey })
    }

    @Test
    fun `production gate keeps lxyy closed with five enabled sites`() {
        assertFalse(VodHostWiring.productionSiteGate.isEnabled("lxyy"))
        assertEquals(
            listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju"),
            VodHostWiring.enabledSiteKeys().toList(),
        )
        assertFalse(VodHostWiring.searchSiteKeys().contains("lxyy"))
        assertEquals("xingfan", VodHostWiring.primaryCatalogSiteKey())
        assertNull(VodHostWiring.catalogLoader("lxyy"))
        val disabledResult = VodHostWiring.resolverFor("lxyy").resolve(
            VodEpisodeRef(
                siteKey = "lxyy",
                workId = "lxyy-1.AA.n.m.sx.0",
                sourceId = "s-1.mj.g.up",
                episodeId = "e-1.mj.g.1",
                playPageUrl = null,
            ),
        )
        assertTrue(disabledResult is VodResolveResult.Failure)
        assertEquals(
            StreamResolveError.UNSUPPORTED_SOURCE,
            (disabledResult as VodResolveResult.Failure).error,
        )
    }

    @Test
    fun `closed gate runtime returns null without invoking lxyy createRuntime`() {
        var createRuntimeCalls = 0
        val delegate = VodBuiltinSitePlugins.all.single { it.siteKey == LxyySiteProfile.SITE_KEY }
        val countingPlugin = object : VodSitePlugin {
            override val siteKey: String = delegate.siteKey

            override fun registration() = delegate.registration()

            override fun validatorRegistry() = delegate.validatorRegistry()

            override fun createRuntime(deps: VodSitePluginDependencies): VodSiteRuntime {
                createRuntimeCalls++
                return delegate.createRuntime(deps)
            }
        }
        val assembly = VodSitePluginAssembly.build(
            plugins = listOf(countingPlugin),
            gate = VodSiteGate { false },
        )

        assertNull(assembly.runtime(LxyySiteProfile.SITE_KEY))
        assertEquals(0, createRuntimeCalls)
    }

    @Test
    fun `open gate can create lxyy catalog and source runtime once`() {
        val wiring = buildVodSiteWiring(VodSiteGate { true })
        assertTrue(wiring.enabledSiteKeys().contains("lxyy"))
        assertTrue(wiring.searchSiteKeys().contains("lxyy"))
        assertTrue(wiring.catalogLoader("lxyy") is LxyyCatalogLoaderAdapter)

        val plugin = VodBuiltinSitePlugins.all.single { it.siteKey == "lxyy" }
        val runtime = plugin.createRuntime(VodSitePluginDependencies())
        assertTrue(runtime.catalogLoader is LxyyCatalogLoaderAdapter)
        val adapter = runtime.sourceAdapter
        assertNotNull(adapter)
        assertTrue(adapter is LxyySourceAdapter)
        assertEquals("lxyy", adapter!!.siteKey)
    }

    @Test
    fun `readable names and subtitle inference expose luoxue line`() {
        assertEquals("洛雪线路", readableVodSourceDisplayName("lxyy"))
        assertEquals("洛雪线路", readableVodSourceDisplayName(" lxyy "))
        assertEquals("洛雪线路", VodWatchHistoryPolicy.sourceDisplayName("lxyy"))
        assertEquals(
            "洛雪线路",
            com.livetv.android.data.vod.VodWorkCandidateResolver.readableSourceDisplayName(
                "lxyy",
                null,
            ),
        )
        assertEquals(
            "1080P · 洛雪 · 线路1",
            VodPlayerSubtitleFormatter.format("1080P", null, "洛雪线路 · 线路1"),
        )
    }

    @Test
    fun `playback coordinator maps lxyy to readable label`() {
        val coordinator = File(
            "src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt",
        ).readText(Charsets.UTF_8)
        assertTrue(coordinator.contains("\"lxyy\" -> \"洛雪线路\""))
    }

    @Test
    fun `startup diagnostics redact lxyy site key and urls`() {
        val message = VodStartupDiagnosticFormatter.formatUserStatus(
            VodStartupEvent.CandidateFound(
                generation = 1L,
                siteLabel = "洛雪线路",
                sourceLabel = "lxyy",
                elapsedMs = 10L,
                candidateCacheHit = false,
            ),
        )
        assertNotNull(message)
        assertFalse(message!!.contains("lxyy", ignoreCase = true))
        assertFalse(message.contains("http", ignoreCase = true))
        assertEquals("已命中：播放源", message)
    }
}
