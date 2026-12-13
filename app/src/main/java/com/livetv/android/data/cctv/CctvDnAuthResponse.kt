package com.livetv.android.data.cctv

/**
 * CCTV VDN 鉴权响应的纯数据模型与解析器（纯 Kotlin，可 JVM 单测）。
 *
 * 成功响应形如：
 * `{"ack":"yes","status":"1","play":"1","manifest":{"hls_cdrm":"https://.../index.m3u8?..."}}`
 *
 * 只有 `ack=yes`、`status=1` 且 `manifest.hls_cdrm` 非空时才算成功；
 * `status=20`（缺签名）、`status=25`（参数/签名不匹配）等一律失败。
 */
object CctvDnAuthResponse {

    data class Parsed(
        val status: String,
        val play: String,
        val hlsMasterUrl: String,
    )

    /**
     * 解析鉴权 JSON；任一必需字段缺失或失败时返回 `null`（fail-closed）。
     *
     * 说明：`play=0` 可能是频道节目时段提示而非鉴权失败，但只要 `ack=yes/status=1`
     * 且带 HLS 地址，解析仍可通过，由播放器后续自然处理空流。
     */
    fun parse(raw: String): Parsed? {
        val root = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return null
        if (!"yes".equals(root.optString("ack"), ignoreCase = true)) return null
        val status = root.optString("status").trim()
        if (status != "1") return null
        val play = root.optString("play").trim()
        val manifest = runCatching { root.optJSONObject("manifest") }.getOrNull() ?: return null
        val hls = manifest.optString("hls_cdrm").trim()
        if (hls.isEmpty() || (!hls.startsWith("http://", true) && !hls.startsWith("https://", true))) {
            return null
        }
        return Parsed(status = status, play = play, hlsMasterUrl = hls)
    }
}
