package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket

class DnsPinnedSocketConnectorTest {

    @Test
    fun `ip literal skips dns and applies tls hostname verification`() {
        val fakeSsl = FakeSslSocket()
        var connectedAddress: InetAddress? = null
        var verifiedHost: String? = null
        val connector = DnsPinnedSocketConnector(
            resolver = { throw AssertionError("DNS resolver must not run for IP literal") },
            rawSocketFactory = { address, _, _ ->
                connectedAddress = address
                Socket()
            },
            tlsWrapper = { _, _, _ -> fakeSsl },
            hostnameVerifier = HostnameVerifier { host, _ ->
                verifiedHost = host
                true
            },
            timeoutMs = 1_000,
        )

        val result = connector.connect("93.184.216.34", 443)

        assertTrue(result is VodPinnedConnectResult.Connected)
        assertEquals("93.184.216.34", connectedAddress?.hostAddress)
        assertEquals("93.184.216.34", verifiedHost)
        assertEquals("HTTPS", fakeSsl.params?.endpointIdentificationAlgorithm)
        assertEquals(1_000, fakeSsl.soTimeoutValue)
        assertEquals(1, fakeSsl.handshakeCount)
        assertFalse(fakeSsl.closed)
    }

    @Test
    fun `hostname verification failure closes tls and raw sockets`() {
        val fakeSsl = FakeSslSocket()
        val raw = Socket()
        val connector = DnsPinnedSocketConnector(
            resolver = { listOf(InetAddress.getByName("93.184.216.34")) },
            rawSocketFactory = { _, _, _ -> raw },
            tlsWrapper = { _, _, _ -> fakeSsl },
            hostnameVerifier = HostnameVerifier { _, _ -> false },
        )

        val result = connector.connect("cdn.example.test", 443)

        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertEquals(
            VodSiteError.TlsOrSafetyReject("hostname verification failed"),
            (result as VodPinnedConnectResult.Rejected).error,
        )
        assertTrue(fakeSsl.closed)
        assertTrue(raw.isClosed)
    }

    @Test
    fun `any unsafe resolved address rejects whole connection before sockets`() {
        var rawCalled = false
        val connector = DnsPinnedSocketConnector(
            addressSafetyCheck = { it.hostAddress != "127.0.0.1" },
            resolver = {
                listOf(
                    InetAddress.getByName("93.184.216.34"),
                    InetAddress.getByName("127.0.0.1"),
                )
            },
            rawSocketFactory = { _, _, _ ->
                rawCalled = true
                Socket()
            },
            tlsWrapper = { _, _, _ -> FakeSslSocket() },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
        )

        val result = connector.connect("cdn.example.test", 443)

        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertTrue((result as VodPinnedConnectResult.Rejected).error is VodSiteError.TlsOrSafetyReject)
        assertFalse(rawCalled)
    }

    @Test
    fun `default policy rejects loopback before dns and looks up nothing`() {
        val connector = DnsPinnedSocketConnector(
            resolver = { throw AssertionError("DNS must not run for rejected host") },
        )
        val result = connector.connect("127.0.0.1", 443)
        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertEquals(
            VodSiteError.TlsOrSafetyReject("host rejected by safety policy"),
            (result as VodPinnedConnectResult.Rejected).error,
        )
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://127.0.0.1/1.m3u8"))
    }

    @Test
    fun `loopback can only be allowed by explicit test injection`() {
        var rawCalled = false
        val connector = DnsPinnedSocketConnector(
            hostSafetyCheck = { true },
            addressSafetyCheck = { true },
            resolver = { throw AssertionError("DNS must not run for IP literal") },
            rawSocketFactory = { _, _, _ ->
                rawCalled = true
                Socket()
            },
            tlsWrapper = { _, _, _ -> FakeSslSocket() },
            hostnameVerifier = HostnameVerifier { _, _ -> true },
        )

        val result = connector.connect("127.0.0.1", 443)
        assertTrue(result is VodPinnedConnectResult.Connected)
        assertTrue(rawCalled)
        assertFalse(VodUrlSafetyPolicy.isAllowed("https://127.0.0.1/1.m3u8"))
    }

    @Test
    fun `ambiguous numeric ipv4 literal rejects without dns`() {
        val connector = DnsPinnedSocketConnector(
            resolver = { throw AssertionError("DNS must not run for numeric literal") },
        )
        val result = connector.connect("999.999.999.999", 443)
        assertTrue(result is VodPinnedConnectResult.Rejected)
        assertEquals(
            VodSiteError.TlsOrSafetyReject("ambiguous IPv4 literal"),
            (result as VodPinnedConnectResult.Rejected).error,
        )
    }
}

private class FakeSslSocket : SSLSocket() {
    var handshakeCount = 0
    var closed = false
    var params: SSLParameters? = null
    var soTimeoutValue = 0

    override fun startHandshake() {
        handshakeCount += 1
    }

    override fun getSession(): SSLSession = dummySession()

    override fun getSupportedCipherSuites(): Array<String> = emptyArray()
    override fun getEnabledCipherSuites(): Array<String> = emptyArray()
    override fun setEnabledCipherSuites(suites: Array<String>) {}
    override fun getSupportedProtocols(): Array<String> = emptyArray()
    override fun getEnabledProtocols(): Array<String> = emptyArray()
    override fun setEnabledProtocols(protocols: Array<String>) {}
    override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) {}
    override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) {}
    override fun setUseClientMode(mode: Boolean) {}
    override fun getUseClientMode(): Boolean = true
    override fun setNeedClientAuth(need: Boolean) {}
    override fun getNeedClientAuth(): Boolean = false
    override fun setWantClientAuth(want: Boolean) {}
    override fun getWantClientAuth(): Boolean = false
    override fun setEnableSessionCreation(flag: Boolean) {}
    override fun getEnableSessionCreation(): Boolean = false
    override fun getSSLParameters(): SSLParameters = params ?: super.getSSLParameters()
    override fun setSSLParameters(params: SSLParameters) {
        this.params = params
    }

    override fun setSoTimeout(timeout: Int) {
        soTimeoutValue = timeout
    }

    override fun close() {
        closed = true
    }
}

private fun dummySession(): SSLSession {
    val loader = FakeSslSocket::class.java.classLoader
    return Proxy.newProxyInstance(loader, arrayOf(SSLSession::class.java)) { _, method, _ ->
        when (method.name) {
            "getPeerHost" -> "cdn.example.test"
            "getPeerPort" -> 443
            "getProtocol" -> "TLSv1.3"
            "getCipherSuite" -> "TLS_AES_128_GCM_SHA256"
            "getCreationTime" -> 0L
            "getLastAccessedTime" -> 0L
            "isValid" -> true
            "getId" -> ByteArray(0)
            "getRequestedServerNames" -> emptyList<Any>()
            else -> when (method.returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                else -> null
            }
        }
    } as SSLSession
}
