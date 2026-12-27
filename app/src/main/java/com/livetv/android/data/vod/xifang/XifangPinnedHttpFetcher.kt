package com.livetv.android.data.vod.xifang

import com.livetv.android.data.vod.PinnedHttp1ControlClient
import com.livetv.android.data.vod.VodControlHttpFetcher
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteRequestPolicies
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI

/** xifang 控制面返回的受控 HTTP 结果；仅包含状态、有限正文与响应头。 */
data class XifangHttpResult(
    val status: Int,
    val body: String,
    val headers: Map<String, String>,
    val finalUrl: String? = null,
    val redirectCount: Int = 0,
)

/** 供离线测试注入合成响应的 xifang HTTP 取数接缝。 */
fun interface XifangHttpFetcher {
    fun get(url: String): XifangHttpResult
}

class XifangBodyTooLargeException : Exception("response body exceeds limit")

class XifangControlRejectedException(
    message: String = "xifang control request rejected",
) : Exception(message)

/**
 * xifang 控制面统一入口：目录、搜索、详情与播放页全部经 [PinnedHttp1ControlClient]，
 * 由 pinned 连接器按已校验地址逐跳建连，不携带站点 Cookie 与鉴权字段。
 */
class XifangPinnedHttpFetcher(
    private val client: VodControlHttpFetcher = PinnedHttp1ControlClient(),
    private val policies: VodSiteRequestPolicies = XifangSiteProfile.requestPolicies(),
) : XifangHttpFetcher {

    override fun get(url: String): XifangHttpResult {
        val policy = policies.policyFor(stageFor(url))
        return when (val result = client.execute(url, policy, XifangSiteProfile.ENDPOINT)) {
            is com.livetv.android.data.vod.ControlHttpResult.Success -> {
                val response = result.response
                XifangHttpResult(
                    status = response.status,
                    body = response.body,
                    headers = response.headers,
                    finalUrl = response.finalUrl,
                    redirectCount = response.redirectCount,
                )
            }
            is com.livetv.android.data.vod.ControlHttpResult.Failure -> when (val error = result.error) {
                is VodSiteError.HttpStatus -> XifangHttpResult(error.code, "", emptyMap())
                is VodSiteError.Timeout -> throw SocketTimeoutException("xifang control timeout")
                VodSiteError.NetworkUnavailable -> throw IOException("xifang control network")
                is VodSiteError.ContractMismatch -> {
                    if (error.missingField == "maxResponseBytes") throw XifangBodyTooLargeException()
                    throw XifangControlRejectedException("xifang control contract")
                }
                is VodSiteError.TlsOrSafetyReject -> throw XifangControlRejectedException("xifang control blocked")
                else -> throw XifangControlRejectedException("xifang control rejected")
            }
        }
    }

    private fun stageFor(url: String): com.livetv.android.domain.vod.VodRequestStage {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return when {
            path.startsWith("/voddetail/") -> com.livetv.android.domain.vod.VodRequestStage.DETAIL
            path.startsWith("/vodplay/") -> com.livetv.android.domain.vod.VodRequestStage.PLAYBACK_PAGE
            else -> com.livetv.android.domain.vod.VodRequestStage.CATALOG
        }
    }
}
