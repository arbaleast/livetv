package com.livetv.android.data.cctv

/**
 * CCTV VDN 鉴权接口抓取抽象（便于测试注入脱敏 fixture）。
 */
sealed interface CctvDnFetchResult {
    data class RawJson(val body: String) : CctvDnFetchResult
    data class HttpError(val code: Int, val message: String = "") : CctvDnFetchResult
    data class NetworkError(val message: String = "") : CctvDnFetchResult
}

fun interface CctvDnFetcher {
    /** @param channel 频道 id（如 `cctv1`，不含 `cctv:` 前缀）。 */
    fun fetch(channel: String): CctvDnFetchResult
}

/**
 * 基于真实 HTTP 的 CCTV VDN 鉴权抓取器。
 *
 * 流程（与官方网页播放器一致，纯本地、无 Cookie、不冒用他人会话）：
 * 1. 生成毫秒时间戳 `hbss` 与 3 位随机数；
 * 2. 本地计算 `auth-key`（[CctvDnSigner]）；
 * 3. 带上 `auth-key` / `Referer` / `User-Agent` 请求鉴权接口；
 * 4. 返回原始 JSON 或统一的错误分类。
 *
 * 时间戳、随机数、签名与 HTTP 客户端均可注入，以便纯 JVM 单测确定性地覆盖协议拼接。
 */
class HttpCctvDnFetcher(
    private val client: CctvDnHttpClient = CctvDnHttpClient(),
    private val hbssProvider: () -> Long = { CctvDnSigner.newHbss() },
    private val rand3Provider: () -> Int = { kotlin.random.Random.nextInt(1000) },
) : CctvDnFetcher {

    override fun fetch(channel: String): CctvDnFetchResult {
        val hbss = hbssProvider()
        val rand3 = rand3Provider()
        val authKey = CctvDnSigner.authKey(channel, hbss, rand3)
        val headers = CctvDnEndpoints.requestHeaders(channel) + ("auth-key" to authKey)
        val url = CctvDnEndpoints.authUrl(channel, hbss)
        return when (val response = client.get(url, headers)) {
            is CctvDnHttpClient.Result.Success -> CctvDnFetchResult.RawJson(response.body)
            is CctvDnHttpClient.Result.HttpError ->
                CctvDnFetchResult.HttpError(response.statusCode, response.body)
            is CctvDnHttpClient.Result.NetworkError ->
                CctvDnFetchResult.NetworkError(response.message)
            is CctvDnHttpClient.Result.InvalidUrl ->
                CctvDnFetchResult.NetworkError(response.message)
            CctvDnHttpClient.Result.TooLarge ->
                CctvDnFetchResult.NetworkError("response too large")
        }
    }

    companion object {
        /** 鉴权请求头名称（公开字段名，非凭据值）。 */
        const val AUTH_KEY_HEADER = "auth-key"
    }
}
