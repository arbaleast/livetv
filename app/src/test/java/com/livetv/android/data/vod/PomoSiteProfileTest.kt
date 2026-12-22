package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodRequestHeaderPolicy
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PomoSiteProfileTest {

    @Test
    fun `profile uses independent ids and passes strict validation`() {
        val profile = PomoSiteProfile.profile()
        assertEquals("pomo", profile.siteKey)
        assertTrue(profile.parserVersion != Ncat22SiteProfile.PARSER_VERSION)
        assertTrue(profile.pagingStrategyId != Ncat22SiteProfile.PAGING_STRATEGY)
        assertTrue(profile.mediaUrlPolicyId != Ncat22SiteProfile.MEDIA_URL_POLICY)
        assertTrue(profile.headerPolicyId != Ncat22SiteProfile.HEADER_POLICY)
        assertTrue(profile.imageUrlPolicyId != Ncat22SiteProfile.IMAGE_URL_POLICY)
        assertEquals(profile, PomoSiteProfile.requireAcceptedProfile())
    }

    @Test
    fun `unregistered parser or policy ids fail fast`() {
        val registry = PomoSiteProfile.registry()
        assertThrows(VodSiteProfileValidator.RejectedException::class.java) {
            VodSiteProfileValidator.requireAccepted(
                PomoSiteProfile.profile().copy(parserVersion = "pomo-html-unknown"),
                registry,
            )
        }
        assertThrows(VodSiteProfileValidator.RejectedException::class.java) {
            VodSiteProfileValidator.requireAccepted(
                PomoSiteProfile.profile().copy(headerPolicyId = "pomo-unknown-header"),
                registry,
            )
        }
    }

    @Test
    fun `gate stays closed by default and registration is not implicitly enabled`() {
        val registration = PomoSiteProfile.createRegistration()
        assertEquals("pomo", registration.siteKey)
        assertFalse(VodSiteGate.Closed.isEnabled("pomo"))
        var enabled: Boolean? = null
        val registry = VodSiteRegistry.build(
            registrations = listOf(registration),
            validatorRegistry = PomoSiteProfile.registry(),
            gate = VodSiteGate { key ->
                enabled = key == "pomo"
                false
            },
        )
        assertEquals(true, enabled)
        assertTrue(registry.enabledSites.isEmpty())
        assertFalse(registry.isEnabled("pomo"))
    }

    @Test
    fun `site headers are exact-host only and media or poster never carry them`() {
        val policies = PomoSiteProfile.requestPolicies(
            siteHeaders = mapOf(
                "User-Agent" to "PomoFixture/1.0",
                "Referer" to "https://pomo.mom/",
            ),
        )
        assertTrue(policies.catalog.headers.isNotEmpty())
        assertTrue(policies.media.headers.isEmpty())
        assertTrue(policies.poster.headers.isEmpty())
        assertEquals(emptyMap<String, String>(), PomoSiteProfile.PLAYBACK_MEDIA_HEADERS)
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies.catalog,
                PomoSiteProfile.ENDPOINT,
                "https://pomo.mom/dianshiju",
            ).isNotEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies.catalog,
                PomoSiteProfile.ENDPOINT,
                "https://media.pomo-fixture.example/xigua/master.m3u8",
            ).isEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies.media,
                PomoSiteProfile.ENDPOINT,
                "https://pomo.mom/xigua/master.m3u8",
            ).isEmpty(),
        )
    }

    @Test
    fun `content encoding whitelist rejects unknown tokens`() {
        assertTrue(PomoSiteProfile.isSupportedContentEncoding(null))
        assertTrue(PomoSiteProfile.isSupportedContentEncoding("gzip"))
        assertTrue(PomoSiteProfile.isSupportedContentEncoding("gzip, identity"))
        assertFalse(PomoSiteProfile.isSupportedContentEncoding("zstd"))
        assertFalse(PomoSiteProfile.isSupportedContentEncoding("br"))
        assertFalse(PomoSiteProfile.isSupportedContentEncoding("deflate"))
        assertFalse(PomoSiteProfile.isSupportedContentEncoding("gzip, br"))
    }

    @Test
    fun `capabilities expose search after contract fixture verification while paging and secondary fetch stay enabled`() {
        assertTrue(PomoSiteProfile.CAPABILITIES.categories)
        assertTrue(PomoSiteProfile.CAPABILITIES.paging)
        assertTrue(PomoSiteProfile.CAPABILITIES.detail)
        assertTrue(PomoSiteProfile.CAPABILITIES.detailSecondaryEpisodeFetch)
        assertTrue(PomoSiteProfile.CAPABILITIES.multiProvider)
        assertTrue(PomoSiteProfile.CAPABILITIES.lineSwitch)
        assertTrue(PomoSiteProfile.SEARCH_CONTRACT_VERIFIED)
        assertTrue(PomoSiteProfile.CAPABILITIES.search)
    }

    @Test
    fun `page cursor uses path pages and rejects malformed cursors`() {
        assertEquals(null, PomoSiteProfile.encodePageCursor(1))
        assertEquals("2", PomoSiteProfile.encodePageCursor(2))
        assertEquals(1, PomoSiteProfile.decodePageCursor(null))
        assertEquals(3, PomoSiteProfile.decodePageCursor("3"))
        assertEquals("/dianshiju/page/2", PomoSiteProfile.categoryPagePath("dianshiju", "2"))
        assertEquals("2", PomoSiteProfile.parseCatalogPageCursor("/dianshiju/page/2", "dianshiju"))
        assertThrows(IllegalArgumentException::class.java) {
            PomoSiteProfile.decodePageCursor("0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PomoSiteProfile.detailPagePath("https://pomo.mom/1001")
        }
    }
}
