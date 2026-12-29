package com.livetv.android.data.vod

import com.livetv.android.domain.vod.DnsPinnedSocketConnector
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodPinnedConnectResult
import com.livetv.android.domain.vod.VodRequestHeaderPolicy
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodTraceStage
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.InflaterInputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/** 一次受控 HTTP/1.1 请求的结果；正文仅用于数据层解析，不直接透传到 UI。 */
sealed interface ControlHttpResult {
    data class Success(val response: ControlHttpResponse) : ControlHttpResult
    data class Failure(val error: VodSiteError) : ControlHttpResult
}

/** 成功响应的有限快照；`headers` 保留原始大小写，读取时按大小写不敏感匹配。 */
data class ControlHttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: String,
    val finalUrl: String,
    val redirectCount: Int,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/** 供测试注入的内存连接；生产的默认实现由 DnsPinnedSocketConnector 建立。 */
class PinnedControlConnection(
    val input: InputStream,
    val output: OutputStream,
    val close: () -> Unit = {},
    val setReadTimeout: (Int) -> Unit = {},
    val ipFamily: String = "NONE",
    val dnsV4Count: Int = 0,
    val dnsV6Count: Int = 0,
    val ipTier: String = "FRESH",
    val cooledCount: Int = 0,
    val onResponseSuccess: () -> Unit = {},
    val onResponseTransientFailure: () -> Unit = {},
)

sealed interface PinnedControlConnectResult {
    data class Opened(val connection: PinnedControlConnection) : PinnedControlConnectResult
    data class Rejected(
        val error: VodSiteError,
        val attemptedIpFamily: String = "NONE",
        val dnsV4Count: Int = 0,
        val dnsV6Count: Int = 0,
        val ipTier: String = "FRESH",
        val cooledCount: Int = 0,
    ) : PinnedControlConnectResult
}

/** 每请求/每重定向跳调用一次；调用方必须保证每次只建立一个新的 pinned 连接。 */
fun interface PinnedControlConnectionOpener {
    fun open(host: String, port: Int, timeoutMs: Int): PinnedControlConnectResult
}

/**
 * 控制面 HTTP/1.1 客户端（A1-2）。
 *
 * 只负责 CATALOG/DETAIL/RESOLVE/PLAYBACK_PAGE 这四类有限控制请求，不替代媒体分片数据源。
 * 每跳重新走 [DnsPinnedSocketConnector]，固定 HTTP/1.1、`Connection: close` 与
 * `Accept-Encoding: gzip`；不发送 Range，不自动跟随跨主机站点头，响应编码未知时
 * fail-closed。响应体按上限边读边校验，gzip 解压同样受限，绝不先全量缓冲再判断。
 */
