package com.livetv.android.data.cctv

/**
 * CCTV VDN 鉴权响应的纯数据模型与解析器（纯 Kotlin，可 JVM 单测）。
 *
 * 成功响应形如：
 * `{"ack":"yes","status":"1","play":"1","manifest":{"hls_cdrm":"https://.../index.m3u8?..."}}`
 *
 * 只有 `ack=yes`、`status` 为可播状态（`1` 常态直播，或 `2` 移动端 H5 时段软提示但仍签发完整音视频流）
 * 且 `manifest.hls_cdrm` 非空时才算成功；
 * `status=20`（缺签名）、`status=21`（渠道受限无流）、`status=25`（参数/签名不匹配）等一律失败。
 */
object CctvDnAuthResponse {

    /** 服务端已签发有效 `hls_cdrm` 流地址的状态码集合。 */
    private val PLAYABLE_STATUS_CODES = setOf("1", "2")

    data class Parsed(
        val status: String,
        val play: String,
        val hlsMasterUrl: String,
    )

    /**
     * 解析鉴权 JSON；任一必需字段缺失或失败时返回 `null`（fail-closed）。
     *
     * 说明：`CCTV-3` / `CCTV-8` 部分时段在移动端参数下会返回 `status=2, play=0`（供官方移动端 H5
     * 弹出「移至电脑端观看」软提示遮罩），但 `ack=yes` 且 `manifest.hls_cdrm` 依然完整下发含音视频轨的
     * 直播流；放行后若真遇空流仍可由播放器起播失败回退 WebView 兜底。
     */
    fun parse(raw: String): Parsed? {
        val root = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return null
        if (!"yes".equals(root.optString("ack"), ignoreCase = true)) return null
        val status = root.optString("status").trim()
        if (status !in PLAYABLE_STATUS_CODES) return null
        val play = root.optString("play").trim()
        val manifest = runCatching { root.optJSONObject("manifest") }.getOrNull() ?: return null
        val hls = manifest.optString("hls_cdrm").trim()
        if (hls.isEmpty() || (!hls.startsWith("http://", true) && !hls.startsWith("https://", true))) {
            return null
        }
        return Parsed(status = status, play = play, hlsMasterUrl = hls)
    }
}
