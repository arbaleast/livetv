package com.livetv.android.domain.stream

import java.net.URI

/**
 * 央视官方点播页 URL 白名单规则（纯 Kotlin，Fail-Closed，零 `android.*`）。
 *
 * 只放行央视官方域：精确 `tv.cctv.com` 与其严格子域（`*.tv.cctv.com`），且 scheme 必须为 https。
 * 拒绝 `userinfo@host`、同后缀欺骗（`tv.cctv.com.evil.invalid`）与裸 http。
 *
 * 该规则从 `webplayer/CctvWebNavigationPolicy` 下沉至 domain，供 `data/cctv` 资产加载与
 * WebView 兜底共用，消除 `data` / `webplayer` 对彼此的反向依赖。
 */
object CctvVodUrlPolicy {

    private const val OFFICIAL_HOST = "tv.cctv.com"

    private val ALLOWED_EXACT = setOf(OFFICIAL_HOST)
    private val ALLOWED_SUFFIXES = listOf(".$OFFICIAL_HOST")

    /** 是否允许官方点播页 [url]。 */
    fun isAllowed(url: String?): Boolean {
        val text = url?.trim().orEmpty()
        if (text.isEmpty()) return false

        val uri = runCatching { URI(text) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.rawUserInfo != null) return false

        val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
        if (host.isEmpty()) return false

        return ALLOWED_EXACT.any { host == it } || ALLOWED_SUFFIXES.any { host.endsWith(it) }
    }

    /** 拦截日志：只暴露 scheme 与 host，绝不输出路径/查询串（可能含令牌）。 */
    fun describeForLog(url: String?): String {
        val text = url?.trim().orEmpty()
        val uri = runCatching { URI(text) }.getOrNull()
        val scheme = uri?.scheme?.lowercase() ?: "invalid"
        val host = uri?.host?.lowercase() ?: "-"
        return "blocked vod url: $scheme://$host"
    }
}
