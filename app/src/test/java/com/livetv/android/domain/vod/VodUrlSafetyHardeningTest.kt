package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class VodUrlSafetyHardeningTest {

    @Test
    fun `rejects newly added ipv4 reserved and special ranges`() {
        val blocked = listOf(
            "https://100.64.0.1/a",
            "https://100.127.255.254/a",
            "https://192.0.0.1/a",
            "https://192.0.2.1/a",
            "https://198.18.0.1/a",
            "https://198.19.255.254/a",
            "https://198.51.100.1/a",
            "https://203.0.113.1/a",
            "https://224.0.0.1/a",
            "https://239.255.255.254/a",
            "https://240.0.0.1/a",
            "https://255.255.255.255/a",
        )
        blocked.forEach { url ->
            assertFalse(url, VodUrlSafetyPolicy.isAllowed(url))
            assertEquals(url, UrlSafetyState.REJECTED, VodUrlSafetyPolicy.classify(url))
        }
    }

    @Test
    fun `allows public addresses adjacent to blocked ranges`() {
        val allowed = listOf(
            "https://100.63.255.255/a",
            "https://100.128.0.1/a",
            "https://192.0.1.1/a",
            "https://198.17.255.255/a",
            "https://198.20.0.1/a",
            "https://203.0.114.1/a",
            "https://8.8.8.8/a",
            "https://[2606:4700:4700::1111]/a",
        )
        allowed.forEach { url ->
            assertTrue(url, VodUrlSafetyPolicy.isAllowed(url))
            assertEquals(url, UrlSafetyState.VALIDATED_HTTPS, VodUrlSafetyPolicy.classify(url))
        }
    }

    @Test
    fun `rejects newly added ipv6 reserved prefixes and ambiguous ipv4 forms`() {
        val blocked = listOf(
            "https://[2001:db8::1]/a",
            "https://[2001::1]/a",
            "https://[2002::1]/a",
            "https://[64:ff9b::8.8.8.8]/a",
            "https://0177.0.0.1/a",
            "https://127.1/a",
            "https://2130706433/a",
            "https://0x7f.0.0.1/a",
        )
        blocked.forEach { url ->
            assertFalse(url, VodUrlSafetyPolicy.isAllowed(url))
        }
        assertFalse(VodUrlSafetyPolicy.isAllowedHost("2001:db8::1"))
        assertFalse(VodUrlSafetyPolicy.isAllowedHost("fe80::1"))
    }

    @Test
    fun `resolved address helper rejects reserved and accepts public endpoints`() {
        assertTrue(VodUrlSafetyPolicy.isAllowedResolvedAddress(InetAddress.getByName("93.184.216.34")))
        assertTrue(VodUrlSafetyPolicy.isAllowedResolvedAddress(InetAddress.getByName("2606:4700:4700::1111")))
        assertFalse(VodUrlSafetyPolicy.isAllowedResolvedAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(VodUrlSafetyPolicy.isAllowedResolvedAddress(InetAddress.getByName("198.18.0.1")))
        assertFalse(VodUrlSafetyPolicy.isAllowedResolvedAddress(InetAddress.getByName("2001:db8::1")))
    }
}
