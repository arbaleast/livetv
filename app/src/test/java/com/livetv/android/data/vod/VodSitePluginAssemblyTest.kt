package com.livetv.android.data.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSiteCapabilities
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfile
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistration
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.ui.vod.VodHostWiring
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Spec v2.1 单点插件装配两层守卫单测（纯 JVM，零 Android 依赖）。 */
class VodSitePluginAssemblyTest {

    private class FakeControlFetcher(
        private val onExecute: () -> ControlHttpResult = {
            ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
        },
    ) : VodControlHttpFetcher {
        override fun execute(
            url: String,
            policy: VodRequestPolicy,
            endpoint: VodSiteEndpointConfig,
            body: String?,
            contentType: String?,
        ): ControlHttpResult = onExecute()
    }

    private class FakeSitePlugin(
        override val siteKey: String,
        private val profileSiteKey: String = siteKey,
        private val capabilities: VodSiteCapabilities = VodSiteCapabilities(
            categories = true,
            search = true,
            detail = true,
        ),
        private val runtimeFactory: (VodSitePluginDependencies, VodCatalogLoader, VodSourceAdapter) -> VodSiteRuntime = { _, l, a ->
            VodSiteRuntime(catalogLoader = l, sourceAdapter = a)
        },
    ) : VodSitePlugin {
        val createCount = AtomicInteger(0)

        val loader = object : VodCatalogLoader {
            override fun loadPage(categoryId: String, page: Int): VodPageResult =
                VodPageResult.Success(page = page, works = emptyList(), hasMore = false)

            override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
                VodDetailResult.Failure(VodLoadError.PARSE)

            override fun searchPage(query: String, page: Int): VodSearchPageResult =
                VodSearchPageResult.Success(page = page, works = emptyList(), hasMore = false)
        }

        val adapter = object : VodSourceAdapter {
            override val siteKey: String = this@FakeSitePlugin.siteKey
            override fun resolve(ref: VodEpisodeRef): VodResolveResult =
                VodResolveResult.Failure(StreamResolveError.UNSUPPORTED_SOURCE, "fake")
        }

        private val profile = VodSiteProfile(
            schemaVersion = 1,
            siteKey = profileSiteKey,
            normalizedHost = "$siteKey.example.test",
            parserVersion = "fake-parser-v1",
            categories = emptyList(),
            pagingStrategyId = "fake-paging-v1",
            mediaUrlPolicyId = "fake-media-v1",
            headerPolicyId = "fake-header-v1",
            imageUrlPolicyId = "fake-image-v1",
        )

        override fun registration(): VodSiteRegistration = VodSiteRegistration(
            profile = profile,
            endpoint = VodSiteEndpointConfig("https://$siteKey.example.test"),
            capabilities = capabilities,
        )

        override fun validatorRegistry(): VodSiteProfileValidator.Registry = VodSiteProfileValidator.Registry(
            schemaVersions = setOf(1),
            parserVersions = setOf("fake-parser-v1"),
            pagingStrategies = setOf("fake-paging-v1"),
            mediaUrlPolicies = setOf("fake-media-v1"),
            headerPolicies = setOf("fake-header-v1"),
            imageUrlPolicies = setOf("fake-image-v1"),
        )

        override fun createRuntime(deps: VodSitePluginDependencies): VodSiteRuntime {
            createCount.incrementAndGet()
            return runtimeFactory(deps, loader, adapter)
        }
    }

    @Test
    fun `1 duplicate siteKey fails fast regardless of gate state`() {
        val gates = listOf(
            VodSiteGate { true },                  // 均启用
            VodSiteGate { it == "dup-site" },      // 一启一禁（按 key 均匹配）
            VodSiteGate.Closed,                    // 均禁用
        )
        gates.forEach { gate ->
            assertThrows(IllegalArgumentException::class.java) {
                VodSitePluginAssembly.build(
                    plugins = listOf(FakeSitePlugin("dup-site"), FakeSitePlugin("dup-site")),
                    gate = gate,
                    deps = VodSitePluginDependencies(httpFetcher = FakeControlFetcher()),
                )
            }
        }
    }

