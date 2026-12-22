package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodRequestHeaderPolicy
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A1-1 ikanbot 站点配置与策略的纯离线单测。
 *
 * 只使用合成配置与 `*.example.test` 域名，不发起任何网络请求。
 */
class IkanbotSiteProfileTest {

    @Test
    fun `profile validates and declares expected categories and capabilities`() {
        val profile = IkanbotSiteProfile.requireAcceptedProfile()

        assertEquals("ikanbot", profile.siteKey)
        assertEquals(IkanbotSiteProfile.BASE_URL, profile.normalizedHost)
        assertEquals(IkanbotSiteProfile.PARSER_VERSION, profile.parserVersion)
        assertEquals(
            listOf("movie", "tv"),
            profile.categories.map { it.categoryId },
        )
        assertEquals(
            setOf("movie", "tv"),
            IkanbotSiteProfile.ENDPOINT.categoryPaths.keys,
        )
        assertEquals(setOf("www2.ikanbot.com"), IkanbotSiteProfile.ENDPOINT.exactSiteHeaderHosts)
        assertTrue(IkanbotSiteProfile.CAPABILITIES.categories)
        assertTrue(IkanbotSiteProfile.CAPABILITIES.paging)
        assertTrue(IkanbotSiteProfile.CAPABILITIES.search)
        assertTrue(IkanbotSiteProfile.CAPABILITIES.detail)
        assertTrue(IkanbotSiteProfile.CAPABILITIES.detailSecondaryEpisodeFetch)
        assertTrue(IkanbotSiteProfile.CAPABILITIES.multiProvider)
        assertTrue(IkanbotSiteProfile.CAPABILITIES.lineSwitch)
    }

    @Test
    fun `registration is closed by default and enabled only by explicit gate`() {
        val registration = IkanbotSiteProfile.registration()

        val closed = VodSiteRegistry.build(
            listOf(registration),
            IkanbotSiteProfile.registry(),
        )
        assertTrue(closed.enabledSites.isEmpty())
        assertFalse(closed.isEnabled("ikanbot"))

        val enabled = VodSiteRegistry.build(
            listOf(registration),
            IkanbotSiteProfile.registry(),
            VodSiteGate { true },
        )
        assertEquals(1, enabled.enabledSites.size)
        assertEquals("ikanbot", enabled.enabledSites.single().siteKey)
        assertTrue(enabled.isEnabled("ikanbot"))

        val customHeaders = mapOf("User-Agent" to "custom-fixture", "X-Test" to "1")
        val created = IkanbotSiteProfile.createRegistration(siteHeaders = customHeaders)
        assertEquals(customHeaders, created.requestPolicy.playbackPage.siteHeaders)
        val customClosed = VodSiteRegistry.build(
            listOf(created),
            IkanbotSiteProfile.registry(),
        )
        assertTrue(customClosed.enabledSites.isEmpty())
        assertFalse(customClosed.isEnabled("ikanbot"))
    }

    @Test
    fun `policy ids are independent from xingfan and unknown ids fail fast`() {
        val profile = IkanbotSiteProfile.profile()

        assertNotEquals(XingfanSiteProfile.PARSER_VERSION, profile.parserVersion)
        assertNotEquals(XingfanSiteProfile.PAGING_STRATEGY, profile.pagingStrategyId)
        assertNotEquals(XingfanSiteProfile.MEDIA_URL_POLICY, profile.mediaUrlPolicyId)
        assertNotEquals(XingfanSiteProfile.HEADER_POLICY, profile.headerPolicyId)
        assertNotEquals(XingfanSiteProfile.IMAGE_URL_POLICY, profile.imageUrlPolicyId)
        assertEquals(
            5,
            setOf(
                profile.parserVersion,
                profile.pagingStrategyId,
                profile.mediaUrlPolicyId,
                profile.headerPolicyId,
                profile.imageUrlPolicyId,
            ).size,
        )

        val rejected = VodSiteProfileValidator.validate(
            profile.copy(parserVersion = "unknown-parser"),
            IkanbotSiteProfile.registry(),
        )
        assertTrue(rejected is VodSiteProfileValidator.Result.Rejected)
        assertTrue((rejected as VodSiteProfileValidator.Result.Rejected).reason.contains("parserVersion"))

        assertThrows(VodSiteProfileValidator.RejectedException::class.java) {
            VodSiteProfileValidator.requireAccepted(
                profile.copy(mediaUrlPolicyId = "unknown-media-policy"),
                IkanbotSiteProfile.registry(),
            )
        }
    }

