package com.livetv.android.ui.vod

import com.livetv.android.data.vod.IkanbotSiteProfile
import com.livetv.android.data.vod.jisuzhuiju.JisuzhuijuSiteProfile
import com.livetv.android.data.vod.lxyy.LxyySiteProfile
import com.livetv.android.data.vod.Ncat22SiteProfile
import com.livetv.android.data.vod.xifang.XifangSiteProfile
import com.livetv.android.data.vod.XingfanSiteProfile
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodCatalogLoader
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-1 宿主装配：生产门禁基线、可注入门禁双路径、策略 fail-fast、零站点头泄漏守卫。 */
class B1HostWiringGateTest {

    private class FakeLoader : VodCatalogLoader {
        override fun loadPage(categoryId: String, page: Int): VodPageResult =
            VodPageResult.PageError(page, VodLoadError.PARSE)

        override fun loadDetail(workId: String, detailPageUrl: String): VodDetailResult =
            VodDetailResult.Failure(VodLoadError.PARSE)

        override fun searchPage(query: String, page: Int): VodSearchPageResult =
            VodSearchPageResult.PageError(page, VodLoadError.PARSE)
    }

    @Test
    fun `production gate exposes six priority sites`() {
        val expectedOrder = listOf(
            IkanbotSiteProfile.SITE_KEY,
            Ncat22SiteProfile.SITE_KEY,
            XingfanSiteProfile.SITE_KEY,
            XifangSiteProfile.SITE_KEY,
            JisuzhuijuSiteProfile.SITE_KEY,
            LxyySiteProfile.SITE_KEY,
        )
        assertEquals(expectedOrder.toSet(), VodHostWiring.enabledSiteKeys())
        assertEquals(expectedOrder, VodHostWiring.siteRegistry.enabledSites.map { it.siteKey })
        assertEquals(expectedOrder, VodHostWiring.searchSiteKeys())
        assertEquals(XingfanSiteProfile.SITE_KEY, VodHostWiring.primaryCatalogSiteKey())
        assertNotNull(VodHostWiring.catalogLoader(IkanbotSiteProfile.SITE_KEY))
        assertNotNull(VodHostWiring.catalogLoader(Ncat22SiteProfile.SITE_KEY))
        assertNotNull(VodHostWiring.catalogLoader(XingfanSiteProfile.SITE_KEY))
        assertNotNull(VodHostWiring.catalogLoader(XifangSiteProfile.SITE_KEY))
        assertNotNull(VodHostWiring.catalogLoader(JisuzhuijuSiteProfile.SITE_KEY))
        assertNotNull(VodHostWiring.catalogLoader(LxyySiteProfile.SITE_KEY))
        assertTrue(VodHostWiring.siteRegistry.isEnabled(XifangSiteProfile.SITE_KEY))
        assertTrue(VodHostWiring.siteRegistry.isEnabled(JisuzhuijuSiteProfile.SITE_KEY))
        assertTrue(VodHostWiring.siteRegistry.isEnabled(LxyySiteProfile.SITE_KEY))
        assertTrue(VodHostWiring.productionSiteGate.isEnabled(XifangSiteProfile.SITE_KEY))
        assertTrue(VodHostWiring.productionSiteGate.isEnabled(JisuzhuijuSiteProfile.SITE_KEY))
        assertTrue(VodHostWiring.productionSiteGate.isEnabled(LxyySiteProfile.SITE_KEY))
        assertEquals(6, VodHostWiring.siteRegistry.enabledSites.size)
        assertTrue(VodHostWiring.hasValidatedProfile())
    }

