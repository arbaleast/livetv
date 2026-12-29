package com.livetv.android.data.vod.lxyy

import com.livetv.android.data.vod.ControlHttpResult
import com.livetv.android.data.vod.PinnedHttp1ControlClient
import com.livetv.android.data.vod.VodControlHttpFetcher
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteRequestPolicies
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI

data class LxyyHttpResult(
    val status: Int,
    val body: String,
    val headers: Map<String, String>,
    val finalUrl: String? = null,
    val redirectCount: Int = 0,
)

fun interface LxyyHttpFetcher {
    fun get(url: String): LxyyHttpResult
}

class LxyyBodyTooLargeException : Exception("response body exceeds limit")

class LxyyControlRejectedException(
    message: String = "lxyy control request rejected",
) : Exception(message)

/** 洛雪控制面统一入口，全部请求经 pinned HTTP/1.1 客户端。 */
class LxyyPinnedHttpFetcher(
    private val client: VodControlHttpFetcher = PinnedHttp1ControlClient(),
    private val policies: VodSiteRequestPolicies = LxyySiteProfile.requestPolicies(),
) : LxyyHttpFetcher {

    override fun get(url: String): LxyyHttpResult {
        val policy = policies.policyFor(stageFor(url))
        return when (val result = client.execute(url, policy, LxyySiteProfile.ENDPOINT)) {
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
                is VodSiteError.Timeout -> throw SocketTimeoutException("lxyy control timeout")
                VodSiteError.NetworkUnavailable -> throw IOException("lxyy control network")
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

    private fun stageFor(url: String) =
        if (URI(url).path.orEmpty() == LxyyProtocol.API_PATH) {
            com.livetv.android.domain.vod.VodRequestStage.CATALOG
        } else {
            com.livetv.android.domain.vod.VodRequestStage.CATALOG
        }
}