    @Test
    fun `url helpers use documented paths and paging cursor`() {
        assertEquals("/play/movie-1001", IkanbotSiteProfile.detailPagePath("movie-1001"))
        assertEquals("/play/movie-1001", IkanbotSiteProfile.detailPageUrl("movie-1001"))
        assertEquals(
            "https://www2.ikanbot.com/hot/index-movie-热门.html",
            IkanbotSiteProfile.pageUrl("movie", null),
        )
        assertEquals(
            IkanbotSiteProfile.pageUrl("movie", 1),
            IkanbotSiteProfile.pageUrl("movie", null),
        )
        assertEquals(
            "https://www2.ikanbot.com/hot/index-movie-热门-p-2.html",
            IkanbotSiteProfile.pageUrl("movie", 2),
        )
        assertEquals(
            "https://www2.ikanbot.com/hot/index-tv-热门-p-3.html",
            IkanbotSiteProfile.pageUrl("tv", "p-3"),
        )
        assertEquals(
            "https://www2.ikanbot.com/api/getResN?videoId=work-1&mtype=1",
            IkanbotSiteProfile.resolveApiUrl("work-1", 1),
        )
        assertEquals(
            "https://www2.ikanbot.com/api/getResN?videoId=work-1&mtype=2",
            IkanbotSiteProfile.resolveApiUrl("work-1", 2),
        )
        assertTrue(IkanbotSiteProfile.isKnownCategory("movie"))
        assertTrue(IkanbotSiteProfile.isKnownCategory("tv"))
        assertFalse(IkanbotSiteProfile.isKnownCategory("anime"))
        assertThrows(IllegalArgumentException::class.java) {
            IkanbotSiteProfile.pageUrl("anime", 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            IkanbotSiteProfile.resolveApiUrl("work-1", 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            IkanbotSiteProfile.detailPagePath("  ")
        }
        listOf("../x", "a/b", "a?b", "a#b", "a b").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                IkanbotSiteProfile.detailPagePath(invalid)
            }
            assertThrows(IllegalArgumentException::class.java) {
                IkanbotSiteProfile.resolveApiUrl(invalid, 1)
            }
            assertFalse(IkanbotSiteProfile.isValidVideoId(invalid))
        }
        assertTrue(IkanbotSiteProfile.isValidVideoId("video-1001"))
    }

    @Test
    fun `site headers are restricted to exact host and non-media stages`() {
        val policies = IkanbotSiteProfile.requestPolicies()
        val endpoint = IkanbotSiteProfile.ENDPOINT
        assertEquals(IkanbotSiteProfile.RESOLVE_TIMEOUT_MS, policies.resolve.timeoutMs)
        assertTrue(policies.resolve.timeoutMs > VodRequestPolicy.DEFAULT_TIMEOUT_MS)
        val headers = IkanbotSiteProfile.defaultSiteHeaders()
        val siteUrl = "https://www2.ikanbot.com/api/getResN?videoId=w1&mtype=1"

        assertEquals("gzip", headers["Accept-Encoding"])
        assertTrue(headers.containsKey("User-Agent"))
        assertFalse(headers.keys.any { it.equals("Cookie", ignoreCase = true) })
        assertFalse(headers.keys.any { it.equals("Referer", ignoreCase = true) })
        assertTrue(IkanbotSiteProfile.PLAYBACK_MEDIA_HEADERS.isEmpty())

        for (stage in listOf(
            VodRequestStage.CATALOG,
            VodRequestStage.DETAIL,
            VodRequestStage.RESOLVE,
            VodRequestStage.PLAYBACK_PAGE,
        )) {
            assertEquals(
                headers,
                VodRequestHeaderPolicy.headersFor(policies, endpoint, siteUrl, stage),
            )
        }
        assertEquals(headers, policies.playbackPage.siteHeaders)
        assertTrue(policies.media.siteHeaders.isEmpty())
        assertTrue(policies.poster.siteHeaders.isEmpty())
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies,
                endpoint,
                siteUrl,
                VodRequestStage.MEDIA,
            ).isEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies,
                endpoint,
                "https://img.example.test/poster.jpg",
                VodRequestStage.POSTER,
            ).isEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies,
                endpoint,
                "https://www2.ikanbot.com.evil.test/api/getResN",
                VodRequestStage.RESOLVE,
            ).isEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies,
                endpoint,
                "https://cdn.www2.ikanbot.com/api/getResN",
                VodRequestStage.RESOLVE,
            ).isEmpty(),
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(
                policies,
                endpoint,
                "https://www2.ikanbot.com.evil.test/play/work-1",
                VodRequestStage.PLAYBACK_PAGE,
            ).isEmpty(),
        )

        val forgedMedia = VodRequestPolicy(
            stage = VodRequestStage.MEDIA,
            siteHeaders = headers,
        )
        assertTrue(
            VodRequestHeaderPolicy.headersFor(forgedMedia, endpoint, siteUrl).isEmpty(),
        )
    }

    @Test
    fun `content encoding accepts gzip identity and fails closed for others`() {
        assertTrue(IkanbotSiteProfile.isSupportedContentEncoding(null))
        assertTrue(IkanbotSiteProfile.isSupportedContentEncoding(""))
        assertTrue(IkanbotSiteProfile.isSupportedContentEncoding("identity"))
        assertTrue(IkanbotSiteProfile.isSupportedContentEncoding("gzip"))
        assertTrue(IkanbotSiteProfile.isSupportedContentEncoding("gzip, identity"))
        IkanbotSiteProfile.REJECTED_CONTENT_ENCODINGS.forEach { rejected ->
            assertFalse(
                "expected $rejected to be rejected",
                IkanbotSiteProfile.isSupportedContentEncoding(rejected),
            )
        }
        assertFalse(IkanbotSiteProfile.isSupportedContentEncoding("gzip, br"))
    }
}
