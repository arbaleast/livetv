package com.livetv.android.data.cctv

/**
 * 基于真实 HTTP 的 CCTV EPG 抓取器（纯本地、无 Cookie、不冒用他人会话）。
 *
 * URL 与请求头由 [CctvEpgEndpoints] 拼好后注入：`https` 限定、同源 `Referer`、常规 UA。
 * HTTP 客户端可注入，便于纯 JVM 单测覆盖五类失败与超时/超限独立归类。
 */
class HttpCctvEpgFetcher(
    private val client: CctvEpgHttpClient = CctvEpgHttpClient(),
) : CctvEpgFetcher {

    override fun fetch(url: String, headers: Map<String, String>): CctvEpgFetchResult =
        when (val response = client.get(url, headers)) {
            is CctvEpgHttpClient.Result.Success -> CctvEpgFetchResult.Success(response.body)
            is CctvEpgHttpClient.Result.HttpError ->
                CctvEpgFetchResult.HttpError(response.statusCode, response.body)
            is CctvEpgHttpClient.Result.NetworkError ->
                CctvEpgFetchResult.NetworkError(response.message)
            CctvEpgHttpClient.Result.Timeout -> CctvEpgFetchResult.Timeout
            CctvEpgHttpClient.Result.ResponseTooLarge -> CctvEpgFetchResult.ResponseTooLarge
        }
}
