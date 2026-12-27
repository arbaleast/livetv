package com.livetv.android.domain.logging

import java.net.URI
import java.util.Locale

/**
 * 日志脱敏工具（纯 Kotlin）。
 *
 * 强制剥离 URL 的 Query 与 Fragment（防止 `sign`、`did`、`token`、`npuk`、`vf` 等签名或会话参数泄露），
 * 对 HTTP Header 仅输出数量与键名集合，严禁输出任何 Header 值（如 `Cookie`、`Authorization`）。
 */
object LogSanitizer {

    private const val PLACEHOLDER_NONE = "<none>"
    private const val PLACEHOLDER_EMPTY = "<empty>"
    private const val PLACEHOLDER_INVALID = "<invalid-url>"

    /**
     * 脱敏 URL 或重定向 `Location`：仅保留 `scheme://host[:port]/path`，剥离 Query 与 Fragment。
     */
    fun sanitizeUrl(url: String?): String {
        if (url == null) return PLACEHOLDER_NONE
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return PLACEHOLDER_EMPTY

        val withoutFragment = trimmed.substringBefore('#')
        val withoutQuery = withoutFragment.substringBefore('?')
        val uri = runCatching { URI(withoutQuery) }.getOrNull()
            ?: return PLACEHOLDER_INVALID
        val scheme = uri.scheme?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            ?: return PLACEHOLDER_INVALID
        val host = uri.host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            ?: return PLACEHOLDER_INVALID
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        val pathPart = uri.rawPath.orEmpty()
        return "$scheme://$host$portPart$pathPart"
    }

    /**
     * 脱敏播放器媒体 URL：在剥离 Query 与 Fragment 的基础上，进一步遮蔽路径段
     * （防止 `.m3u8` / 媒体路径中内嵌的 token、hash 或会话签名泄露），
     * 仅保留 `scheme://host[:port]/<redacted>`（无路径时为 `scheme://host[:port]`）。
     */
    fun sanitizeMediaUrl(url: String?): String {
        if (url == null) return PLACEHOLDER_NONE
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return PLACEHOLDER_EMPTY

        val withoutFragment = trimmed.substringBefore('#')
        val withoutQuery = withoutFragment.substringBefore('?')
        val uri = runCatching { URI(withoutQuery) }.getOrNull()
            ?: return PLACEHOLDER_INVALID
        val scheme = uri.scheme?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            ?: return PLACEHOLDER_INVALID
        val host = uri.host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            ?: return PLACEHOLDER_INVALID
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        val rawPath = uri.rawPath.orEmpty()
        val pathPart = if (rawPath.isEmpty() || rawPath == "/") "" else "/<redacted>"
        return "$scheme://$host$portPart$pathPart"
    }

    /**
     * 脱敏 HTTP 请求头：仅输出数量与排序后的键名列表，严禁输出任何值。
     */
    fun sanitizeHeaders(headers: Map<String, String>): String {
        if (headers.isEmpty()) return "headers(0): []"
        val keys = headers.keys.sorted().joinToString(", ")
        return "headers(${headers.size}): [$keys]"
    }
}
