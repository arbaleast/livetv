package com.livetv.android.data.vod

import com.livetv.android.data.vod.xifang.XifangCatalogLoader
import com.livetv.android.data.vod.xifang.XifangSiteProfile
import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.readableVodSourceDisplayName
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import com.livetv.android.domain.vod.ui.VodPlayerSubtitleFormatter
import com.livetv.android.ui.vod.VodHostWiring
import com.livetv.android.ui.vod.buildVodSiteWiring
import com.livetv.android.ui.vod.defaultVodCatalogLoader
import com.livetv.android.ui.vod.vodPolicyRegistry
import com.livetv.android.ui.vod.vodSiteRegistrations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** xifang 档案、插件顺序、生产门禁与可读名称接入守卫。 */
class XifangWiringTest {

    @Test
    fun `profile exposes approved capabilities and control-only headers`() {
        val registration = XifangSiteProfile.createRegistration()
        assertEquals("xifang", registration.profile.siteKey)
        assertEquals("https://www.xifanys.com", registration.profile.normalizedHost)
        assertEquals(5, registration.profile.categories.size)
        assertEquals(
            listOf("dianying", "dianshiju", "zongyi", "dongman", "duanju"),
            registration.profile.categories.map { it.categoryId },
        )
        assertEquals(
            listOf("电影", "电视剧", "综艺", "动漫", "短剧"),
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
            setOf(XifangSiteProfile.SITE_HOST),
            registration.requestPolicy.catalog.allowedRedirectHosts,
        )
        assertEquals(VodHttpMethod.GET, registration.requestPolicy.detail.method)
        assertTrue(registration.requestPolicy.catalog.siteHeaders.isNotEmpty())
        assertEquals(XifangSiteProfile.DEFAULT_SITE_USER_AGENT, registration.requestPolicy.catalog.siteHeaders["User-Agent"])
        assertTrue(registration.requestPolicy.media.siteHeaders.isEmpty())
        assertTrue(registration.requestPolicy.poster.siteHeaders.isEmpty())
        assertTrue(registration.requestPolicy.media.allowedRedirectHosts.isEmpty())
        assertNull(registration.requestPolicy.resolve.siteHeaders["Referer"])
        assertNull(registration.requestPolicy.resolve.siteHeaders["Origin"])
        assertEquals(VodRequestStage.RESOLVE, registration.requestPolicy.resolve.stage)

        val profile = registration.profile
        assertNotNull(
            VodSiteProfileValidator.requireAccepted(profile, XifangSiteProfile.registry()),
        )
        assertEquals("xifang-html-1", profile.parserVersion)
    }

    @Test
    fun `builtin registration order inserts xifang after xingfan before pomo`() {
        assertEquals(
            listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju", "pomo"),
            VodBuiltinSitePlugins.all.map { it.siteKey },
        )
        assertEquals(
            listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju", "pomo"),
            vodSiteRegistrations().map { it.profile.siteKey },
        )
        val registry = VodBuiltinSitePlugins.all.map { it.validatorRegistry() }
            .reduce { acc, item ->
                VodSiteProfileValidator.Registry(
                    schemaVersions = acc.schemaVersions + item.schemaVersions,
                    parserVersions = acc.parserVersions + item.parserVersions,
                    pagingStrategies = acc.pagingStrategies + item.pagingStrategies,
                    mediaUrlPolicies = acc.mediaUrlPolicies + item.mediaUrlPolicies,
                    headerPolicies = acc.headerPolicies + item.headerPolicies,
                    imageUrlPolicies = acc.imageUrlPolicies + item.imageUrlPolicies,
                )
            }
        assertTrue(registry.parserVersions.contains(XifangSiteProfile.PARSER_VERSION))
        assertTrue(vodPolicyRegistry().parserVersions.contains(XifangSiteProfile.PARSER_VERSION))
    }

    @Test
    fun `production gate enables xifang and jisuzhuiju while keeping pomo closed`() {
        assertTrue(VodHostWiring.productionSiteGate.isEnabled("xifang"))
        assertTrue(VodHostWiring.productionSiteGate.isEnabled("jisuzhuiju"))
        assertFalse(VodHostWiring.productionSiteGate.isEnabled("pomo"))
        listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju").forEach {
            assertTrue(VodHostWiring.productionSiteGate.isEnabled(it))
        }
        assertEquals(
            listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju"),
            VodHostWiring.enabledSiteKeys().toList(),
        )
        assertEquals("xingfan", VodHostWiring.primaryCatalogSiteKey())
        assertNotNull(VodHostWiring.catalogLoader("xifang"))
        assertNotNull(VodHostWiring.catalogLoader("jisuzhuiju"))
        assertTrue(VodHostWiring.policyStampFor("xifang").isNotBlank())
    }

    @Test
    fun `open gate can create xifang runtime and dispatch its loaders`() {
        val openGate = VodSiteGate { true }
        val wiring = buildVodSiteWiring(openGate)
        assertTrue(wiring.enabledSiteKeys().contains("xifang"))
        assertEquals("xingfan", wiring.primaryCatalogSiteKey())
        assertNotNull(wiring.catalogLoader("xifang"))
        val loader = defaultVodCatalogLoader("xifang")
        assertNotNull(loader)
        assertTrue(loader is XifangCatalogLoaderAdapter)

        val plugin = VodBuiltinSitePlugins.all.single { it.siteKey == "xifang" }
        val runtime = plugin.createRuntime(VodSitePluginDependencies())
        assertTrue(runtime.catalogLoader is XifangCatalogLoaderAdapter)
        val sourceAdapter = runtime.sourceAdapter
        assertNotNull(sourceAdapter)
        assertTrue(sourceAdapter is VodSourceAdapter)
        assertEquals("xifang", sourceAdapter!!.siteKey)
    }

    @Test
    fun `all readable display mappings expose xifang name`() {
        assertEquals("稀饭线路", readableVodSourceDisplayName("xifang"))
        assertEquals("稀饭线路", readableVodSourceDisplayName(" xifang "))
        assertEquals("稀饭线路", VodWatchHistoryPolicy.sourceDisplayName("xifang"))
        assertEquals("稀饭线路", VodWorkCandidateResolver.readableSourceDisplayName("xifang", null))
        assertEquals(
            "720p · 稀饭",
            VodPlayerSubtitleFormatter.format("720p", null, "稀饭线路"),
        )
        assertEquals(
            "720p · 稀饭 · 备用",
            VodPlayerSubtitleFormatter.format("720p", null, "稀饭线路 · 备用"),
        )
    }
}