    @Test
    fun `2 mismatched profile siteKey or runtime capability mismatch fails fast`() {
        assertThrows(IllegalArgumentException::class.java) {
            VodSitePluginAssembly.build(
                plugins = listOf(FakeSitePlugin(siteKey = "alpha", profileSiteKey = "beta")),
                gate = VodSiteGate { true },
                deps = VodSitePluginDependencies(httpFetcher = FakeControlFetcher()),
            )
        }

        val brokenCatalog = FakeSitePlugin(
            siteKey = "broken-cat",
            capabilities = VodSiteCapabilities(categories = true),
            runtimeFactory = { _, _, adapter -> VodSiteRuntime(catalogLoader = null, sourceAdapter = adapter) },
        )
        val brokenAssembly1 = VodSitePluginAssembly.build(
            plugins = listOf(brokenCatalog),
            gate = VodSiteGate { true },
            deps = VodSitePluginDependencies(httpFetcher = FakeControlFetcher()),
        )
        assertThrows(IllegalStateException::class.java) {
            brokenAssembly1.catalogLoaderFor("broken-cat")
        }

        val brokenPlayback = FakeSitePlugin(
            siteKey = "broken-play",
            capabilities = VodSiteCapabilities(detail = true, lineSwitch = true),
            runtimeFactory = { _, loader, _ -> VodSiteRuntime(catalogLoader = loader, sourceAdapter = null) },
        )
        val brokenAssembly2 = VodSitePluginAssembly.build(
            plugins = listOf(brokenPlayback),
            gate = VodSiteGate { true },
            deps = VodSitePluginDependencies(httpFetcher = FakeControlFetcher()),
        )
        assertThrows(IllegalStateException::class.java) {
            brokenAssembly2.sourceAdapterFor("broken-play")
        }
    }

