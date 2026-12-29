package com.livetv.android.data.vod

import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuSiteProfile
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuSourceAdapter
import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import com.livetv.android.domain.vod.readableVodSourceDisplayName
import com.livetv.android.domain.vod.ui.VodStartupDiagnosticFormatter
import com.livetv.android.domain.vod.ui.VodStartupEvent
import com.livetv.android.ui.vod.VodHostWiring
import com.livetv.android.ui.vod.buildVodSiteWiring
import com.livetv.android.ui.vod.vodPolicyRegistry
import com.livetv.android.ui.vod.vodSiteRegistrations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** jisuzhuiju 档案、插件顺序、生产门禁放行与可读名称接入守卫。 */
class JisuzhuijuWiringTest {

    @Test
    fun `profile exposes approved capabilities and control-only headers`() {
        val registration = JisuzhuijuSiteProfile.createRegistration()
        assertEquals("jisuzhuiju", registration.profile.siteKey)
        assertEquals("https://jisuzhuiju.com", registration.profile.normalizedHost)
        assertEquals(
            listOf("dianying", "dianshiju", "dongman", "zongyi", "duanju"),
            registration.profile.categories.map { it.categoryId },
        )
        assertEquals(
            listOf("电影", "电视剧", "动漫", "综艺", "短剧"),
            registration.profile.categories.map { it.name },
        )
        val capabilities = registration.capabilities
        assertTrue(capabilities.categories)
        assertTrue(capabilities.paging)
        assertTrue(capabilities.search)
        assertTrue(capabilities.detail)
        assertTrue(capabilities.multiProvider)
        assertTrue(capabilities.lineSwitch)
        assertFalse(capabilities.detailSecondaryEpisodeFetch)

        assertEquals(
            setOf(JisuzhuijuSiteProfile.SITE_HOST),
            registration.endpoint.exactSiteHeaderHosts,
        )
        listOf(
            registration.requestPolicy.catalog,
            registration.requestPolicy.detail,
            registration.requestPolicy.resolve,
            registration.requestPolicy.playbackPage,
        ).forEach { policy ->
            assertEquals(VodHttpMethod.GET, policy.method)
            assertFalse(policy.followRedirects)
            assertTrue(policy.allowedRedirectHosts.isEmpty())
        }
        assertEquals(
            JisuzhuijuSiteProfile.DEFAULT_SITE_USER_AGENT,
            registration.requestPolicy.catalog.siteHeaders["User-Agent"],
        )
        assertEquals("text/html,application/xhtml+xml", registration.requestPolicy.detail.siteHeaders["Accept"])
        assertEquals("*/*", registration.requestPolicy.resolve.siteHeaders["Accept"])
        assertEquals("zh-CN,zh;q=0.9", registration.requestPolicy.resolve.siteHeaders["Accept-Language"])
        assertNull(registration.requestPolicy.resolve.siteHeaders["Referer"])
        assertNull(registration.requestPolicy.resolve.siteHeaders["Origin"])
        assertNull(registration.requestPolicy.resolve.siteHeaders["Cookie"])
        assertTrue(registration.requestPolicy.media.siteHeaders.isEmpty())
        assertTrue(registration.requestPolicy.poster.siteHeaders.isEmpty())
        assertTrue(registration.requestPolicy.media.allowedRedirectHosts.isEmpty())
        assertTrue(registration.requestPolicy.poster.allowedRedirectHosts.isEmpty())

        assertNotNull(
            VodSiteProfileValidator.requireAccepted(
                registration.profile,
                JisuzhuijuSiteProfile.registry(),
            ),
        )
        assertEquals("jisuzhuiju-html-1", registration.profile.parserVersion)
    }

    @Test
    fun `builtin registration keeps jisuzhuiju after xifang`() {
        val expected = listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju", "lxyy")
        assertEquals(expected, VodBuiltinSitePlugins.all.map { it.siteKey })
        assertEquals(expected, vodSiteRegistrations().map { it.profile.siteKey })
        assertTrue(vodPolicyRegistry().parserVersions.contains(JisuzhuijuSiteProfile.PARSER_VERSION))
    }

