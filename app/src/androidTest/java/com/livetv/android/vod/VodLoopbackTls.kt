package com.livetv.android.vod

import java.io.InputStream
import java.net.HttpURLConnection
import java.security.KeyStore
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

/**
 * 仪器化回环测试的**单连接**自签 TLS 工具。
 *
 * 只构造局部 [SSLContext]，从不调用 `SSLContext.setDefault` /
 * `HttpsURLConnection.setDefaultSSLSocketFactory` / `...setDefaultHostnameVerifier`，
 * 不修改任何全局 TLS 状态。证书是测试专用 PKCS12，SAN 含 IP:127.0.0.1 与 DNS:localhost，
 * 仅用于本机回环，不信任任何外部主机。
 */
object VodLoopbackTls {
    private const val ASSET = "vod-test-loopback.p12"
    private const val PASSWORD = "vodtest123"
    private val ALLOWED_HOSTS = setOf("127.0.0.1", "localhost")

    private data class Material(
        val serverSocketFactory: SSLServerSocketFactory,
        val clientSocketFactory: SSLSocketFactory,
        val hostnameVerifier: HostnameVerifier,
    )

    @Volatile
    private var cached: Material? = null

    private fun material(input: InputStream): Material {
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            input.use { load(it, PASSWORD.toCharArray()) }
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, PASSWORD.toCharArray())
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore)
        }
        val serverContext = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        val clientContext = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
        // 证书 SAN 已含 IP:127.0.0.1 与 DNS:localhost；这里额外把主机名限定为回环两者，
        // 并仍委托平台默认验证器校验证书链与 SAN，杜绝信任扩展到任何外部主机。
        val platformVerifier = javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
        val verifier = HostnameVerifier { hostname, session ->
            hostname in ALLOWED_HOSTS && platformVerifier.verify(hostname, session)
        }
        return Material(serverContext.serverSocketFactory, clientContext.socketFactory, verifier)
    }

    /** 用 assets 中的测试证书初始化并返回服务端 SSLServerSocketFactory。 */
    fun init(input: InputStream) {
        cached = material(input)
    }

    fun createServerSocketFactory(): SSLServerSocketFactory =
        cached?.serverSocketFactory ?: throw IllegalStateException("VodLoopbackTls not initialized")

    /**
     * 返回只作用于当前 [HttpURLConnection] 的 TLS 配置闭包：
     * 设置局部 sslSocketFactory 与限定 127.0.0.1/localhost 的 hostnameVerifier，
     * 不触碰任何全局默认值。供 PlayerManager 的 connectionConfigurator 接缝注入。
     */
    fun createClientConfigurator(): (HttpURLConnection) -> Unit {
        val m = cached ?: throw IllegalStateException("VodLoopbackTls not initialized")
        return { conn ->
            if (conn is javax.net.ssl.HttpsURLConnection) {
                conn.sslSocketFactory = m.clientSocketFactory
                conn.hostnameVerifier = m.hostnameVerifier
            }
        }
    }

    /** 仅放行本机回环地址的 URL 安全校验覆盖，供 PlayerManager 接缝注入。 */
    fun loopbackUrlSafetyCheck(): (String) -> Boolean = { url ->
        try {
            val parsed = java.net.URI.create(url)
            parsed.scheme.equals("https", ignoreCase = true) &&
                parsed.host?.let { it in ALLOWED_HOSTS } == true
        } catch (_: Exception) {
            false
        }
    }
}