    @Test
    fun `3 disabled pomo never triggers createRuntime and returns controlled unsupported result`() {
        val pomoSpy = FakeSitePlugin(PomoSiteProfile.SITE_KEY)
        val ikanbotSpy = FakeSitePlugin(IkanbotSiteProfile.SITE_KEY)
        val assembly = VodSitePluginAssembly.build(
            plugins = listOf(ikanbotSpy, pomoSpy),
            gate = VodSiteGate { it == IkanbotSiteProfile.SITE_KEY },
            deps = VodSitePluginDependencies(httpFetcher = FakeControlFetcher()),
        )

        assertFalse(assembly.siteRegistry.isEnabled(PomoSiteProfile.SITE_KEY))
        assertNull(assembly.catalogLoaderFor(PomoSiteProfile.SITE_KEY))
        assertNull(assembly.sourceAdapterFor(PomoSiteProfile.SITE_KEY))
        assertEquals(0, pomoSpy.createCount.get())

        // 生产宿主 VodHostWiring 验证
        assertFalse(VodHostWiring.siteRegistry.isEnabled(PomoSiteProfile.SITE_KEY))
        assertNull(VodHostWiring.catalogLoader(PomoSiteProfile.SITE_KEY))
        val pomoRef = VodEpisodeRef(
            siteKey = PomoSiteProfile.SITE_KEY,
            workId = "1",
            sourceId = "s1",
            episodeId = "1",
            playPageUrl = null,
        )
        val result = VodHostWiring.resolverFor(PomoSiteProfile.SITE_KEY).resolve(pomoRef)
        assertTrue(result is VodResolveResult.Failure)
        assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, (result as VodResolveResult.Failure).error)
    }

    @Test
    fun `4 concurrent single-flight initializes same site once and does not block different sites`() {
        val siteAEntered = CountDownLatch(1)
        val releaseSiteA = CountDownLatch(1)
        val siteA = FakeSitePlugin(
            siteKey = "site-a",
            runtimeFactory = { _, loader, adapter ->
                siteAEntered.countDown()
                releaseSiteA.await(5, TimeUnit.SECONDS)
                VodSiteRuntime(catalogLoader = loader, sourceAdapter = adapter)
            },
        )
        val siteB = FakeSitePlugin(siteKey = "site-b")
        val assembly = VodSitePluginAssembly.build(
            plugins = listOf(siteA, siteB),
            gate = VodSiteGate { true },
            deps = VodSitePluginDependencies(httpFetcher = FakeControlFetcher()),
        )

        val pool = Executors.newFixedThreadPool(5)
        try {
            val futuresA = (1..4).map {
                pool.submit<VodSiteRuntime?> { assembly.runtime("site-a") }
            }
            assertTrue("site-a 必须进入初始化", siteAEntered.await(5, TimeUnit.SECONDS))

            // site-a 阻塞在 createRuntime 期间，site-b 必须无阻塞立即完成初始化
            val runtimeB = pool.submit<VodSiteRuntime?> { assembly.runtime("site-b") }
                .get(2, TimeUnit.SECONDS)
            assertNotNull(runtimeB)
            assertEquals(1, siteB.createCount.get())

            releaseSiteA.countDown()
            val resultsA = futuresA.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, siteA.createCount.get())
            resultsA.forEach { assertSame(resultsA.first(), it) }
        } finally {
            releaseSiteA.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `5 process-level resolverFor returns same singleton instance for enabled site`() {
        val r1 = VodHostWiring.resolverFor(IkanbotSiteProfile.SITE_KEY)
        val r2 = VodHostWiring.resolverFor(IkanbotSiteProfile.SITE_KEY)
        assertSame(r1, r2)
    }

    @Test
    fun `6 custom fake plugin extends enabledSites and VodWorkCandidateResolver priority without wiring changes`() {
        val custom = FakeSitePlugin("custom-vod")
        val assembly = VodSitePluginAssembly.build(
            plugins = listOf(custom) + VodBuiltinSitePlugins.all,
            gate = VodSiteGate { it == "custom-vod" || it == IkanbotSiteProfile.SITE_KEY },
            deps = VodSitePluginDependencies(httpFetcher = FakeControlFetcher()),
        )
        val priority = assembly.siteRegistry.enabledSites.map { it.siteKey }
        assertEquals(listOf("custom-vod", IkanbotSiteProfile.SITE_KEY), priority)

        val workResolver = VodWorkCandidateResolver(
            sitePriority = priority,
            catalogLoaderProvider = assembly::catalogLoaderFor,
        )
        assertNotNull(workResolver)
        assertSame(custom.loader, assembly.catalogLoaderFor("custom-vod"))
        assertSame(custom.adapter, assembly.sourceAdapterFor("custom-vod"))
    }

    @Test
    fun `7 InterruptedException from VodControlHttpFetcher is not swallowed as normal success`() {
        val interruptingFetcher = FakeControlFetcher {
            throw InterruptedException("cancelled-by-test")
        }
        val assembly = VodSitePluginAssembly.build(
            plugins = VodBuiltinSitePlugins.all,
            gate = VodSiteGate { it == IkanbotSiteProfile.SITE_KEY },
            deps = VodSitePluginDependencies(httpFetcher = interruptingFetcher),
        )
        val loader = assembly.catalogLoaderFor(IkanbotSiteProfile.SITE_KEY)!!
        assertThrows(InterruptedException::class.java) {
            loader.searchPage("test", 1)
        }
    }

    @Test
    fun `8 static dependency guard ensures plugin and assembly files have zero android or media3 imports`() {
        val pluginFiles = listOf(
            "src/main/java/com/livetv/android/data/vod/VodControlHttpFetcher.kt",
            "src/main/java/com/livetv/android/data/vod/VodSitePlugin.kt",
            "src/main/java/com/livetv/android/data/vod/VodSitePlugins.kt",
            "src/main/java/com/livetv/android/data/vod/VodSitePluginAssembly.kt",
        )
        pluginFiles.forEach { relativePath ->
            val file = File(relativePath)
            assertTrue("missing plugin file: $relativePath", file.exists())
            val content = file.readText(Charsets.UTF_8)
            assertFalse("$relativePath must not import android.*", content.contains("import android."))
            assertFalse(
                "$relativePath must not import androidx.media3.*",
                content.contains("import androidx.media3."),
            )
        }
    }
}
