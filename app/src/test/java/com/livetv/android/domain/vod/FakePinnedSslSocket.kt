package com.livetv.android.domain.vod

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import javax.net.ssl.HandshakeCompletedListener
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket

/**
 * Pinned TLS 连接测试用假 SSLSocket：不触网，按预置 response 字节提供输入流，
 * 并可让 startHandshake 阻塞以验证 token.cancel() 能立即关闭当前 socket。
 */
internal open class FakePinnedSslSocket(
    private val response: ByteArray = ByteArray(0),
) : SSLSocket() {
    val output = ByteArrayOutputStream()
    var handshakeCount = 0
    var closed = false
    var params: SSLParameters? = null
    var soTimeoutValue = 0
    var onClose: (() -> Unit)? = null
    var handshakeBlocker: (() -> Unit)? = null

    override fun startHandshake() {
        handshakeCount += 1
        handshakeBlocker?.invoke()
    }

    override fun getInputStream(): InputStream = ByteArrayInputStream(response)

    override fun getOutputStream(): OutputStream = output

    override fun getSession(): SSLSession = dummyPinnedSession()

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
        if (closed) return
        closed = true
        onClose?.invoke()
    }
}

private fun dummyPinnedSession(): SSLSession {
    val loader = FakePinnedSslSocket::class.java.classLoader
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
