package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSiteRequestPolicies
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI

/** 控制面已拒绝请求（安全拦截、契约不符或其它非 HTTP 失败）。 */
class XingfanControlRejectedException(message: String) : Exception(message)

/**
 * xingfan 控制面统一入口：目录、搜索、详情、播放页与 resolve 全部经
 * [PinnedHttp1ControlClient]，每跳由 pinned 连接器按已校验地址建连。
 *
 * 保留 [XingfanHttpFetcher] 作为测试接缝；重定向白名单、字符集解码、gzip/deflate
 * 解压、瞬态重试与安全拦截都由控制面客户端统一处理。
 */
class XingfanPinnedHttpFetcher(
    private val client: PinnedHttp1ControlClient = PinnedHttp1ControlClient(),
    private val policies: VodSiteRequestPolicies = XingfanSiteProfile.requestPolicies(),
) : XingfanHttpFetcher {

    override fun get(url: String): XingfanHttpResult {
        val policy = policies.policyFor(stageFor(url))
        return when (val result = client.execute(url, policy, XingfanSiteProfile.ENDPOINT)) {
            is ControlHttpResult.Success -> {
                val response = result.response
                XingfanHttpResult(response.status, response.body, response.headers)
            }
            is ControlHttpResult.Failure -> when (val error = result.error) {
                is VodSiteError.HttpStatus -> XingfanHttpResult(error.code, "", emptyMap())
                is VodSiteError.Timeout -> throw SocketTimeoutException("xingfan control timeout")
                VodSiteError.NetworkUnavailable -> throw IOException("xingfan control network")
                is VodSiteError.ContractMismatch -> {
                    if (error.missingField == "maxResponseBytes") {
                        throw XingfanBodyTooLargeException()
                    }
                    throw XingfanControlRejectedException("xingfan control contract")
                }
                is VodSiteError.TlsOrSafetyReject -> throw XingfanControlRejectedException("xingfan control blocked")
                else -> throw XingfanControlRejectedException("xingfan control rejected")
            }
        }
    }

    private fun stageFor(url: String): VodRequestStage {
        if (url.startsWith(XingfanSiteProfile.RESOLVE_ENDPOINT)) return VodRequestStage.RESOLVE
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        val segments = path.trim('/').split('/').filter { it.isNotEmpty() }
        return when {
            path.startsWith("/search") -> VodRequestStage.CATALOG
            segments.size <= 1 -> VodRequestStage.CATALOG
            segments.last().startsWith("index-", ignoreCase = true) -> VodRequestStage.CATALOG
            path.endsWith("/") -> VodRequestStage.DETAIL
            else -> VodRequestStage.PLAYBACK_PAGE
        }
    }
}