    @Test
    fun `disabled site refuses direct playback resolver and policy stamp`() {
        listOf("disabled-site").forEach { blockedKey ->
            assertEquals("", VodHostWiring.policyStampFor(blockedKey))
            val ref = VodEpisodeRef(blockedKey, "1", "src", "1", "https://disabled.example.test/play/1")
            val result = VodHostWiring.resolverFor(blockedKey).resolve(ref, forceRefresh = false)
            assertTrue(result is VodResolveResult.Failure)
            assertEquals(StreamResolveError.UNSUPPORTED_SOURCE, (result as VodResolveResult.Failure).error)
        }
        listOf(
            IkanbotSiteProfile.SITE_KEY,
            Ncat22SiteProfile.SITE_KEY,
            XingfanSiteProfile.SITE_KEY,
            XifangSiteProfile.SITE_KEY,
            JisuzhuijuSiteProfile.SITE_KEY,
            LxyySiteProfile.SITE_KEY,
        ).forEach { assertTrue(VodHostWiring.policyStampFor(it).isNotBlank()) }
    }

    @Test
    fun `closed gate dispatches no loaders and reports no visible entry`() {
        val wiring = buildVodSiteWiring(VodSiteGate.Closed, loaderFactory = { FakeLoader() })
        assertTrue(wiring.enabledSiteKeys().isEmpty())
        assertTrue(wiring.searchSiteKeys().isEmpty())
        assertNull(wiring.primaryCatalogSiteKey())
        listOf(
            XingfanSiteProfile.SITE_KEY,
            IkanbotSiteProfile.SITE_KEY,
            Ncat22SiteProfile.SITE_KEY,
            XifangSiteProfile.SITE_KEY,
            JisuzhuijuSiteProfile.SITE_KEY,
            LxyySiteProfile.SITE_KEY,
        ).forEach { assertNull(wiring.catalogLoader(it)) }
    }

