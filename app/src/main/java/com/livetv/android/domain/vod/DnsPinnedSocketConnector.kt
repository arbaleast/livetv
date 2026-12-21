package com.livetv.android.domain.vod

import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * DNS 固定建连结果。
 */
sealed interface VodPinnedConnectResult {
    data class Connected(val connection: VodPinnedTlsConnection) : VodPinnedConnectResult

    data class Rejected(val error: VodSiteError) : VodPinnedConnectResult
}

/** 已建立并通过主机名校验的 TLS 连接；调用方负责关闭。 */
data class VodPinnedTlsConnection(
    val socket: SSLSocket,
    val connectedAddress: InetAddress,
    val originalHost: String,
) : Closeable {
    val resolvedAddress: InetAddress
        get() = connectedAddress

    override fun close() {
        runCatching { socket.close() }
    }
}

/**
 * DNS 解析一次、校全部地址、按已校验 IP 建连并保留原始主机名做 TLS 校验的连接原语。
 *
 * - 任一解析地址不安全则整体拒绝，不降级尝试其他地址；
 * - IP 字面量跳过 DNS，按字面量校验；歧义数字写法直接拒绝；
 * - 连接使用已校验 IP，但 TLS SNI/证书校验始终使用原始主机名；
 * - API 24+ 设置 `endpointIdentificationAlgorithm = HTTPS`，握手后显式
 *   [HostnameVerifier.verify]，失败立即关闭 Socket；
 * - 不在失败后重新解析 DNS；多地址只在已一次性校验的列表内顺序尝试建连。
 *
 * 本类只负责建连原语，不实现完整 HTTP/1.1 framing；chunked、gzip、Range、
 * 超时与重定向策略由后续 HTTP 数据源接入时补齐。
 *
 * 生产默认拒绝回环地址；测试如需 loopback，只能注入自定义 safety 回调，
 * 不得修改 [VodUrlSafetyPolicy] 的全局默认行为。
 */
class DnsPinnedSocketConnector(
    private val hostSafetyCheck: (String) -> Boolean = { VodUrlSafetyPolicy.isAllowedHost(it) },
    private val addressSafetyCheck: (InetAddress) -> Boolean = { VodUrlSafetyPolicy.isAllowedResolvedAddress(it) },
    private val resolver: (String) -> List<InetAddress> = { host -> InetAddress.getAllByName(host).toList() },
    private val rawSocketFactory: (InetAddress, Int, Int) -> Socket = { address, port, timeoutMs ->
        Socket().apply { connect(InetSocketAddress(address, port), timeoutMs) }
    },
    private val tlsWrapper: (Socket, String, Int) -> SSLSocket = { socket, host, port ->
        (SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket(socket, host, port, true) as SSLSocket
    },
    private val hostnameVerifier: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier(),
    private val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
) {
    init {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
    }

    fun connect(host: String, port: Int): VodPinnedConnectResult = connect(host, port, timeoutMs)

    fun connect(host: String, port: Int, timeoutMs: Int): VodPinnedConnectResult {
        if (port !in 1..65535) return VodPinnedConnectResult.Rejected(VodSiteError.TlsOrSafetyReject("invalid port"))
        if (timeoutMs <= 0) return VodPinnedConnectResult.Rejected(VodSiteError.TlsOrSafetyReject("invalid timeout"))

        val originalHost = host.trim().removePrefix("[").removeSuffix("]").trimEnd('.')
        if (originalHost.isEmpty()) {
            return VodPinnedConnectResult.Rejected(VodSiteError.TlsOrSafetyReject("host blank"))
        }
        val normalizedHost = originalHost.lowercase(Locale.US)
        if (!hostSafetyCheck(normalizedHost)) {
            return VodPinnedConnectResult.Rejected(VodSiteError.TlsOrSafetyReject("host rejected by safety policy"))
        }

        val addresses: List<InetAddress> = when {
            normalizedHost.contains(':') -> {
                val literal = parseIpv6Literal(normalizedHost)
                    ?: return VodPinnedConnectResult.Rejected(VodSiteError.TlsOrSafetyReject("invalid IPv6 literal"))
                listOf(literal)
            }

            parseIpv4Literal(normalizedHost) != null -> listOf(parseIpv4Literal(normalizedHost)!!)

            looksLikeIpv4Literal(normalizedHost) ->
                return VodPinnedConnectResult.Rejected(VodSiteError.TlsOrSafetyReject("ambiguous IPv4 literal"))

            else -> try {
                resolver(normalizedHost)
            } catch (e: Exception) {
                return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
            }
        }

        if (addresses.isEmpty()) {
            return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
        }
        if (addresses.any { !addressSafetyCheck(it) }) {
            return VodPinnedConnectResult.Rejected(VodSiteError.TlsOrSafetyReject("resolved address rejected by safety policy"))
        }

        var rawSocket: Socket? = null
        var connectedAddress: InetAddress? = null
        for (address in addresses) {
            try {
                rawSocket = rawSocketFactory(address, port, timeoutMs)
                connectedAddress = address
                break
            } catch (e: Exception) {
                // 所有地址均已一次性校验；只尝试列表内地址，不重新解析 DNS。
            }
        }
        val connected = rawSocket ?: return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
        val address = connectedAddress ?: return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)

        val ssl = try {
            tlsWrapper(connected, normalizedHost, port)
        } catch (e: Exception) {
            closeQuietly(connected)
            return VodPinnedConnectResult.Rejected(VodSiteError.TlsOrSafetyReject("tls socket creation failed"))
        }

        try {
            ssl.soTimeout = timeoutMs
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            ssl.startHandshake()
        } catch (e: Exception) {
            closeQuietly(ssl)
            closeQuietly(connected)
            return VodPinnedConnectResult.Rejected(VodSiteError.TlsOrSafetyReject("tls handshake failed"))
        }

        val verified = try {
            hostnameVerifier.verify(normalizedHost, ssl.session)
        } catch (e: Exception) {
            false
        }
        if (!verified) {
            closeQuietly(ssl)
            closeQuietly(connected)
            return VodPinnedConnectResult.Rejected(VodSiteError.TlsOrSafetyReject("hostname verification failed"))
        }

        return VodPinnedConnectResult.Connected(
            VodPinnedTlsConnection(
                socket = ssl,
                connectedAddress = address,
                originalHost = normalizedHost,
            ),
        )
    }

    private fun parseIpv4Literal(host: String): InetAddress? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        if (parts.any { it.isEmpty() || it.length > 3 || it.any { c -> c !in '0'..'9' } }) return null
        if (parts.any { it.length > 1 && it.startsWith('0') }) return null
        val octets = parts.map { it.toIntOrNull() ?: return null }
        if (octets.any { it !in 0..255 }) return null
        val bytes = ByteArray(4) { octets[it].toByte() }
        return runCatching { InetAddress.getByAddress(bytes) }.getOrNull()
    }

    private fun parseIpv6Literal(host: String): InetAddress? {
        if (!host.contains(':') || host.contains('%')) return null
        return runCatching { InetAddress.getByName(host) }.getOrNull()
    }

    private fun looksLikeIpv4Literal(host: String): Boolean {
        if (!host.contains('.')) return false
        val parts = host.split('.')
        return parts.isNotEmpty() && parts.all { part ->
            part.isNotEmpty() && (
                part.all { c -> c in '0'..'9' } ||
                    (part.startsWith("0x", ignoreCase = true) &&
                        part.length > 2 &&
                        part.substring(2).all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' })
                )
        }
    }

    private fun closeQuietly(socket: Socket?) {
        if (socket != null) runCatching { socket.close() }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 10_000
    }
}
