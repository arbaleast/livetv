package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodSiteGate
import com.livetv.android.domain.vod.VodSiteProfile
import com.livetv.android.domain.vod.VodSiteProfileValidator
import com.livetv.android.domain.vod.VodSiteRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class A0D2bRegistryTest {

    private val registrations = listOf(
        XingfanSiteProfile.createRegistration(),
        IkanbotSiteProfile.createRegistration(),
        Ncat22SiteProfile.createRegistration(),
        PomoSiteProfile.createRegistration(),
    )

    private val validatorRegistry = XingfanSiteProfile.registry()
        .merge(IkanbotSiteProfile.registry())
        .merge(Ncat22SiteProfile.registry())
        .merge(PomoSiteProfile.registry())

    @Test
    fun `all four site registrations pass the combined validator`() {
        registry.forEach { registration ->
            assertEquals(
                VodSiteProfileValidator.Result.Accepted,
                VodSiteProfileValidator.validate(registration, validatorRegistry),
            )
        }
    }

    @Test
    fun `unregistered parser version fails fast`() {
        val unknown = XingfanSiteProfile.profile().copy(parserVersion = "unregistered-parser")
        assertThrows(VodSiteProfileValidator.RejectedException::class.java) {
            VodSiteProfileValidator.requireAccepted(unknown, validatorRegistry)
        }
    }

    @Test
    fun `production closed gate enables no new site but test gate enables all four`() {
        val closed = VodSiteRegistry.build(registrations, validatorRegistry, VodSiteGate.Closed)
        assertTrue(closed.enabledSites.isEmpty())
        assertFalse(closed.isEnabled("pomo"))

        val enabled = VodSiteRegistry.build(registrations, validatorRegistry, VodSiteGate { true })
        assertEquals(4, enabled.enabledSites.size)
        assertTrue(enabled.isEnabled("xingfan"))
        assertTrue(enabled.isEnabled("ikanbot"))
        assertTrue(enabled.isEnabled("ncat22"))
        assertTrue(enabled.isEnabled("pomo"))
    }

    private val registry: List<VodSiteProfile>
        get() = registrations.map { it.profile }
}
