package com.livetv.android.data.vod.jisuzhuiju

import com.livetv.android.data.vod.ControlHttpResult
import com.livetv.android.data.vod.PinnedHttp1ControlClient
import com.livetv.android.data.vod.VodControlHttpFetcher
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteRequestPolicies
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI

data class JisuzhuijuHttpResult(
    val status: Int,
    val body: String,
    val headers: Map<String, String>,
    val finalUrl: String? = null,
    val redirectCount: Int = 0,
)

fun interface JisuzhuijuHttpFetcher {
    fun get(url: String): JisuzhuijuHttpResult
}

class JisuzhuijuBodyTooLargeException : Exception("response body exceeds limit")

class JisuzhuijuControlRejectedException(
    message: String = "jisuzhuiju control request rejected",
) : Exception(message)

/** 极速追剧控制面统一入口，全部请求经 pinned HTTP/1.1 客户端。 */
class JisuzhuijuPinnedHttpFetcher(
    private val client: VodControlHttpFetcher = PinnedHttp1ControlClient(),
    private val policies: VodSiteRequestPolicies = JisuzhuijuSiteProfile.requestPolicies(),
) : JisuzhuijuHttpFetcher {

    override fun get(url: String): JisuzhuijuHttpResult {
        val policy = policies.policyFor(stageFor(url))
        return when (val result = client.execute(url, policy, JisuzhuijuSiteProfile.ENDPOINT)) {
            is ControlHttpResult.Success -> {
                val response = result.response
                JisuzhuijuHttpResult(
                    status = response.status,
                    body = response.body,
                    headers = response.headers,
                    finalUrl = response.finalUrl,
                    redirectCount = response.redirectCount,
                )
            }
            is ControlHttpResult.Failure -> when (val error = result.error) {
                is VodSiteError.HttpStatus -> JisuzhuijuHttpResult(error.code, "", emptyMap())
                is VodSiteError.Timeout -> throw SocketTimeoutException("jisuzhuiju control timeout")
                VodSiteError.NetworkUnavailable -> throw IOException("jisuzhuiju control network")
                is VodSiteError.ContractMismatch -> {
                    if (error.missingField == "maxResponseBytes") {
                        throw JisuzhuijuBodyTooLargeException()
                    }
                    throw JisuzhuijuControlRejectedException("jisuzhuiju control contract")
                }
                is VodSiteError.TlsOrSafetyReject ->
                    throw JisuzhuijuControlRejectedException("jisuzhuiju control blocked")
                else -> throw JisuzhuijuControlRejectedException("jisuzhuiju control rejected")
            }
        }
    }

    private fun stageFor(url: String): VodRequestStage {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return when {
            path.startsWith("/api/play-url") -> VodRequestStage.RESOLVE
            path.startsWith("/detail/") -> VodRequestStage.DETAIL
            path.startsWith("/vodplay/") -> VodRequestStage.PLAYBACK_PAGE
            else -> VodRequestStage.CATALOG
        }
    }
}