class PinnedHttp1ControlClient(
    private val opener: PinnedControlConnectionOpener,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
    private val maxTransientRetries: Int = 0,
    private val attemptOpener: ((String, Int, Int, Int) -> PinnedControlConnectResult)? = null,
) : VodControlHttpFetcher {
    init {
        require(maxRedirects >= 0) { "maxRedirects must not be negative" }
        require(maxTransientRetries >= 0) { "maxTransientRetries must not be negative" }
    }

    /** 生产默认构造：启用幂等 GET 单次瞬态重试（受总超时预算约束），共享进程内坏节点冷却表。 */
    constructor() : this(
        opener = PinnedControlConnectionOpener { host, port, timeoutMs ->
            openWithConnector(
                connector = DnsPinnedSocketConnector(
                    cooldownStore = com.livetv.android.domain.vod.VodEndpointCooldownStore.DEFAULT,
                ),
                host = host,
                port = port,
                timeoutMs = timeoutMs,
                rotateOffset = 0,
            )
        },
        maxTransientRetries = DEFAULT_MAX_TRANSIENT_RETRIES,
        attemptOpener = { host, port, timeoutMs, attempt ->
            openWithConnector(
                connector = DnsPinnedSocketConnector(
                    cooldownStore = com.livetv.android.domain.vod.VodEndpointCooldownStore.DEFAULT,
                ),
                host = host,
                port = port,
                timeoutMs = timeoutMs,
                rotateOffset = (attempt - 1).coerceAtLeast(0),
            )
        },
    )

    /** 仅用于测试/特殊调用方复用已有 connector；每次 open 仍会重新解析与建连。 */
    constructor(
        connector: DnsPinnedSocketConnector,
        maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
        maxTransientRetries: Int = 0,
    ) : this(
        opener = PinnedControlConnectionOpener { host, port, timeoutMs ->
            openWithConnector(connector, host, port, timeoutMs, rotateOffset = 0)
        },
        maxRedirects = maxRedirects,
        maxTransientRetries = maxTransientRetries,
        attemptOpener = { host, port, timeoutMs, attempt ->
            openWithConnector(
                connector = connector,
                host = host,
                port = port,
                timeoutMs = timeoutMs,
                rotateOffset = (attempt - 1).coerceAtLeast(0),
            )
        },
    )

    override fun get(
        url: String,
        policy: VodRequestPolicy,
        endpoint: VodSiteEndpointConfig,
    ): ControlHttpResult = execute(url, policy.copy(method = VodHttpMethod.GET), endpoint)

    override fun post(
        url: String,
        policy: VodRequestPolicy,
        endpoint: VodSiteEndpointConfig,
        body: String,
        contentType: String,
    ): ControlHttpResult = execute(
        url = url,
        policy = policy.copy(method = VodHttpMethod.POST),
        endpoint = endpoint,
        body = body,
        contentType = contentType,
    )

    override fun execute(
        url: String,
        policy: VodRequestPolicy,
        endpoint: VodSiteEndpointConfig,
        body: String?,
        contentType: String?,
    ): ControlHttpResult {
        val startedMs = clockMs()
        val cancelScope = VodControlCancellation.current()
        if (cancelScope?.isCancelled == true) {
            return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
        }
        val totalBudgetMs = minOf(policy.timeoutMs * 3L / 2L, MAX_RETRY_TOTAL_BUDGET_MS)
        var attempt = 1
        var lastIpFamily = "NONE"
        var lastDnsV4 = 0
        var lastDnsV6 = 0
        var lastIpTier = "FRESH"
        var lastCooledCount = 0
        var attemptStartMs = startedMs
        var result = executeInternal(
            url = url,
            policy = policy,
            endpoint = endpoint,
            body = body,
            contentType = contentType,
            attempt = attempt,
            onConnectMeta = { ipFamily, v4, v6, tier, cooled ->
                lastIpFamily = ipFamily
                lastDnsV4 = v4
                lastDnsV6 = v6
                lastIpTier = tier
                lastCooledCount = cooled
            },
            cancelScope = cancelScope,
        )
        val firstCancelled = result is ControlHttpResult.Failure &&
            (cancelScope?.isCancelled == true || Thread.currentThread().isInterrupted)
        emitNetDiag(
            initialUrl = url,
            stage = policy.stage,
            result = result,
            ipFamily = lastIpFamily,
            dnsV4 = lastDnsV4,
            dnsV6 = lastDnsV6,
            ipTier = lastIpTier,
            cooledCount = lastCooledCount,
            attempt = attempt,
            durationMs = (clockMs() - attemptStartMs).coerceAtLeast(0L),
            sessionId = cancelScope?.trace?.sessionId,
            generation = cancelScope?.trace?.generation,
            siteKey = policy.siteKey,
            cancelled = firstCancelled,
        )

        if (Thread.currentThread().isInterrupted) {
            return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
        }
        if (cancelScope?.isCancelled == true) {
            return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
        }
        if (maxTransientRetries > 0 && policy.method == VodHttpMethod.GET &&
            shouldRetryTransient(result) && !Thread.currentThread().isInterrupted
        ) {
            val elapsedMs = (clockMs() - startedMs).coerceAtLeast(0L)
            val remainingBudgetMs = totalBudgetMs - elapsedMs
            if (remainingBudgetMs >= MIN_RETRY_BUDGET_MS && cancelScope?.isCancelled != true) {
                attempt = 2
                lastIpFamily = "NONE"
                lastDnsV4 = 0
                lastDnsV6 = 0
                lastIpTier = "FRESH"
                lastCooledCount = 0
                attemptStartMs = clockMs()
                val retryPolicy = policy.copy(
                    timeoutMs = minOf(policy.timeoutMs.toLong(), remainingBudgetMs).toInt(),
                )
                result = executeInternal(
                    url = url,
                    policy = retryPolicy,
                    endpoint = endpoint,
                    body = body,
                    contentType = contentType,
                    attempt = attempt,
                    onConnectMeta = { ipFamily, v4, v6, tier, cooled ->
                        lastIpFamily = ipFamily
                        lastDnsV4 = v4
                        lastDnsV6 = v6
                        lastIpTier = tier
                        lastCooledCount = cooled
                    },
                    cancelScope = cancelScope,
                )
                val retryCancelled = result is ControlHttpResult.Failure &&
                    (cancelScope?.isCancelled == true || Thread.currentThread().isInterrupted)
                emitNetDiag(
                    initialUrl = url,
                    stage = policy.stage,
                    result = result,
                    ipFamily = lastIpFamily,
                    dnsV4 = lastDnsV4,
                    dnsV6 = lastDnsV6,
                    ipTier = lastIpTier,
                    cooledCount = lastCooledCount,
                    attempt = attempt,
                    durationMs = (clockMs() - attemptStartMs).coerceAtLeast(0L),
                    sessionId = cancelScope?.trace?.sessionId,
                    generation = cancelScope?.trace?.generation,
                    siteKey = policy.siteKey,
                    cancelled = retryCancelled,
                )
            }
        }
        return if (Thread.currentThread().isInterrupted) {
            ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
        } else {
            result
        }
    }

    private fun shouldRetryTransient(result: ControlHttpResult): Boolean {
        val failure = result as? ControlHttpResult.Failure ?: return false
        return when (val err = failure.error) {
            is VodSiteError.Timeout -> err.reason != VodSiteError.Timeout.REASON_DNS
            is VodSiteError.NetworkUnavailable -> true
            else -> false
        }
    }

    private fun emitNetDiag(
        initialUrl: String,
        stage: VodRequestStage,
        result: ControlHttpResult,
        ipFamily: String,
        dnsV4: Int,
        dnsV6: Int,
        ipTier: String,
        cooledCount: Int,
        attempt: Int,
        durationMs: Long,
        sessionId: String? = null,
        generation: Int? = null,
        siteKey: String? = null,
        cancelled: Boolean = false,
    ) {
        val origHost = runCatching { URI(initialUrl).host?.lowercase(Locale.US) }.getOrNull().orEmpty()
        val hostClass = classifyHost(origHost)
        val effectiveSiteKey = siteKey
            ?.trim()
            ?.takeIf { it.isNotEmpty() && '\n' !in it && '\r' !in it }
            ?: hostClass
        val httpCode: String
        val errorClass: String
        val redirect: String
        when (result) {
            is ControlHttpResult.Success -> {
                httpCode = result.response.status.toString()
                errorClass = "none"
                val finalHost = runCatching { URI(result.response.finalUrl).host?.lowercase(Locale.US) }
                    .getOrNull().orEmpty()
                redirect = when {
                    result.response.redirectCount == 0 -> "none"
                    finalHost == origHost -> "same"
                    else -> "cross"
                }
            }
            is ControlHttpResult.Failure -> {
                val err = result.error
                httpCode = if (err is VodSiteError.HttpStatus) err.code.toString() else "0"
                errorClass = if (cancelled) {
                    "cancelled"
                } else {
                    when (err) {
                        is VodSiteError.TlsOrSafetyReject -> "TlsOrSafetyReject(${err.reason})"
                        is VodSiteError.Timeout -> "Timeout"
                        is VodSiteError.HttpStatus -> "HttpStatus"
                        is VodSiteError.ContractMismatch -> "ContractMismatch(${err.missingField})"
                        else -> err::class.simpleName ?: "Unknown"
                    }
                }
                redirect = "none"
            }
        }
        val line = "sid=${sessionId ?: "-"} gen=${generation ?: 0} stage=${stage.name} " +
            "siteKey=$effectiveSiteKey hostClass=$hostClass httpCode=$httpCode " +
            "errorClass=$errorClass ipFamily=$ipFamily dnsV4=$dnsV4 dnsV6=$dnsV6 " +
            "ipTier=$ipTier cooledCount=$cooledCount attempt=$attempt durationMs=$durationMs redirect=$redirect"
        runCatching { android.util.Log.i("LTV.NetDiag", line) }
        val traceStage = when (stage) {
            VodRequestStage.CATALOG, VodRequestStage.DETAIL -> VodTraceStage.B
            VodRequestStage.RESOLVE, VodRequestStage.PLAYBACK_PAGE -> VodTraceStage.C
            else -> VodTraceStage.B
        }
        val traceError = when (result) {
            is ControlHttpResult.Success -> "ok"
            is ControlHttpResult.Failure -> if (cancelled) {
                "cancelled"
            } else {
                when (val err = result.error) {
                    is VodSiteError.Timeout -> "timeout"
                    VodSiteError.NetworkUnavailable -> "network"
                    is VodSiteError.HttpStatus -> "http"
                    is VodSiteError.ContractMismatch -> "contract"
                    is VodSiteError.TlsOrSafetyReject -> "blocked"
                    else -> "blocked"
                }
            }
        }
        VodTraceRecorder.recordControl(
            stage = traceStage,
            hostClass = hostClass,
            ipFamily = ipFamily,
            dnsV4 = dnsV4,
            dnsV6 = dnsV6,
            ipTier = ipTier,
            attempt = attempt,
            httpCode = httpCode.toIntOrNull() ?: 0,
            errorClass = traceError,
            durationMs = durationMs,
            redirect = redirect,
            sessionId = sessionId,
            generation = generation,
            siteKey = effectiveSiteKey,
        )
    }

    private fun classifyHost(host: String): String = when {
        host.contains("ikanbot") -> "ikanbot"
        host.contains("ncat22") -> "ncat22"
        host.contains("xingfan") -> "xingfan"
        isHostOrSubdomain(host, "playerla.com") -> "xingfan"
        host.contains("xifanys") -> "xifang"
        host.contains("jisuzhuiju") -> "jisuzhuiju"
        host.contains("lxyy") -> "lxyy"
        host.contains("themoviedb") -> "tmdb_api"
        host.contains("tmdb") -> "tmdb_proxy"
        host.isBlank() -> "unknown"
        else -> "other"
    }

    private fun isHostOrSubdomain(host: String, root: String): Boolean =
        host == root || host.endsWith(".$root")

    private fun executeInternal(
        url: String,
        policy: VodRequestPolicy,
        endpoint: VodSiteEndpointConfig,
        body: String? = null,
        contentType: String? = null,
        attempt: Int = 1,
        onConnectMeta: (String, Int, Int, String, Int) -> Unit = { _, _, _, _, _ -> },
        cancelScope: VodControlCancellation.Scope? = null,
    ): ControlHttpResult {
        require(policy.stage != VodRequestStage.MEDIA && policy.stage != VodRequestStage.POSTER) {
            "PinnedHttp1ControlClient only supports control-plane stages"
        }
        val stage = policy.stage
        val deadline = Deadline(policy.timeoutMs, clockMs)
        var currentUrl = url
        var currentMethod = policy.method
        var currentBody = body
        var currentContentType = contentType
        var redirectCount = 0

        while (true) {
            if (cancelScope?.isCancelled == true) {
                return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
            }
            val uri = try {
                parseHttpsUrl(currentUrl)
            } catch (e: UnsafeUrlException) {
                return ControlHttpResult.Failure(VodSiteError.TlsOrSafetyReject(e.reason))
            }
            val host = uri.host
                ?: return ControlHttpResult.Failure(VodSiteError.TlsOrSafetyReject("host missing"))
            val port = if (uri.port > 0) uri.port else 443

            val connectRemaining = try {
                deadline.remainingMs()
            } catch (_: DeadlineExceededException) {
                return ControlHttpResult.Failure(
                    VodSiteError.Timeout(stage, VodSiteError.Timeout.REASON_TOTAL),
                )
            }
            val openResult = try {
                val bareHost = host.removePrefix("[").removeSuffix("]")
                val timeoutArg = connectRemaining.coerceAtMost(MAX_CONNECT_HANDSHAKE_TIMEOUT_MS).toInt()
                attemptOpener?.invoke(bareHost, port, timeoutArg, attempt)
                    ?: opener.open(bareHost, port, timeoutArg)
            } catch (_: SocketTimeoutException) {
                return ControlHttpResult.Failure(
                    VodSiteError.Timeout(stage, VodSiteError.Timeout.REASON_CONNECT),
                )
            } catch (e: InterruptedIOException) {
                if (e !is SocketTimeoutException) Thread.currentThread().interrupt()
                return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
            } catch (_: IOException) {
                return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
            } catch (_: Exception) {
                return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
            }
            if (cancelScope?.isCancelled == true) {
                when (openResult) {
                    is PinnedControlConnectResult.Rejected -> Unit
                    is PinnedControlConnectResult.Opened -> openResult.connection.close()
                }
                return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
            }

            val connection = when (openResult) {
                is PinnedControlConnectResult.Rejected -> {
                    onConnectMeta(
                        openResult.attemptedIpFamily,
                        openResult.dnsV4Count,
                        openResult.dnsV6Count,
                        openResult.ipTier,
                        openResult.cooledCount,
                    )
                    return ControlHttpResult.Failure(mapConnectError(openResult.error, stage, deadline))
                }
                is PinnedControlConnectResult.Opened -> {
                    onConnectMeta(
                        openResult.connection.ipFamily,
                        openResult.connection.dnsV4Count,
                        openResult.connection.dnsV6Count,
                        openResult.connection.ipTier,
                        openResult.connection.cooledCount,
                    )
                    openResult.connection
                }
            }

            try {
                cancelScope?.token?.registerClose { connection.close() }
                val requestBytes = buildRequest(
                    uri = uri,
                    method = currentMethod,
                    policy = policy,
                    endpoint = endpoint,
                    body = currentBody,
                    contentType = currentContentType,
                )
                connection.output.write(requestBytes)
                connection.output.flush()
                deadline.throwIfExpired()

                val buffered = BufferedInputStream(
                    DeadlineInputStream(connection.input, connection, deadline),
                    8 * 1024,
                )
                val head = readResponseHead(buffered)
                val redirect = isRedirectStatus(head.status) && policy.followRedirects

                if (redirect) {
                    val location = head.last("location")
                        ?: throw ControlFramingException("location")
                    val nextUri = try {
                        URI(currentUrl).resolve(location)
                    } catch (_: Exception) {
                        throw ControlFramingException("location")
                    }
                    if (!nextUri.scheme.equals("https", ignoreCase = true)) {
                        return ControlHttpResult.Failure(VodSiteError.TlsOrSafetyReject("redirect downgrade"))
                    }
                    if (!VodUrlSafetyPolicy.isAllowed(nextUri.toString())) {
                        return ControlHttpResult.Failure(VodSiteError.TlsOrSafetyReject("redirect target rejected"))
                    }
                    if (!isAllowedRedirectHost(policy, nextUri.host)) {
                        return ControlHttpResult.Failure(VodSiteError.TlsOrSafetyReject("redirect host rejected"))
                    }
                    if (redirectCount >= maxRedirects) {
                        throw ControlFramingException("maxRedirects")
                    }
                    redirectCount += 1
                    if (head.status == 303 || ((head.status == 301 || head.status == 302) && currentMethod == VodHttpMethod.POST)) {
                        currentMethod = VodHttpMethod.GET
                        currentBody = null
                        currentContentType = null
                    }
                    currentUrl = nextUri.toString()
                    continue
                }

                if (head.status !in 200..299) {
                    return ControlHttpResult.Failure(VodSiteError.HttpStatus(head.status, stage))
                }

                val bytes = readResponseBody(head, buffered, policy.maxResponseBytes)
                connection.onResponseSuccess()
                return ControlHttpResult.Success(
                    ControlHttpResponse(
                        status = head.status,
                        headers = head.toMap(),
                        body = String(bytes, parseResponseCharset(head)),
                        finalUrl = currentUrl,
                        redirectCount = redirectCount,
                    ),
                )
            } catch (e: DeadlineExceededException) {
                connection.onResponseTransientFailure()
                return ControlHttpResult.Failure(
                    VodSiteError.Timeout(stage, VodSiteError.Timeout.REASON_TOTAL),
                )
            } catch (e: ResponseLimitExceededException) {
                return ControlHttpResult.Failure(VodSiteError.ContractMismatch(stage, "maxResponseBytes"))
            } catch (e: ControlFramingException) {
                return ControlHttpResult.Failure(VodSiteError.ContractMismatch(stage, e.field))
            } catch (_: SocketTimeoutException) {
                connection.onResponseTransientFailure()
                return ControlHttpResult.Failure(
                    VodSiteError.Timeout(stage, VodSiteError.Timeout.REASON_READ),
                )
            } catch (_: InterruptedIOException) {
                return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
            } catch (_: IOException) {
                return ControlHttpResult.Failure(VodSiteError.NetworkUnavailable)
            } finally {
                connection.close()
            }
        }
    }

    private fun mapConnectError(
        error: VodSiteError,
        stage: VodRequestStage,
        deadline: Deadline,
    ): VodSiteError = when (error) {
        is VodSiteError.Timeout -> VodSiteError.Timeout(stage, error.reason)
        VodSiteError.NetworkUnavailable -> {
            if (deadline.isExpired()) {
                VodSiteError.Timeout(stage, VodSiteError.Timeout.REASON_TOTAL)
            } else {
                VodSiteError.NetworkUnavailable
            }
        }
        else -> error
    }

    private fun parseHttpsUrl(rawUrl: String): URI {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) throw UnsafeUrlException("url blank")
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw UnsafeUrlException("url malformed")
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw UnsafeUrlException("https required")
        }
        if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) {
            throw UnsafeUrlException("userinfo rejected")
        }
        if (uri.host.isNullOrBlank()) throw UnsafeUrlException("host missing")
        if (!VodUrlSafetyPolicy.isAllowed(trimmed)) {
            throw UnsafeUrlException("url rejected by safety policy")
        }
        return uri
    }

    private fun buildRequest(
        uri: URI,
        method: VodHttpMethod,
        policy: VodRequestPolicy,
        endpoint: VodSiteEndpointConfig,
        body: String?,
        contentType: String?,
    ): ByteArray {
        val target = requestTarget(uri)
        val host = uri.host ?: throw ControlFramingException("host")
        val port = if (uri.port > 0) uri.port else 443
        val hostValue = if (port == 443) bracketHost(host) else "${bracketHost(host)}:$port"

        val managed = setOf(
            "host",
            "connection",
            "accept-encoding",
            "range",
            "content-length",
            "transfer-encoding",
            "proxy-connection",
            "keep-alive",
            "te",
            "upgrade",
            "trailer",
        )
        val siteHeaders = VodRequestHeaderPolicy.headersFor(policy, endpoint, uri.toString())
        val requestHeaders = LinkedHashMap<String, String>()
        for ((name, value) in siteHeaders) {
            validateHeader(name, value)
            val lower = name.lowercase(Locale.US)
            if (lower in managed) continue
            if (lower == "content-type" && method == VodHttpMethod.POST) continue
            requestHeaders[name] = value
        }

        val bodyBytes = if (method == VodHttpMethod.POST) {
            (body ?: "").toByteArray(StandardCharsets.UTF_8)
        } else {
            null
        }
        val resolvedContentType = if (method == VodHttpMethod.POST) {
            (contentType?.takeIf { it.isNotBlank() } ?: "application/json; charset=utf-8")
                .also { validateHeader("content-type", it) }
        } else {
            null
        }

        val header = StringBuilder()
        header.append(method.name).append(' ').append(target).append(" HTTP/1.1\r\n")
        header.append("Host: ").append(hostValue).append("\r\n")
        for ((name, value) in requestHeaders) {
            header.append(name).append(": ").append(value).append("\r\n")
        }
        header.append("Accept-Encoding: gzip\r\n")
        header.append("Connection: close\r\n")
        if (method == VodHttpMethod.POST) {
            header.append("Content-Type: ").append(resolvedContentType).append("\r\n")
            header.append("Content-Length: ").append(bodyBytes!!.size).append("\r\n")
        }
        header.append("\r\n")
        val headerBytes = header.toString().toByteArray(StandardCharsets.UTF_8)
        if (bodyBytes == null || bodyBytes.isEmpty()) return headerBytes
        return ByteArray(headerBytes.size + bodyBytes.size).also { out ->
            System.arraycopy(headerBytes, 0, out, 0, headerBytes.size)
            System.arraycopy(bodyBytes, 0, out, headerBytes.size, bodyBytes.size)
        }
    }

    private fun isAllowedRedirectHost(policy: VodRequestPolicy, host: String?): Boolean {
        if (policy.allowedRedirectHosts.isEmpty()) return true
        val normalized = normalizeHost(host)
        if (normalized.isEmpty()) return false
        return policy.allowedRedirectHosts.any { normalizeHost(it) == normalized }
    }

    private fun normalizeHost(raw: String?): String =
        raw.orEmpty().trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.US)

    private fun parseResponseCharset(head: ResponseHead): Charset {
        val charsetName = head.last("content-type")
            ?.split(';')
            ?.drop(1)
            ?.map { it.trim() }
            ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.trim()
            ?.trim('"', '\'')
            ?.takeIf { it.isNotEmpty() }
            ?: return StandardCharsets.UTF_8
        return when (charsetName.lowercase(Locale.US)) {
            "utf-8", "utf8" -> StandardCharsets.UTF_8
            "gbk" -> Charset.forName("GBK")
            "gb2312" -> Charset.forName("GB2312")
            "gb18030" -> Charset.forName("GB18030")
            "iso-8859-1", "latin1", "latin-1" -> StandardCharsets.ISO_8859_1
            else -> StandardCharsets.UTF_8
        }
    }

    private fun requestTarget(uri: URI): String {
        val ascii = try {
            URI(uri.toASCIIString())
        } catch (_: Exception) {
            throw ControlFramingException("url")
        }
        val path = ascii.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
        val query = ascii.rawQuery
        return if (query == null) path else "$path?$query"
    }

    private fun bracketHost(host: String): String =
        if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

    private fun validateHeader(name: String, value: String) {
        if (!HEADER_NAME_REGEX.matches(name)) throw ControlFramingException("header")
        if (value.any { it == '\r' || it == '\n' || it == '\u0000' }) {
            throw ControlFramingException("header")
        }
    }

    private fun readResponseHead(input: InputStream): ResponseHead {
        val statusLine = readLineBounded(input, MAX_LINE_BYTES, "status-line")
            ?: throw ControlFramingException("status-line")
        val match = STATUS_LINE_REGEX.matchEntire(statusLine)
            ?: throw ControlFramingException("status-line")
        val status = match.groupValues[1].toIntOrNull()?.takeIf { it in 100..599 }
            ?: throw ControlFramingException("status-line")

        val headers = ArrayList<Pair<String, String>>()
        var totalBytes = 0
        while (true) {
            val line = readLineBounded(input, MAX_LINE_BYTES, "headers")
                ?: throw ControlFramingException("headers")
            if (line.isEmpty()) break
            totalBytes += line.length + 2
            if (headers.size >= MAX_HEADER_COUNT || totalBytes > MAX_HEADER_TOTAL_BYTES) {
                throw ControlFramingException("headers")
            }
            val colon = line.indexOf(':')
            if (colon <= 0) throw ControlFramingException("headers")
            val name = line.substring(0, colon)
            val value = line.substring(colon + 1).trim()
            if (!HEADER_NAME_REGEX.matches(name)) throw ControlFramingException("headers")
            if (value.any { it == '\r' || it == '\n' || it == '\u0000' || it == '\u007f' }) {
                throw ControlFramingException("headers")
            }
            headers.add(name to value)
        }
        return ResponseHead(status, headers)
    }

    private fun readResponseBody(
        head: ResponseHead,
        input: InputStream,
        maxBytes: Long,
    ): ByteArray {
        val encodings = parseContentEncodings(
            head.values("content-encoding").joinToString(",").ifEmpty { null },
        )
            ?: throw ControlFramingException("content-encoding")
        val transferEncoding = head.values("transfer-encoding")
            .flatMap { it.split(',') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val chunked = transferEncoding.isNotEmpty()
        if (chunked && (transferEncoding.size != 1 || !transferEncoding[0].equals("chunked", ignoreCase = true))) {
            throw ControlFramingException("transfer-encoding")
        }
        val contentLength = parseContentLength(head)
        if (chunked && contentLength != null) throw ControlFramingException("content-length")

        val rawBody: InputStream = when {
            chunked -> ChunkedInputStream(input, maxBytes)
            contentLength != null -> {
                if (contentLength > maxBytes) throw ResponseLimitExceededException()
                ExactLengthInputStream(input, contentLength)
            }
            else -> LimitedInputStream(input, maxBytes)
        }
        val encoding = encodings.firstOrNull { it == "gzip" || it == "deflate" }
        val bodyStream: InputStream = when (encoding) {
            "gzip" -> try {
                GZIPInputStream(rawBody)
            } catch (_: ZipException) {
                throw ControlFramingException("gzip")
            } catch (_: EOFException) {
                throw ControlFramingException("gzip")
            }
            "deflate" -> try {
                InflaterInputStream(rawBody)
            } catch (_: ZipException) {
                throw ControlFramingException("deflate")
            } catch (_: EOFException) {
                throw ControlFramingException("deflate")
            }
            else -> rawBody
        }
        return try {
            readAllBounded(bodyStream, maxBytes)
        } catch (_: ZipException) {
            throw ControlFramingException(encoding ?: "body")
        } catch (_: EOFException) {
            throw ControlFramingException(encoding ?: "body")
        }
    }

    private fun parseContentEncodings(value: String?): Set<String>? {
        val normalized = value?.trim().orEmpty()
        if (normalized.isEmpty()) return emptySet()
        val tokens = normalized.split(',').map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptySet()
        if (tokens.any { it !in SUPPORTED_ENCODINGS }) return null
        val compressed = tokens.filter { it != "identity" }
        if (compressed.size > 1) return null
        if (compressed.distinct().size != compressed.size) return null
        return tokens.toSet()
    }

    private fun parseContentLength(head: ResponseHead): Long? {
        val values = head.values("content-length")
        if (values.isEmpty()) return null
        val parsed = values.map { value ->
            value.trim().toLongOrNull()?.takeIf { it >= 0 } ?: throw ControlFramingException("content-length")
        }
        val distinct = parsed.distinct()
        if (distinct.size != 1) throw ControlFramingException("content-length")
        return distinct.first()
    }

    private fun readAllBounded(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 64L * 1024L).toInt().coerceAtLeast(32))
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) throw ControlFramingException("body")
            total += read
            if (total > maxBytes) throw ResponseLimitExceededException()
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun isRedirectStatus(status: Int): Boolean =
        status == 301 || status == 302 || status == 303 || status == 307 || status == 308

    private class ResponseHead(
        val status: Int,
        private val headers: List<Pair<String, String>>,
    ) {
        fun values(name: String): List<String> =
            headers.asSequence()
                .filter { it.first.equals(name, ignoreCase = true) }
                .map { it.second }
                .toList()

        fun last(name: String): String? = values(name).lastOrNull()

        fun toMap(): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for ((name, value) in headers) {
                val existing = out.keys.firstOrNull { it.equals(name, ignoreCase = true) }
                if (existing == null) out[name] = value else out[existing] = "${out[existing]}, $value"
            }
            return out
        }
    }

    private class Deadline(private val timeoutMs: Int, private val clockMs: () -> Long) {
        private val startedAt = clockMs()

        fun remainingMs(): Long {
            val remaining = timeoutMs.toLong() - (clockMs() - startedAt)
            if (remaining <= 0L) throw DeadlineExceededException()
            return remaining.coerceAtMost(Int.MAX_VALUE.toLong())
        }

        fun isExpired(): Boolean = clockMs() - startedAt >= timeoutMs

        fun throwIfExpired() {
            if (isExpired()) throw DeadlineExceededException()
        }
    }

    private class DeadlineInputStream(
        private val input: InputStream,
        private val connection: PinnedControlConnection,
        private val deadline: Deadline,
    ) : InputStream() {
        override fun read(): Int {
            connection.setReadTimeout(deadline.remainingMs().coerceAtLeast(1L).toInt())
            val value = input.read()
            deadline.throwIfExpired()
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            connection.setReadTimeout(deadline.remainingMs().coerceAtLeast(1L).toInt())
            val read = input.read(b, off, len)
            deadline.throwIfExpired()
            return read
        }

        override fun close() {
            input.close()
        }
    }

    private class ExactLengthInputStream(
        private val input: InputStream,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining == 0L) return -1
            val value = input.read()
            if (value < 0) throw ControlFramingException("body")
            remaining -= 1
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining == 0L) return -1
            val limit = minOf(len.toLong(), remaining).toInt()
            val read = input.read(b, off, limit)
            if (read < 0) throw ControlFramingException("body")
            remaining -= read
            return read
        }
    }

    private class LimitedInputStream(
        private val input: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var count = 0L

        override fun read(): Int {
            if (count >= maxBytes) {
                if (input.read() >= 0) throw ResponseLimitExceededException()
                return -1
            }
            val value = input.read()
            if (value >= 0) count += 1
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val remaining = maxBytes - count
            if (remaining <= 0L) {
                if (input.read() >= 0) throw ResponseLimitExceededException()
                return -1
            }
            val read = input.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (read > 0) count += read
            return read
        }
    }

    private class ChunkedInputStream(
        private val input: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var remainingInChunk = 0L
        private var totalData = 0L
        private var eof = false

        override fun read(): Int {
            val single = ByteArray(1)
            val read = read(single, 0, 1)
            return if (read < 0) -1 else single[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (eof) return -1
            if (remainingInChunk == 0L) {
                beginChunk()
                if (eof) return -1
            }
            val limit = minOf(len.toLong(), remainingInChunk).toInt()
            val read = input.read(b, off, limit)
            if (read < 0) throw ControlFramingException("chunked")
            remainingInChunk -= read
            totalData += read
            if (totalData > maxBytes) throw ResponseLimitExceededException()
            if (remainingInChunk == 0L) consumeCrlf()
            return read
        }

        private fun beginChunk() {
            val line = readLineBounded(input, MAX_LINE_BYTES, "chunked")
                ?: throw ControlFramingException("chunked")
            val sizePart = line.substringBefore(';').trim()
            if (sizePart.isEmpty() || sizePart.any { it !in "0123456789abcdefABCDEF" }) {
                throw ControlFramingException("chunked")
            }
            val size = sizePart.toLongOrNull(16) ?: throw ControlFramingException("chunked")
            if (size < 0L) throw ControlFramingException("chunked")
            if (size == 0L) {
                consumeTrailers()
                eof = true
                remainingInChunk = 0L
                return
            }
            if (size > maxBytes - totalData) throw ResponseLimitExceededException()
            remainingInChunk = size
        }

        private fun consumeCrlf() {
            if (input.read() != '\r'.code || input.read() != '\n'.code) {
                throw ControlFramingException("chunked")
            }
        }

        private fun consumeTrailers() {
            var count = 0
            var total = 0
            while (true) {
                val line = readLineBounded(input, MAX_LINE_BYTES, "chunked")
                    ?: throw ControlFramingException("chunked")
                count += 1
                total += line.length + 2
                if (count > MAX_HEADER_COUNT || total > MAX_HEADER_TOTAL_BYTES) {
                    throw ControlFramingException("chunked")
                }
                if (line.isEmpty()) return
            }
        }
    }

    private class DeadlineExceededException : IOException()
    private class ResponseLimitExceededException : IOException()
    private class ControlFramingException(val field: String) : IOException()
    private class UnsafeUrlException(val reason: String) : Exception()

    companion object {
        const val DEFAULT_MAX_REDIRECTS: Int = 5
        const val DEFAULT_MAX_TRANSIENT_RETRIES: Int = 1
        const val MAX_CONNECT_HANDSHAKE_TIMEOUT_MS: Long = 3_800L
        const val MAX_RETRY_TOTAL_BUDGET_MS: Long = 10_000L
        const val MIN_RETRY_BUDGET_MS: Long = 1_500L
        const val MAX_LINE_BYTES: Int = 8 * 1024
        const val MAX_HEADER_COUNT: Int = 128
        const val MAX_HEADER_TOTAL_BYTES: Int = 64 * 1024
        private val SUPPORTED_ENCODINGS = setOf("gzip", "deflate", "identity")
        private val HEADER_NAME_REGEX = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")
        private val STATUS_LINE_REGEX = Regex("^HTTP/1\\.[01]\\s+(\\d{3})(?:\\s.*)?$")

        private fun openWithConnector(
            connector: DnsPinnedSocketConnector,
            host: String,
            port: Int,
            timeoutMs: Int,
            rotateOffset: Int = 0,
        ): PinnedControlConnectResult = when (val result = connector.connect(host, port, timeoutMs, rotateOffset)) {
            is VodPinnedConnectResult.Connected -> {
                try {
                    val ipFamily = when (result.connection.connectedAddress) {
                        is java.net.Inet4Address -> "V4"
                        is java.net.Inet6Address -> "V6"
                        else -> "NONE"
                    }
                    PinnedControlConnectResult.Opened(
                        PinnedControlConnection(
                            input = result.connection.socket.inputStream,
                            output = result.connection.socket.outputStream,
                            close = { result.connection.close() },
                            setReadTimeout = { timeout -> result.connection.socket.soTimeout = timeout },
                            ipFamily = ipFamily,
                            dnsV4Count = result.connection.dnsV4Count,
                            dnsV6Count = result.connection.dnsV6Count,
                            ipTier = result.connection.ipTier,
                            cooledCount = result.connection.cooledCount,
                            onResponseSuccess = {
                                connector.markNodeGood(
                                    result.connection.originalHost,
                                    port,
                                    result.connection.connectedAddress,
                                )
                            },
                            onResponseTransientFailure = {
                                connector.markNodeBad(
                                    result.connection.originalHost,
                                    port,
                                    result.connection.connectedAddress,
                                )
                            },
                        ),
                    )
                } catch (e: Exception) {
                    result.connection.close()
                    throw e
                }
            }
            is VodPinnedConnectResult.Rejected -> PinnedControlConnectResult.Rejected(
                error = result.error,
                attemptedIpFamily = result.attemptedIpFamily,
                dnsV4Count = result.dnsV4Count,
                dnsV6Count = result.dnsV6Count,
                ipTier = result.ipTier,
                cooledCount = result.cooledCount,
            )
        }

        /**
         * 读取一行并严格限制长度。正常行必须以 CRLF 结束；调用方用返回 null 表示
         * 连接在行首前已 EOF。任何中间 EOF、裸 LF 或超长行均由调用方转成 framing 错误。
         */
        private fun readLineBounded(input: InputStream, maxBytes: Int, field: String): String? {
            val out = ByteArrayOutputStream()
            var sawAny = false
            while (true) {
                val value = input.read()
                if (value < 0) {
                    if (!sawAny) return null
                    throw ControlFramingException(field)
                }
                sawAny = true
                if (value == '\n'.code) {
                    val bytes = out.toByteArray()
                    if (bytes.isEmpty() || bytes.last() != '\r'.code.toByte()) {
                        throw ControlFramingException(field)
                    }
                    return String(bytes, 0, bytes.size - 1, StandardCharsets.ISO_8859_1)
                }
                out.write(value)
                if (out.size() > maxBytes) throw ControlFramingException(field)
            }
        }
    }
}
