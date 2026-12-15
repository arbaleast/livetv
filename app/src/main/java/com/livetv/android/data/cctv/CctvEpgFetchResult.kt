package com.livetv.android.data.cctv

/**
 * CCTV EPG 抓取结果（五态，纯 Kotlin）。
 *
 * 与 `CctvDnFetchResult` 三态同构，但按设计契约把 [Timeout] 与 [ResponseTooLarge] 独立出来，
 * 不再并入 [NetworkError]，让上层能区分「超时隐藏」与「响应异常」。
 */
sealed interface CctvEpgFetchResult {
    /** HTTP 成功并拿到原始响应体（可能是普通 JSON，也可能是 JSONP 包装）。 */
    data class Success(val body: String) : CctvEpgFetchResult

    /** 非 2xx 状态码。 */
    data class HttpError(val code: Int, val message: String = "") : CctvEpgFetchResult

    /** 连接 / 网络层失败（不含超时，超时单独归类）。 */
    data class NetworkError(val message: String = "") : CctvEpgFetchResult

    /** 连接或读取超时。 */
    data object Timeout : CctvEpgFetchResult

    /** 响应体超过字节上限。 */
    data object ResponseTooLarge : CctvEpgFetchResult
}

/**
 * CCTV EPG 抓取抽象（便于测试注入脱敏 fixture）。
 *
 * [url] 与 [headers] 由仓储层通过 [CctvEpgEndpoints] 拼好；实现只负责取回原始响应体并归类失败。
 */
fun interface CctvEpgFetcher {
    fun fetch(url: String, headers: Map<String, String>): CctvEpgFetchResult
}
