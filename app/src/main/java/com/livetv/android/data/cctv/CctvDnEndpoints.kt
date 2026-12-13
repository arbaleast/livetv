package com.livetv.android.data.cctv

/**
 * CCTV VDN 直播鉴权端点与请求参数（纯 Kotlin，**不含任何用户凭据**）。
 *
 * 该接口是央视网移动端直播页公开使用的鉴权接口；签名由 [CctvDnSigner] 在本地按官方网页
 * 播放器相同规则计算，请求不携带 Cookie、不冒用任何他人会话。鉴权成功后响应直出一个
 * 明文 HLS master 地址，交给 Media3 ExoPlayer 直接播放。
 */
object CctvDnEndpoints {

    const val HOST = "vdnx.live.cntv.cn"
    const val PATH = "/api/v3/vdn/live"

    /** 官方网页播放器固定的查询参数。 */
    const val VN = "1000"
    const val PDRM = "1"

    /** 与官方网页播放器一致的移动端浏览器 UA，避免被降级或拦截。 */
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    /**
     * 鉴权接口地址；[hbss] 为毫秒时间戳，必须与签名的第一段一致。
     */
    fun authUrl(channel: String, hbss: Long): String =
        "https://$HOST$PATH?channel=$channel&vn=$VN&pdrm=$PDRM&uid=&hbss=$hbss"

    /**
     * 鉴权请求头：Referer 指向频道官方直播页（公开页面来源，非凭据）。
     */
    fun requestHeaders(channel: String): Map<String, String> = mapOf(
        "Referer" to "https://tv.cctv.com/live/$channel/",
        "User-Agent" to USER_AGENT,
    )
}
