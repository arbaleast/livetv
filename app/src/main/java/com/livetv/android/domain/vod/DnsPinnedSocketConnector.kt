package com.livetv.android.domain.vod

import java.io.Closeable
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * DNS 固定建连结果。
 */
sealed interface VodPinnedConnectResult {
    data class Connected(val connection: VodPinnedTlsConnection) : VodPinnedConnectResult

    data class Rejected(
        val error: VodSiteError,
        val attemptedIpFamily: String = "NONE",
        val dnsV4Count: Int = 0,
        val dnsV6Count: Int = 0,
        val ipTier: String = "FRESH",
        val cooledCount: Int = 0,
    ) : VodPinnedConnectResult
}

/** 已建立并通过主机名校验的 TLS 连接；调用方负责关闭。 */
data class VodPinnedTlsConnection(
    val socket: SSLSocket,
    val connectedAddress: InetAddress,
    val originalHost: String,
    val dnsV4Count: Int = 0,
    val dnsV6Count: Int = 0,
    val ipTier: String = "FRESH",
    val cooledCount: Int = 0,
) : Closeable {
    val resolvedAddress: InetAddress
        get() = connectedAddress

    override fun close() {
        runCatching { socket.close() }
    }
}

/**
 * 进程内纯内存坏节点短期冷却表（不落盘、不输出真实 IP）。
 *
 * 按 `(normalizedHost, port, canonicalIp)` 隔离，避免多租户 CDN 共用 IP 时误伤其他域名。
 */