    @Test
    fun `open gate dispatches all six registered sites and keeps immutable registry`() {
        val wiring = buildVodSiteWiring(VodSiteGate { true }, loaderFactory = { FakeLoader() })
        assertEquals(
            setOf(
                XingfanSiteProfile.SITE_KEY,
                IkanbotSiteProfile.SITE_KEY,
                Ncat22SiteProfile.SITE_KEY,
                XifangSiteProfile.SITE_KEY,
                JisuzhuijuSiteProfile.SITE_KEY,
                LxyySiteProfile.SITE_KEY,
            ),
            wiring.enabledSiteKeys(),
        )
        assertEquals(XingfanSiteProfile.SITE_KEY, wiring.primaryCatalogSiteKey())
        wiring.enabledSiteKeys().forEach { assertNotNull(wiring.catalogLoader(it)) }
        assertTrue(wiring.searchSiteKeys().isNotEmpty())
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (wiring.siteRegistry.enabledSites as MutableList<Any>).clear()
        }
    }

    @Test
    fun `unregistered policy id fails fast instead of falling back to xingfan`() {
        val emptyRegistry = VodSiteProfileValidator.Registry(
            schemaVersions = emptySet(),
            parserVersions = emptySet(),
            pagingStrategies = emptySet(),
            mediaUrlPolicies = emptySet(),
            headerPolicies = emptySet(),
            imageUrlPolicies = emptySet(),
        )
        assertThrows(VodSiteProfileValidator.RejectedException::class.java) {
            buildVodSiteRegistry(VodSiteGate { true }, emptyRegistry)
        }
    }

    @Test
    fun `site gate defaults closed and has no open default`() {
        val registry = File("src/main/java/com/livetv/android/domain/vod/VodSiteRegistry.kt")
            .readText(Charsets.UTF_8)
        assertTrue(registry.contains("val Closed: VodSiteGate = VodSiteGate { false }"))
        assertTrue(registry.contains("gate: VodSiteGate = VodSiteGate.Closed"))
        assertFalse(registry.contains("VodSiteGate.Open"))
    }

    @Test
    fun `production playback wires one shot coordinator and playback observations`() {
        val player = File("src/main/java/com/livetv/android/player/PlayerManager.kt").readText(Charsets.UTF_8)
        assertTrue(player.contains("configureVodOneShot("))
        assertTrue(player.contains("oneShotHandoff = if (isVod) vodOneShotHandoff else null"))
        assertTrue(player.contains("oneShotSessionKey = if (isVod) session?.oneShotSessionKey else null"))
        val activity = File("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt").readText(Charsets.UTF_8)
        val coordinator = File("src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt").readText(Charsets.UTF_8)
        assertTrue(coordinator.contains("VodHostWiring.prepareAutoSource("))
        assertTrue(coordinator.contains("playerManager.configureVodOneShot("))
        assertFalse(activity.contains("observeTimeToFirstByte(loadEventInfo.loadDurationMs)"))
        assertFalse(coordinator.contains("observeTimeToFirstByte(loadEventInfo.loadDurationMs)"))
        assertTrue(activity.contains("ttfbMs = null"))
        assertTrue(coordinator.contains("observeRebuffer("))
        assertTrue(coordinator.contains("observePlayedDuration("))
        val hosting = File("src/main/java/com/livetv/android/ui/vod/VodHostWiring.kt").readText(Charsets.UTF_8)
        assertTrue(hosting.contains("val candidatePreparationCoordinator: VodCandidatePreparationCoordinator"))
        assertTrue(hosting.contains("VodCandidatePreparer"))
        assertTrue(hosting.contains("prefetchManifest("))
    }

    @Test
    fun `one shot handoff is configured after startup clearing and cannot be wiped immediately`() {
        val activity = File("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt")
            .readText(Charsets.UTF_8)
        val coordinator = File("src/main/java/com/livetv/android/ui/vod/VodPlaybackCoordinator.kt")
            .readText(Charsets.UTF_8)
        val startIndex = activity.indexOf("playerManager.start(null)")
        val playIndex = activity.indexOf("playCurrent()", startIndex = startIndex)
        assertTrue("起播前必须先完成 PlayerManager.start", startIndex >= 0)
        assertTrue("起播与 one-shot 配置必须在 start 清理之后执行", playIndex > startIndex)
        assertTrue(coordinator.contains("playerManager.configureVodOneShot("))
        assertEquals(1, Regex("playerManager\\.start\\(").findAll(activity).count())
    }

    @Test
    fun `one shot memory handoff bypasses site headers and uses redirected base`() {
        val factory = File("src/main/java/com/livetv/android/media/ScopedHeaderDataSourceFactory.kt").readText(Charsets.UTF_8)
        assertTrue(factory.contains("VodOneShotManifestResolver.resolve"))
        assertTrue(factory.contains("VodOneShotResolution.Hit"))
        assertTrue(factory.contains("ByteArrayDataSource(resolution.bytes)"))
        assertTrue(factory.contains("memoryDelegate = memory"))
        assertTrue(factory.contains("memoryDelegate?.read"))
        assertTrue(factory.contains("memory.close()"))
        assertTrue(factory.contains("memoryDelegate?.uri"))
        // 内存路径不注入任何请求头；站点头过滤只留在后面的网络回退分支。
        val hitBlock = factory.substring(
            factory.indexOf("if (resolution is VodOneShotResolution.Hit)"),
            factory.indexOf("var spec = dataSpec"),
        )
        assertFalse(hitBlock.contains("Header", ignoreCase = true))
        assertFalse(hitBlock.contains("RequestProperty", ignoreCase = true))
    }

    @Test
    fun `quality store persists only whitelisted local fields`() {
        val wiring = File("src/main/java/com/livetv/android/ui/vod/VodHostWiring.kt").readText(Charsets.UTF_8)
        assertTrue(wiring.contains("FileVodSourceQualityStore"))
        assertTrue(wiring.contains("QUALITY_STORE_FILE"))
        assertTrue(wiring.contains("applicationContext.filesDir"))
        // 存储边界以"只写白名单字段"为准：持久化实现只编码质量统计快照，
        // 并在读取时逐条拒绝凭据样式字段；文档注释里出现 Cookie 不算泄漏。
        val storeImpl = File("src/main/java/com/livetv/android/domain/vod/FileVodSourceQualityStore.kt")
            .readText(Charsets.UTF_8)
        assertTrue(storeImpl.contains("VodSourceQualitySnapshotCodec.encode(delegate.snapshot())"))
        assertTrue(storeImpl.contains("isDirty"))
        assertFalse(storeImpl.contains("writeText(raw"))
    }
}
