package com.livetv.android.data.vod

import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest

/**
 * 海报缓存键规范化（纯 Kotlin，可在 JVM 单测覆盖）。
 *
 * 规则：主机名与协议小写、去除片段与默认端口、剔除 `utm_*` 与 `spm` 这类与图片内容无关的
 * 追踪查询，其余路径与查询原样保留。等价地址因此共用一个内存键与一个磁盘文件，
 * 文件名取规范化地址的 `SHA-256` 十六进制，不把原始地址写进文件名。
 */
object VodPosterCacheKey {

    fun normalize(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        val uri = try {
            URI(trimmed)
        } catch (_: URISyntaxException) {
            return trimmed.substringBefore('#')
        }
        val scheme = uri.scheme?.lowercase() ?: return trimmed.substringBefore('#')
        val host = uri.host?.lowercase() ?: return trimmed.substringBefore('#')
        val port = uri.port.takeUnless { it == -1 || (scheme == "https" && it == 443) || (scheme == "http" && it == 80) }
        val query = uri.rawQuery
            ?.split('&')
            ?.filter { it.isNotEmpty() && !isTrackingParam(it.substringBefore('=')) }
            ?.joinToString("&")
            .orEmpty()
        return buildString {
            append(scheme).append("://").append(host)
            if (port != null) append(':').append(port)
            append(uri.rawPath.orEmpty())
            if (query.isNotEmpty()) append('?').append(query)
        }
    }

    fun fileName(url: String): String = sha256Hex(normalize(url))

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private fun isTrackingParam(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("utm_") || lower == "spm"
    }

    private const val HEX = "0123456789abcdef"
}
