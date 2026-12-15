package com.livetv.android.data.cctv

import com.livetv.android.domain.model.ChannelCategory

/**
 * CCTV EPG 端点与请求头（纯 Kotlin，**不含任何用户凭据**）。
 *
 * 该接口是央视网网页播放页公开使用的节目单接口；`c` 为频道代码，`d` 为北京时间日期
 * （`yyyyMMdd`），两者都由调用方注入，便于覆盖跨零点与异常频道。请求只走 `https`，
 * 携带官网同源 `Referer` 与常规 UA，不带 Cookie、不冒用任何会话。
 */
object CctvEpgEndpoints {

    const val HOST = "api.cntv.cn"
    const val PATH = "/epg/getEpgInfoByChannelNew"
    const val SERVICE_ID = "tvcctv"

    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    private const val CHANNEL_PREFIX = "cctv:"

    /**
     * 央视官网直播与 EPG 接口共用特殊频道 slug：
     * - `cctv9` 在接口中对应旧英文台空节点，`CCTV-9 纪录` 真实代码为 `cctvjilu`；
     * - `cctv14` 在接口中返回 `params error`，`CCTV-14 少儿` 真实代码为 `cctvchild`。
     */
    private val API_CHANNEL_OVERRIDES = mapOf(
        "cctv9" to "cctvjilu",
        "cctv14" to "cctvchild",
    )

    /** 规范化项目内 `epgId`（去空白、转小写、剥离可能误传的 `cctv:` 领域前缀）。 */
    fun normalizeEpgId(epgId: String): String =
        epgId.trim().lowercase().removePrefix(CHANNEL_PREFIX)

    /** 优先从目录分类匹配频道 `epgId`，未命中则退回剥离前缀后的 `channelId`。 */
    fun resolveEpgId(categories: List<ChannelCategory>, channelId: String): String {
        val raw = categories.asSequence()
            .flatMap { it.channels.asSequence() }
            .firstOrNull { it.id == channelId }
            ?.epgId
            .orEmpty()
            .ifBlank { channelId }
        return normalizeEpgId(raw)
    }

    /** 将项目内 `epgId` 映射为央视 EPG 接口与官网直播页实际使用的频道代码。 */
    fun apiChannel(epgId: String): String {
        val normalized = normalizeEpgId(epgId)
        return API_CHANNEL_OVERRIDES[normalized] ?: normalized
    }

    /**
     * 节目单请求地址。
     *
     * @param channel 频道代码（如 `cctv1`、`cctv9`、`cctv14`）。
     * @param date 北京时间日期 `yyyyMMdd`。
     * @param callback 可选 JSONP 回调名；为空时请求普通 JSON。
     */
    fun epgUrl(channel: String, date: String, callback: String? = null): String {
        val slug = apiChannel(channel)
        return buildString {
            append("https://").append(HOST).append(PATH)
            append("?c=").append(slug)
            append("&serviceId=").append(SERVICE_ID)
            append("&d=").append(date)
            if (!callback.isNullOrEmpty()) append("&callback=").append(callback)
        }
    }

    /**
     * 请求头：Referer 指向频道官方直播页（公开页面来源，非凭据）。
     */
    fun requestHeaders(channel: String): Map<String, String> {
        val slug = apiChannel(channel)
        return mapOf(
            "Referer" to "https://tv.cctv.com/live/$slug/",
            "User-Agent" to USER_AGENT,
        )
    }
}
