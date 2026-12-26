package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodRequestHeaderPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Ncat22SiteProfileTest {

    @Test
    fun `profile declares ncat22 contract with independent policy ids`() {
        val profile = Ncat22SiteProfile.profile()

        assertEquals("ncat22", profile.siteKey)
        assertEquals(Ncat22SiteProfile.BASE_URL, profile.normalizedHost)
        assertEquals("ncat22-html-1", profile.parserVersion)
        assertEquals(1, profile.schemaVersion)
        assertEquals("ncat22-single-page", profile.pagingStrategyId)
        assertEquals("ncat22-media-https-safe", profile.mediaUrlPolicyId)
        assertEquals("ncat22-exact-site-host", profile.headerPolicyId)
        assertEquals("ncat22-poster-https-safe", profile.imageUrlPolicyId)
        assertEquals(listOf("movie", "tv", "anime"), profile.categories.map { it.categoryId })

        assertNotEquals(XingfanSiteProfile.PARSER_VERSION, profile.parserVersion)
        assertNotEquals(IkanbotSiteProfile.MEDIA_URL_POLICY, profile.mediaUrlPolicyId)
        assertNotEquals(IkanbotSiteProfile.HEADER_POLICY, profile.headerPolicyId)
        assertNotEquals(IkanbotSiteProfile.IMAGE_URL_POLICY, profile.imageUrlPolicyId)
        assertNotEquals(XingfanSiteProfile.MEDIA_URL_POLICY, profile.mediaUrlPolicyId)
        assertNotEquals(XingfanSiteProfile.HEADER_POLICY, profile.headerPolicyId)
        assertNotEquals(XingfanSiteProfile.IMAGE_URL_POLICY, profile.imageUrlPolicyId)

        val capabilities = Ncat22SiteProfile.createRegistration().capabilities
        assertTrue(capabilities.categories)
        assertTrue(capabilities.search)
        assertTrue(capabilities.detail)
        assertTrue(capabilities.multiProvider)
        assertTrue(capabilities.lineSwitch)
        assertFalse(capabilities.paging)
        assertFalse(capabilities.detailSecondaryEpisodeFetch)
    }

    @Test
    fun `unknown profile metadata is rejected by validator`() {
        val profile = Ncat22SiteProfile.profile()
        val registry = Ncat22SiteProfile.registry()
        val rejected = listOf(
            profile.copy(schemaVersion = 999),
            profile.copy(parserVersion = "unknown-parser"),
            profile.copy(pagingStrategyId = "unknown-paging"),
            profile.copy(mediaUrlPolicyId = "unknown-media"),
            profile.copy(headerPolicyId = "unknown-header"),
            profile.copy(imageUrlPolicyId = "unknown-image"),
        )

        rejected.forEach { candidate ->
            val result = VodSiteProfileValidator.validate(candidate, registry)
            assertTrue("expected rejected: $candidate", result is VodSiteProfileValidator.Result.Rejected)
            assertThrows(VodSiteProfileValidator.RejectedException::class.java) {
                VodSiteProfileValidator.requireAccepted(candidate, registry)
            }
        }
        assertTrue(
            VodSiteProfileValidator.validate(profile, registry) is VodSiteProfileValidator.Result.Accepted,
        )
    }

    @Test
    fun `registration stays disabled under closed gate and is available only with explicit gate`() {
        val registration = Ncat22SiteProfile.createRegistration()
        val closed = VodSiteRegistry.build(
            registrations = listOf(registration),
            validatorRegistry = Ncat22SiteProfile.registry(),
            gate = VodSiteGate.Closed,
        )
        assertTrue(closed.enabledSites.isEmpty())
        assertFalse(closed.isEnabled("ncat22"))
        assertNull(closed.findBySiteKey("ncat22"))

        val opened = VodSiteRegistry.build(
            registrations = listOf(registration),
            validatorRegistry = Ncat22SiteProfile.registry(),
            gate = VodSiteGate { it == "ncat22" },
        )
        assertTrue(opened.isEnabled("ncat22"))
        assertNotNull(opened.findBySiteKey("ncat22"))
        assertEquals("ncat22-html-1", opened.findBySiteKey("ncat22")!!.profile.parserVersion)
        assertEquals(1, opened.enabledSites.size)
    }

    @Test
    fun `excluded channel four is rejected and known categories are page one only`() {
        assertEquals("/channel/1.html", Ncat22SiteProfile.categoryPath("movie"))
        assertEquals("/channel/2.html", Ncat22SiteProfile.categoryPath("tv"))
        assertEquals("/channel/3.html", Ncat22SiteProfile.categoryPath("anime"))
        assertTrue(Ncat22SiteProfile.isKnownCategory("movie"))
        assertTrue(Ncat22SiteProfile.isKnownCategory("tv"))
        assertTrue(Ncat22SiteProfile.isKnownCategory("anime"))
        assertTrue(Ncat22SiteProfile.isExcludedChannelPath("/channel/4.html"))
        assertTrue(Ncat22SiteProfile.isExcludedChannelPath("/channel/4.html?page=2"))
        assertFalse(Ncat22SiteProfile.isExcludedChannelPath("/channel/1.html"))
        assertFalse(Ncat22SiteProfile.isKnownCategory("channel4"))
        assertFalse(Ncat22SiteProfile.isKnownCategory(""))
    }

    @Test
    fun `site headers are sent only to exact site host and never to media or poster`() {
        val endpoint = Ncat22SiteProfile.ENDPOINT
        val policies = Ncat22SiteProfile.requestPolicies()
        val headers = Ncat22SiteProfile.defaultSiteHeaders()
        val siteUrl = "https://www.ncat22.com/channel/1.html"

        assertEquals(setOf("www.ncat22.com"), endpoint.exactSiteHeaderHosts)
        assertEquals(setOf("User-Agent", "Accept-Encoding"), headers.keys)
        assertEquals("gzip", headers["Accept-Encoding"])
        assertEquals(headers, VodRequestHeaderPolicy.headersFor(policies, endpoint, siteUrl, VodRequestStage.CATALOG))
        assertEquals(headers, VodRequestHeaderPolicy.headersFor(policies, endpoint, siteUrl, VodRequestStage.DETAIL))
        assertEquals(headers, VodRequestHeaderPolicy.headersFor(policies, endpoint, siteUrl, VodRequestStage.RESOLVE))
        assertEquals(
            headers,
            VodRequestHeaderPolicy.headersFor(policies, endpoint, siteUrl, VodRequestStage.PLAYBACK_PAGE),
        )

        val otherHosts = listOf(
            "https://cdn.example.invalid/live/ncat22/index.m3u8",
            "https://www.ncat22.com.evil.example/channel/1.html",
            "https://sub.www.ncat22.com/channel/1.html",
            "https://ncat22.com/channel/1.html",
        )
        otherHosts.forEach { url ->
            assertTrue(
                "site headers leaked to $url",
                VodRequestHeaderPolicy.headersFor(policies, endpoint, url, VodRequestStage.CATALOG).isEmpty(),
            )
        }
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies,
                endpoint,
                "https://www.ncat22.com/live/x.m3u8",
                VodRequestStage.MEDIA,
            ).isEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies,
                endpoint,
                "https://www.ncat22.com/poster/x.jpg",
                VodRequestStage.POSTER,
            ).isEmpty(),
        )
        assertTrue(Ncat22SiteProfile.PLAYBACK_MEDIA_HEADERS.isEmpty())
    }

    @Test
    fun `playback page is separate canonical path and media headers stay empty`() {
        val path = Ncat22SiteProfile.playPagePath("vod_1001", "src_main", "ep_01")
        assertEquals("/play/vod_1001-src_main-ep_01.html", path)
        assertEquals(
            "https://www.ncat22.com/play/vod_1001-src_main-ep_01.html",
            Ncat22SiteProfile.playPageUrl("vod_1001", "src_main", "ep_01"),
        )
        assertFalse(path.contains(".m3u8"))
        assertTrue(Ncat22SiteProfile.PLAYBACK_MEDIA_HEADERS.isEmpty())
        assertTrue(Ncat22SiteProfile.isValidId("vod_1001"))
        assertFalse(Ncat22SiteProfile.isValidId("src-main"))
        assertFalse(Ncat22SiteProfile.isValidId("../escape"))
        assertFalse(Ncat22SiteProfile.isValidId(""))
        assertThrows(IllegalArgumentException::class.java) {
            Ncat22SiteProfile.playPagePath("vod_1001", "", "ep_01")
        }
    }

    @Test
    fun `content encoding whitelist fails closed for zstd br and deflate`() {
        assertTrue(Ncat22SiteProfile.isSupportedContentEncoding(null))
        assertTrue(Ncat22SiteProfile.isSupportedContentEncoding(""))
        assertTrue(Ncat22SiteProfile.isSupportedContentEncoding("gzip"))
        assertTrue(Ncat22SiteProfile.isSupportedContentEncoding("identity"))
        assertTrue(Ncat22SiteProfile.isSupportedContentEncoding("gzip, identity"))
        assertFalse(Ncat22SiteProfile.isSupportedContentEncoding("zstd"))
        assertFalse(Ncat22SiteProfile.isSupportedContentEncoding("br"))
        assertFalse(Ncat22SiteProfile.isSupportedContentEncoding("deflate"))
        assertFalse(Ncat22SiteProfile.isSupportedContentEncoding("gzip, br"))
        assertFalse(Ncat22SiteProfile.isSupportedContentEncoding("zstd, gzip"))
    }

    @Test
    fun `request policies keep control GET and no range while parser version is accepted`() {
        val policies = Ncat22SiteProfile.requestPolicies()
        policies.all.forEach { policy ->
            assertEquals(com.livetv.android.domain.vod.VodHttpMethod.GET, policy.method)
            assertEquals(com.livetv.android.domain.vod.VodRequestPolicy.DEFAULT_TIMEOUT_MS, policy.timeoutMs)
            assertEquals(2L * 1024 * 1024, policy.maxResponseBytes)
        }
        listOf(policies.catalog, policies.detail, policies.resolve, policies.playbackPage).forEach { policy ->
            assertTrue(policy.followRedirects)
        }
        assertFalse(policies.media.followRedirects)
        assertFalse(policies.poster.followRedirects)
        assertTrue(Ncat22SiteProfile.requireAcceptedProfile().parserVersion == "ncat22-html-1")
        assertEquals("https://www.ncat22.com/search?k=%E5%90%88%E6%88%90", Ncat22SiteProfile.searchUrl("合成"))
        assertEquals(
            "https://www.ncat22.com/search?k=%E5%90%88%E6%88%90&t=token_1",
            Ncat22SiteProfile.searchUrl("合成", "token_1"),
        )
    }
}