class VodEndpointCooldownStore(
    private val ttlMs: Long = DEFAULT_COOLDOWN_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class CooldownKey(
        val normalizedHost: String,
        val port: Int,
        val canonicalIp: String,
    )

    private val entries = LinkedHashMap<CooldownKey, Long>()

    fun isCooled(normalizedHost: String, port: Int, canonicalIp: String): Boolean {
        if (normalizedHost.isBlank() || canonicalIp.isBlank()) return false
        val key = CooldownKey(normalizedHost, port, canonicalIp)
        synchronized(entries) {
            val expiresAt = entries[key] ?: return false
            if (clockMs() >= expiresAt) {
                entries.remove(key)
                return false
            }
            return true
        }
    }

    fun markBad(normalizedHost: String, port: Int, canonicalIp: String) {
        if (normalizedHost.isBlank() || canonicalIp.isBlank()) return
        val now = clockMs()
        val key = CooldownKey(normalizedHost, port, canonicalIp)
        synchronized(entries) {
            entries.remove(key)
            entries[key] = now + ttlMs
            if (entries.size > maxEntries) {
                val it = entries.entries.iterator()
                while (it.hasNext() && entries.size > maxEntries) {
                    val entry = it.next()
                    if (now >= entry.value) it.remove()
                }
                val oldest = entries.entries.iterator()
                while (oldest.hasNext() && entries.size > maxEntries) {
                    oldest.next()
                    oldest.remove()
                }
            }
        }
    }

    fun markGood(normalizedHost: String, port: Int, canonicalIp: String) {
        if (normalizedHost.isBlank() || canonicalIp.isBlank()) return
        val key = CooldownKey(normalizedHost, port, canonicalIp)
        synchronized(entries) {
            entries.remove(key)
        }
    }

    companion object {
        const val DEFAULT_COOLDOWN_TTL_MS: Long = 90_000L
        const val DEFAULT_MAX_ENTRIES: Int = 256
        val DEFAULT: VodEndpointCooldownStore = VodEndpointCooldownStore()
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
    private val cooldownStore: VodEndpointCooldownStore = VodEndpointCooldownStore(),
    private val nanoTimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val dnsExecutor: ExecutorService = DEFAULT_DNS_EXECUTOR,
) {
    private val dnsLookups = HashMap<String, InFlightDnsLookup>()

    init {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
    }

    fun markNodeGood(normalizedHost: String, port: Int, address: InetAddress) {
        cooldownStore.markGood(normalizedHost, port, address.hostAddress.orEmpty())
    }

    fun markNodeBad(normalizedHost: String, port: Int, address: InetAddress) {
        cooldownStore.markBad(normalizedHost, port, address.hostAddress.orEmpty())
    }

    fun connect(host: String, port: Int): VodPinnedConnectResult = connect(host, port, timeoutMs, 0)

    fun connect(host: String, port: Int, timeoutMs: Int): VodPinnedConnectResult =
        connect(host, port, timeoutMs, 0)

    fun connect(
        host: String,
        port: Int,
        timeoutMs: Int,
        rotateOffset: Int,
    ): VodPinnedConnectResult {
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
        val cancelScope = VodControlCancellation.current()
        if (cancelScope?.isCancelled == true) {
            return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
        }
        val deadlineMs = nanoTimeMs() + timeoutMs.toLong()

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
                when (val resolution = resolveAddresses(normalizedHost, deadlineMs, cancelScope)) {
                    is DnsResolution.Resolved -> resolution.addresses
                    DnsResolution.Cancelled ->
                        return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
                    DnsResolution.TimedOut -> return VodPinnedConnectResult.Rejected(
                        VodSiteError.Timeout(
                            stage = VodRequestStage.CATALOG,
                            reason = VodSiteError.Timeout.REASON_DNS,
                        ),
                    )
                    DnsResolution.Busy -> return VodPinnedConnectResult.Rejected(
                        VodSiteError.Timeout(
                            stage = VodRequestStage.CATALOG,
                            reason = VodSiteError.Timeout.REASON_DNS,
                        ),
                    )
                    DnsResolution.Failed ->
                        return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
                }
            } catch (_: Exception) {
                return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
            }
        }

        if (addresses.isEmpty()) {
            return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
        }
        val dnsV4Count = addresses.count { it is Inet4Address }
        val dnsV6Count = addresses.count { it is Inet6Address }
        if (addresses.any { !addressSafetyCheck(it) }) {
            return VodPinnedConnectResult.Rejected(
                error = VodSiteError.TlsOrSafetyReject("resolved address rejected by safety policy"),
                dnsV4Count = dnsV4Count,
                dnsV6Count = dnsV6Count,
            )
        }

        // 仅在全量安全校验通过后按四桶保序排列：健康 V4 → 冷却中 V4 → 健康 V6 → 冷却中 V6；
        // 冷却只表示近期出现过瞬态失败而非不可用，双栈环境优先使用可用 V4，
        // 纯 IPv6 环境仍按健康 V6 → 冷却中 V6 兜底。重试时可按 rotateOffset 轮转候选起点。
        val cooledFlags = addresses.map { addr ->
            cooldownStore.isCooled(normalizedHost, port, addr.hostAddress.orEmpty())
        }
        val cooledCount = cooledFlags.count { it }
        val freshV4 = mutableListOf<Pair<InetAddress, Boolean>>()
        val freshV6 = mutableListOf<Pair<InetAddress, Boolean>>()
        val cooledV4 = mutableListOf<Pair<InetAddress, Boolean>>()
        val cooledV6 = mutableListOf<Pair<InetAddress, Boolean>>()
        addresses.forEachIndexed { idx, addr ->
            val isCooled = cooledFlags[idx]
            val isV4 = addr is Inet4Address
            when {
                !isCooled && isV4 -> freshV4 += addr to false
                !isCooled && !isV4 -> freshV6 += addr to false
                isCooled && isV4 -> cooledV4 += addr to true
                else -> cooledV6 += addr to true
            }
        }
        val bucketed = freshV4 + cooledV4 + freshV6 + cooledV6
        val candidateAddresses = if (rotateOffset > 0 && bucketed.size > 1) {
            val shift = rotateOffset % bucketed.size
            bucketed.drop(shift) + bucketed.take(shift)
        } else {
            bucketed
        }

        var lastError: VodSiteError = VodSiteError.NetworkUnavailable
        var lastAttemptedIpFamily = "NONE"
        var lastIpTier = "FRESH"

        for ((index, entry) in candidateAddresses.withIndex()) {
            val (address, wasCooled) = entry
            val remainingCandidates = candidateAddresses.size - index
            val remainingMs = deadlineMs - nanoTimeMs()
            if (remainingMs <= 0L) {
                if (lastAttemptedIpFamily == "NONE") {
                    lastError = VodSiteError.Timeout(
                        stage = VodRequestStage.CATALOG,
                        reason = VodSiteError.Timeout.REASON_TOTAL,
                    )
                }
                break
            }
            val perAttemptTimeoutMs = if (candidateAddresses.size == 1) {
                minOf(remainingMs, timeoutMs.toLong()).coerceAtLeast(1L).toInt()
            } else {
                val shareMs = (remainingMs / remainingCandidates).coerceAtLeast(1L)
                minOf(shareMs, MULTI_ADDRESS_PER_ATTEMPT_CAP_MS).toInt()
            }
            val attemptDeadlineMs = nanoTimeMs() + perAttemptTimeoutMs

            lastAttemptedIpFamily = ipFamilyOf(address)
            lastIpTier = if (wasCooled) "COOLED" else "FRESH"
            val canonicalIp = address.hostAddress.orEmpty()
            if (cancelScope?.isCancelled == true) return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
            var connectedSocket: java.net.Socket? = null
            // 每个 IP 尝试的 socket/TLS 关闭钩子必须在本次循环结束时成对注销，
            // 避免长生命周期 token 的 CopyOnWriteArrayList 长期滞留已关闭连接引用。
            val closeHandlers = ArrayList<() -> Unit>(3)
            try {
                val rawCloseHandler: () -> Unit = { connectedSocket?.let { closeQuietly(it) } }
                closeHandlers += rawCloseHandler
                cancelScope?.token?.registerClose(rawCloseHandler)
                val connected = try {
                    rawSocketFactory(address, port, perAttemptTimeoutMs)
                } catch (_: SocketTimeoutException) {
                    if (cancelScope?.isCancelled == true) {
                        return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
                    }
                    cooldownStore.markBad(normalizedHost, port, canonicalIp)
                    lastError = VodSiteError.Timeout(
                        stage = VodRequestStage.CATALOG,
                        reason = VodSiteError.Timeout.REASON_CONNECT,
                    )
                    continue
                } catch (_: Exception) {
                    if (cancelScope?.isCancelled == true) {
                        return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
                    }
                    cooldownStore.markBad(normalizedHost, port, canonicalIp)
                    lastError = VodSiteError.NetworkUnavailable
                    continue
                }
                connectedSocket = connected
                if (cancelScope?.isCancelled == true) {
                    closeQuietly(connected)
                    return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
                }

                val tlsCloseHandler: () -> Unit = { closeQuietly(connected) }
                closeHandlers += tlsCloseHandler
                cancelScope?.token?.registerClose(tlsCloseHandler)
                val ssl = try {
                    tlsWrapper(connected, normalizedHost, port)
                } catch (_: Exception) {
                    closeQuietly(connected)
                    if (cancelScope?.isCancelled == true) {
                        return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
                    }
                    cooldownStore.markBad(normalizedHost, port, canonicalIp)
                    lastError = VodSiteError.TlsOrSafetyReject("tls socket creation failed")
                    continue
                }

                try {
                    val tlsDeadlineMs = minOf(deadlineMs, attemptDeadlineMs)
                    val tlsTimeoutMs = (tlsDeadlineMs - nanoTimeMs()).coerceAtLeast(1L).toInt()
                    ssl.soTimeout = tlsTimeoutMs
                    val sslCloseHandler: () -> Unit = { closeQuietly(ssl) }
                    closeHandlers += sslCloseHandler
                    cancelScope?.token?.registerClose(sslCloseHandler)
                    val params = ssl.sslParameters
                    params.endpointIdentificationAlgorithm = "HTTPS"
                    ssl.sslParameters = params
                    ssl.startHandshake()
                } catch (_: SocketTimeoutException) {
                    closeQuietly(ssl)
                    closeQuietly(connected)
                    if (cancelScope?.isCancelled == true) {
                        return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
                    }
                    cooldownStore.markBad(normalizedHost, port, canonicalIp)
                    lastError = VodSiteError.Timeout(
                        stage = VodRequestStage.CATALOG,
                        reason = VodSiteError.Timeout.REASON_TLS_HANDSHAKE,
                    )
                    continue
                } catch (_: Exception) {
                    closeQuietly(ssl)
                    closeQuietly(connected)
                    if (cancelScope?.isCancelled == true) {
                        return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
                    }
                    cooldownStore.markBad(normalizedHost, port, canonicalIp)
                    lastError = VodSiteError.TlsOrSafetyReject("tls handshake failed")
                    continue
                }

                val verified = try {
                    hostnameVerifier.verify(normalizedHost, ssl.session)
                } catch (_: Exception) {
                    false
                }
                if (!verified) {
                    closeQuietly(ssl)
                    closeQuietly(connected)
                    return VodPinnedConnectResult.Rejected(
                        error = VodSiteError.TlsOrSafetyReject("hostname verification failed"),
                        attemptedIpFamily = lastAttemptedIpFamily,
                        dnsV4Count = dnsV4Count,
                        dnsV6Count = dnsV6Count,
                        ipTier = lastIpTier,
                        cooledCount = cooledCount,
                    )
                }
                if (cancelScope?.isCancelled == true) {
                    closeQuietly(ssl)
                    closeQuietly(connected)
                    return VodPinnedConnectResult.Rejected(VodSiteError.NetworkUnavailable)
                }

                return VodPinnedConnectResult.Connected(
                    VodPinnedTlsConnection(
                        socket = ssl,
                        connectedAddress = address,
                        originalHost = normalizedHost,
                        dnsV4Count = dnsV4Count,
                        dnsV6Count = dnsV6Count,
                        ipTier = lastIpTier,
                        cooledCount = cooledCount,
                    ),
                )
            } finally {
                val token = cancelScope?.token
                closeHandlers.forEach { token?.unregisterClose(it) }
            }
        }

        return VodPinnedConnectResult.Rejected(
            error = lastError,
            attemptedIpFamily = lastAttemptedIpFamily,
            dnsV4Count = dnsV4Count,
            dnsV6Count = dnsV6Count,
            ipTier = lastIpTier,
            cooledCount = cooledCount,
        )
    }

    private fun ipFamilyOf(address: InetAddress): String = when (address) {
        is Inet4Address -> "V4"
        is Inet6Address -> "V6"
        else -> "NONE"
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

    private fun resolveAddresses(
        host: String,
        deadlineMs: Long,
        cancelScope: VodControlCancellation.Scope?,
    ): DnsResolution {
        if (cancelScope?.isCancelled == true) return DnsResolution.Cancelled
        if (deadlineMs <= nanoTimeMs()) return DnsResolution.TimedOut
        val lookup = acquireDnsLookup(host, deadlineMs) ?: return DnsResolution.Busy
        val waitThread = Thread.currentThread()
        val cancelWait: () -> Unit = { waitThread.interrupt() }
        cancelScope?.token?.registerClose(cancelWait)
        try {
            if (cancelScope?.isCancelled == true) return DnsResolution.Cancelled
            val remainingMs = deadlineMs - nanoTimeMs()
            if (remainingMs <= 0L) return DnsResolution.TimedOut
            return try {
                val addresses = lookup.task.get(remainingMs, TimeUnit.MILLISECONDS)
                if (cancelScope?.isCancelled == true) {
                    DnsResolution.Cancelled
                } else {
                    DnsResolution.Resolved(addresses)
                }
            } catch (_: TimeoutException) {
                if (cancelScope?.isCancelled == true) {
                    DnsResolution.Cancelled
                } else {
                    DnsResolution.TimedOut
                }
            } catch (_: CancellationException) {
                DnsResolution.Cancelled
            } catch (error: ExecutionException) {
                if (cancelScope?.isCancelled == true) {
                    DnsResolution.Cancelled
                } else {
                    when (error.cause) {
                        is TimeoutException -> DnsResolution.TimedOut
                        is CancellationException -> DnsResolution.Cancelled
                        else -> DnsResolution.Failed
                    }
                }
            } catch (_: InterruptedException) {
                if (cancelScope?.isCancelled != true) {
                    Thread.currentThread().interrupt()
                }
                DnsResolution.Cancelled
            }
        } finally {
            cancelScope?.token?.unregisterClose(cancelWait)
            releaseDnsLookup(lookup)
            // 取消回调可能在本线程进入 get 之前就触发 interrupt；返回前清掉自设中断位，
            // 避免把取消信号泄漏给上层调用线程。
            if (cancelScope?.isCancelled == true) {
                Thread.interrupted()
            }
        }
    }

    private fun acquireDnsLookup(host: String, deadlineMs: Long): InFlightDnsLookup? {
        synchronized(dnsLookups) {
            val existing = dnsLookups[host]
            if (existing != null && !existing.task.isDone && !existing.cancelled.get()) {
                existing.addWaiter(deadlineMs)
                return existing
            }
            val created = InFlightDnsLookup(host, deadlineMs, nanoTimeMs, resolver)
            created.addWaiter(deadlineMs)
            try {
                dnsExecutor.execute(created.task)
            } catch (_: RejectedExecutionException) {
                created.cancelled.set(true)
                created.removeWaiter()
                return null
            }
            dnsLookups[host] = created
            return created
        }
    }

    private fun releaseDnsLookup(lookup: InFlightDnsLookup) {
        // 等待者计数、取消标记与 map 移除必须与 acquireDnsLookup 在同一把锁内完成：
        // 否则“最后一个等待者刚递减到 0、尚未标 cancelled”的窗口里新等待者可加入同一查询，
        // 随后又被旧等待者取消底层 DNS，造成无辜调用方被连坐。
        synchronized(dnsLookups) {
            if (lookup.removeWaiter() > 0) return
            lookup.cancelled.set(true)
            if (dnsLookups[lookup.host] === lookup) {
                dnsLookups.remove(lookup.host)
            }
        }
        lookup.task.cancel(true)
    }

    /**
     * 同一主机的在途解析单飞：多个等待方共享一次 native 查询，各自按自己的 deadline 等待，
     * 单个等待方取消只中断自己，最后一个等待方离开时才取消底层查询。
     */
    private class InFlightDnsLookup(
        val host: String,
        initialDeadlineMs: Long,
        private val nanoTimeMs: () -> Long,
        private val resolver: (String) -> List<InetAddress>,
    ) {
        val waiters = AtomicInteger(0)
        val cancelled = AtomicBoolean(false)
        val deadlineMs = AtomicLong(initialDeadlineMs)
        val task: FutureTask<List<InetAddress>> = FutureTask(Callable {
            if (cancelled.get() || waiters.get() <= 0) {
                throw CancellationException("dns lookup abandoned")
            }
            if (nanoTimeMs() >= deadlineMs.get()) {
                throw TimeoutException("dns lookup deadline exceeded before resolver start")
            }
            resolver(host)
        })

        fun addWaiter(deadline: Long) {
            while (true) {
                val current = deadlineMs.get()
                if (deadline <= current || deadlineMs.compareAndSet(current, deadline)) break
            }
            waiters.incrementAndGet()
        }

        fun removeWaiter(): Int = waiters.decrementAndGet()
    }

    private sealed interface DnsResolution {
        data class Resolved(val addresses: List<InetAddress>) : DnsResolution
        data object Cancelled : DnsResolution
        data object TimedOut : DnsResolution
        data object Busy : DnsResolution
        data object Failed : DnsResolution
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 3_800
        const val MULTI_ADDRESS_PER_ATTEMPT_CAP_MS = 4_500L
        // 有界队列满之前线程池不会扩到 max，因此 core 必须直接覆盖六站 + lxyy 四源并发。
        private const val DEFAULT_DNS_CORE_THREADS = 16
        private const val DEFAULT_DNS_MAX_THREADS = 16
        private const val DEFAULT_DNS_QUEUE_CAPACITY = 64
        private val dnsThreadCounter = AtomicInteger(0)
        private val DEFAULT_DNS_EXECUTOR: ExecutorService = ThreadPoolExecutor(
            DEFAULT_DNS_CORE_THREADS,
            DEFAULT_DNS_MAX_THREADS,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(DEFAULT_DNS_QUEUE_CAPACITY),
            { runnable ->
                Thread(runnable, "vod-dns-resolver-${dnsThreadCounter.incrementAndGet()}").apply {
                    isDaemon = true
                }
            },
            ThreadPoolExecutor.AbortPolicy(),
        )
    }
}
