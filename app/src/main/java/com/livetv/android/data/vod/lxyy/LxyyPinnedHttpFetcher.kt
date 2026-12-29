package com.livetv.android.data.vod.lxyy

import com.livetv.android.data.vod.ControlHttpResult
import com.livetv.android.data.vod.PinnedHttp1ControlClient
import com.livetv.android.data.vod.VodControlHttpFetcher
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteRequestPolicies
import java.io.IOException
import java.net.SocketTimeoutException

data class LxyyHttpResult(
    val status: Int,
    val body: String,
    val headers: Map<String, String>,
    val finalUrl: String? = null,
    val redirectCount: Int = 0,
)

fun interface LxyyHttpFetcher {
    fun get(url: String, stage: VodRequestStage): LxyyHttpResult

    fun get(url: String, stage: VodRequestStage, remainingBudgetMs: Long?): LxyyHttpResult =
        get(url, stage)
}

class LxyyBodyTooLargeException : Exception("response body exceeds limit")

class LxyyControlRejectedException(
    message: String = "lxyy control request rejected",
) : Exception(message)

class LxyyRequestCancelledException(
    message: String = "lxyy control request cancelled",
) : Exception(message)

/** 洛雪控制面统一入口，全部请求经 pinned HTTP/1.1 客户端。 */
class LxyyPinnedHttpFetcher(
    private val client: VodControlHttpFetcher = PinnedHttp1ControlClient(),
    private val policies: VodSiteRequestPolicies = LxyySiteProfile.requestPolicies(),
    private val timeoutOverrideMs: Int? = null,
) : LxyyHttpFetcher {

    override fun get(url: String, stage: VodRequestStage): LxyyHttpResult =
        get(url, stage, remainingBudgetMs = null)

    override fun get(url: String, stage: VodRequestStage, remainingBudgetMs: Long?): LxyyHttpResult {
        if (cancellationRequested()) throw LxyyRequestCancelledException()
        val policy = effectivePolicy(url, stage, remainingBudgetMs)
            ?: throw SocketTimeoutException("lxyy control budget exhausted")
        val result = try {
            client.execute(url, policy, LxyySiteProfile.ENDPOINT)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LxyyRequestCancelledException()
        } catch (error: Exception) {
            if (cancellationRequested()) throw LxyyRequestCancelledException()
            throw error
        }
        if (cancellationRequested()) throw LxyyRequestCancelledException()
        return when (result) {
            is ControlHttpResult.Success -> {
                val response = result.response
                LxyyHttpResult(
                    status = response.status,
                    body = response.body,
                    headers = response.headers,
                    finalUrl = response.finalUrl,
                    redirectCount = response.redirectCount,
                )
            }
            is ControlHttpResult.Failure -> when (val error = result.error) {
                is VodSiteError.HttpStatus -> LxyyHttpResult(error.code, "", emptyMap())
                is VodSiteError.Timeout -> {
                    if (cancellationRequested()) throw LxyyRequestCancelledException()
                    throw SocketTimeoutException("lxyy control timeout")
                }
                VodSiteError.NetworkUnavailable -> {
                    if (cancellationRequested()) throw LxyyRequestCancelledException()
                    throw IOException("lxyy control network")
                }
                is VodSiteError.ContractMismatch -> {
                    if (error.missingField == "maxResponseBytes") {
                        throw LxyyBodyTooLargeException()
                    }
                    throw LxyyControlRejectedException("lxyy control contract")
                }
                is VodSiteError.TlsOrSafetyReject ->
                    throw LxyyControlRejectedException("lxyy control blocked")
                else -> throw LxyyControlRejectedException("lxyy control rejected")
            }
        }
    }

    internal fun effectivePolicy(
        url: String,
        stage: VodRequestStage,
        remainingBudgetMs: Long?,
    ): VodRequestPolicy? {
        val base = policies.policyFor(stage)
        val configured = timeoutOverrideMs?.let { minOf(base.timeoutMs, it) } ?: base.timeoutMs
        if (remainingBudgetMs == null) {
            return if (configured > 0) base.copy(timeoutMs = configured) else null
        }
        if (remainingBudgetMs <= MIN_REQUEST_MARGIN_MS) return null
        val available = remainingBudgetMs - REQUEST_TIMEOUT_MARGIN_MS
        if (available <= 0) return null
        val effective = minOf(configured.toLong(), available).toInt()
        if (effective <= 0) return null
        return base.copy(timeoutMs = effective)
    }

    private fun cancellationRequested(): Boolean =
        VodControlCancellation.isCancelled() || Thread.currentThread().isInterrupted

    private companion object {
        private const val MIN_REQUEST_MARGIN_MS = 1_000L
        private const val REQUEST_TIMEOUT_MARGIN_MS = 250L
    }
}
