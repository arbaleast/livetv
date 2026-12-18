package com.livetv.android.domain.stream

/**
 * 标准化后的可播放流会话模型。
 *
 * `PlayerManager` 只消费该通用模型，不感知具体来源（普通 IPTV / M3U / MGTV 等）。
 *
 * @property url 实际播放地址。
 * @property headers 本次播放需附加的 HTTP 请求头。
 * @property expiresAtMs 动态地址过期时间戳（Unix 毫秒）；`null` 表示静态地址不过期。
 * @property mimeType 可选显式 MIME 类型（如无 `.m3u8` 后缀的 HLS 流显式传 `application/x-mpegURL`）。
 * @property allowedHeaderHosts 允许携带 [headers] 的 Host 白名单后缀集合；空集合表示不限制（兼容普通 IPTV）。
 * @property definitionLabel 可选清晰度标签（如 `480P`、`720P`）。
 * @property requiresDecrypt 视频分片载荷是否需在进入播放器前本地解密（央视 cdrm 直播为 true）。
 * @property autoAdvanceOnEnd 点播轮播标记；仅 `true` 时播放器在 `STATE_ENDED` 触发下一期解析。直播、MGTV、静态源保持默认 `false`。
 * @property vodPageUrl 当期点播页面地址（`tv.cctv.com/.../VIDE*.shtml`），与 [url] 播放地址区分，供后台恢复复用；非点播源保持 `null`。
 */
data class ResolvedStream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val expiresAtMs: Long? = null,
    val mimeType: String? = null,
    val allowedHeaderHosts: Set<String> = emptySet(),
    val definitionLabel: String = "",
    val requiresDecrypt: Boolean = false,
    val autoAdvanceOnEnd: Boolean = false,
    val vodPageUrl: String? = null,
) {
    /**
     * 判断动态地址是否已过期或将在 [refreshLeadMs] 毫秒内过期（默认提前 60 秒主动刷新）。
     */
    fun isExpiringSoon(
        nowMs: Long,
        refreshLeadMs: Long = DEFAULT_REFRESH_LEAD_MS,
    ): Boolean {
        val exp = expiresAtMs ?: return false
        return nowMs + refreshLeadMs >= exp
    }

    /** 判断动态地址是否已彻底过期。 */
    fun isExpired(nowMs: Long): Boolean {
        val exp = expiresAtMs ?: return false
        return nowMs >= exp
    }

    companion object {
        /** 到期前主动刷新提前量：60 秒。 */
        const val DEFAULT_REFRESH_LEAD_MS = 60_000L
    }
}