    @Test
    fun `production gate enables jisuzhuiju with six priority sites`() {
        listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju", "lxyy").forEach {
            assertTrue(VodHostWiring.productionSiteGate.isEnabled(it))
        }
        assertEquals(
            listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju", "lxyy"),
            VodHostWiring.enabledSiteKeys().toList(),
        )
        assertEquals("xingfan", VodHostWiring.primaryCatalogSiteKey())
        assertNotNull(VodHostWiring.catalogLoader("jisuzhuiju"))
        assertNotNull(VodHostWiring.catalogLoader("lxyy"))
        assertTrue(VodHostWiring.searchSiteKeys().contains("jisuzhuiju"))
        assertTrue(VodHostWiring.searchSiteKeys().contains("lxyy"))
        assertTrue(VodHostWiring.policyStampFor("jisuzhuiju").isNotBlank())
    }

    @Test
    fun `custom closed gate returns null without invoking createRuntime`() {
        var createRuntimeCalls = 0
        val delegate = JisuzhuijuSitePlugin()
        val countingPlugin = object : VodSitePlugin {
            override val siteKey: String = delegate.siteKey

            override fun registration() = delegate.registration()

            override fun validatorRegistry() = delegate.validatorRegistry()

            override fun createRuntime(
                deps: VodSitePluginDependencies,
            ): VodSiteRuntime {
                createRuntimeCalls++
                return delegate.createRuntime(deps)
            }
        }
        val assembly = VodSitePluginAssembly.build(
            plugins = listOf(countingPlugin),
            gate = VodSiteGate { false },
        )
        assertNull(assembly.runtime("jisuzhuiju"))
        assertEquals(0, createRuntimeCalls)
    }

    @Test
    fun `open gate can create jisuzhuiju runtime and dispatch its loaders`() {
        val openGate = VodSiteGate { true }
        val wiring = buildVodSiteWiring(openGate)
        assertTrue(wiring.enabledSiteKeys().contains("jisuzhuiju"))
        assertEquals("xingfan", wiring.primaryCatalogSiteKey())
        val loader = wiring.catalogLoader("jisuzhuiju")
        assertNotNull(loader)
        assertTrue(loader is JisuzhuijuCatalogLoaderAdapter)

        val plugin = VodBuiltinSitePlugins.all.single { it.siteKey == "jisuzhuiju" }
        val runtime = plugin.createRuntime(VodSitePluginDependencies())
        assertTrue(runtime.catalogLoader is JisuzhuijuCatalogLoaderAdapter)
        val sourceAdapter = runtime.sourceAdapter
        assertNotNull(sourceAdapter)
        assertTrue(sourceAdapter is JisuzhuijuSourceAdapter)
        assertTrue(sourceAdapter is VodSourceAdapter)
        assertEquals("jisuzhuiju", sourceAdapter!!.siteKey)
    }

    @Test
    fun `all readable display mappings expose jisuzhuiju name`() {
        assertEquals("极速线路", readableVodSourceDisplayName("jisuzhuiju"))
        assertEquals("极速线路", readableVodSourceDisplayName(" jisuzhuiju "))
        assertEquals("极速线路", VodWatchHistoryPolicy.sourceDisplayName("jisuzhuiju"))
        assertEquals("极速线路", VodWorkCandidateResolver.readableSourceDisplayName("jisuzhuiju", null))
    }

    @Test
    fun `startup diagnostics redact jisuzhuiju site key and urls`() {
        val siteMessage = VodStartupDiagnosticFormatter.formatUserStatus(
            VodStartupEvent.CandidateFound(
                generation = 1L,
                siteLabel = "极速线路",
                sourceLabel = "jisuzhuiju",
                elapsedMs = 10L,
                candidateCacheHit = false,
            ),
        )
        assertNotNull(siteMessage)
        assertFalse(siteMessage!!.contains("jisuzhuiju", ignoreCase = true))
        assertFalse(siteMessage.contains("http", ignoreCase = true))
        assertEquals("已命中：播放源", siteMessage)

        val urlMessage = VodStartupDiagnosticFormatter.formatUserStatus(
            VodStartupEvent.LineConnecting(
                generation = 1L,
                lineLabel = "https://jisuzhuiju.com/vodplay/301-qq-1.html?token=abc",
            ),
        )
        assertNotNull(urlMessage)
        assertFalse(urlMessage!!.contains("jisuzhuiju", ignoreCase = true))
        assertFalse(urlMessage.contains("token", ignoreCase = true))
    }
}
