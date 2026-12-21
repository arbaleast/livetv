package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VodSiteRegistryTest {

    private val validatorRegistry = VodSiteProfileValidator.Registry(
        schemaVersions = setOf(1),
        parserVersions = setOf("parser-1"),
        pagingStrategies = setOf("paging-1"),
        mediaUrlPolicies = setOf("media-1"),
        headerPolicies = setOf("header-1"),
        imageUrlPolicies = setOf("image-1"),
    )

    private fun profile(
        siteKey: String = "alpha",
        parserVersion: String = "parser-1",
    ) = VodSiteProfile(
        schemaVersion = 1,
        siteKey = siteKey,
        normalizedHost = "$siteKey.example.test",
        parserVersion = parserVersion,
        categories = emptyList(),
        pagingStrategyId = "paging-1",
        mediaUrlPolicyId = "media-1",
        headerPolicyId = "header-1",
        imageUrlPolicyId = "image-1",
    )

    private fun registration(
        profile: VodSiteProfile = profile(),
        capabilities: VodSiteCapabilities = VodSiteCapabilities(categories = true),
    ) = VodSiteRegistration(
        profile = profile,
        endpoint = VodSiteEndpointConfig("https://${profile.normalizedHost}"),
        capabilities = capabilities,
    )

    @Test
    fun `default closed gate excludes registrations`() {
        val registry = VodSiteRegistry.build(listOf(registration()), validatorRegistry)
        assertTrue(registry.enabledSites.isEmpty())
        assertFalse(registry.isEnabled("alpha"))
        assertNull(registry.findBySiteKey("alpha"))
    }

    @Test
    fun `enabled gate exposes immutable registrations and lookup`() {
        val reg = registration()
        val registry = VodSiteRegistry.build(
            registrations = listOf(reg),
            validatorRegistry = validatorRegistry,
            gate = VodSiteGate { true },
        )
        assertEquals(listOf(reg), registry.enabledSites)
        assertSame(reg, registry.findBySiteKey("alpha"))
        assertTrue(registry.isEnabled("alpha"))
        assertFalse(registry.isEnabled("beta"))
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (registry.enabledSites as MutableList<VodSiteRegistration>).add(reg)
        }
    }

    @Test
    fun `enabled registration with unregistered parser fails fast`() {
        val reg = registration(profile(parserVersion = "parser-unknown"))
        val error = assertThrows(VodSiteProfileValidator.RejectedException::class.java) {
            VodSiteRegistry.build(
                registrations = listOf(reg),
                validatorRegistry = validatorRegistry,
                gate = VodSiteGate { true },
            )
        }
        assertTrue(error.message.orEmpty().contains("parserVersion parser-unknown"))
    }

    @Test
    fun `enabled registration with unknown policy id fails fast`() {
        val reg = registration(
            profile().copy(mediaUrlPolicyId = "media-unknown"),
        )
        assertThrows(VodSiteProfileValidator.RejectedException::class.java) {
            VodSiteRegistry.build(
                registrations = listOf(reg),
                validatorRegistry = validatorRegistry,
                gate = VodSiteGate { true },
            )
        }
    }

    @Test
    fun `duplicate enabled site key fails fast`() {
        val first = registration(profile("alpha"))
        val second = registration(profile("alpha"))
        assertThrows(IllegalArgumentException::class.java) {
            VodSiteRegistry.build(
                registrations = listOf(first, second),
                validatorRegistry = validatorRegistry,
                gate = VodSiteGate { true },
            )
        }
    }

    @Test
    fun `requireAccepted returns profile and throws for rejected profile`() {
        val accepted = profile()
        assertSame(accepted, VodSiteProfileValidator.requireAccepted(accepted, validatorRegistry))
        assertThrows(VodSiteProfileValidator.RejectedException::class.java) {
            VodSiteProfileValidator.requireAccepted(
                profile(siteKey = " "),
                validatorRegistry,
            )
        }
    }

    @Test
    fun `capabilities default to unsupported`() {
        val capabilities = VodSiteCapabilities()
        assertFalse(capabilities.categories)
        assertFalse(capabilities.paging)
        assertFalse(capabilities.search)
        assertFalse(capabilities.detail)
        assertFalse(capabilities.detailSecondaryEpisodeFetch)
        assertFalse(capabilities.multiProvider)
        assertFalse(capabilities.lineSwitch)
    }
}
