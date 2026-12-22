package com.livetv.android.domain.vod

import java.net.URI

/**
 * 把预读清单里的相对 URI 按重定向后的最终 playlist 地址绝对化。
 *
 * 一次性交接把清单文本喂给 Media3 时，Media3 仍按原始 playlist URI 解析相对 TS、
 * `enc.key` 与 `EXT-X-MAP`；若重定向前后的路径不同就会取错分片。这里在内存里改写
 * 清单文本，让所有相对引用直接指向 `finalPlaylistUrl` 所在目录，不落盘、不缓存。
 */
object VodManifestUrlRewriter {
    private val TAG_URI = Regex("URI=\"([^\"]+)\"")
    private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private const val MAX_MANIFEST_CHARS = 2 * 1024 * 1024

    /** 改写清单文本；绝对 URL（含 `data:`）保持原样，相对引用按最终地址解析。 */
    fun rewrite(manifestText: String, finalPlaylistUrl: String): String {
        require(manifestText.length <= MAX_MANIFEST_CHARS) { "manifest too large" }
        require(VodUrlSafetyPolicy.isAllowed(finalPlaylistUrl)) { "unsafe final playlist url" }
        val base = baseOf(finalPlaylistUrl)
        val trailingNewline = manifestText.endsWith("\n")
        val rewritten = manifestText.lineSequence().map { line ->
            when {
                line.startsWith("#") -> rewriteTag(line, base)
                line.isBlank() -> line
                else -> resolveReference(line.trim(), base)
            }
        }.joinToString("\n")
        return if (trailingNewline) rewritten + "\n" else rewritten
    }

    private fun rewriteTag(line: String, base: String): String =
        TAG_URI.replace(line) { match ->
            val value = match.groupValues[1]
            if (hasScheme(value)) {
                match.value
            } else {
                "URI=\"${resolveReference(value, base)}\""
            }
        }

    private fun resolveReference(value: String, base: String): String {
        if (value.isEmpty() || hasScheme(value)) return value
        val resolved = try {
            URI(base).resolve(value).toString()
        } catch (_: Exception) {
            return value
        }
        // 协议相对引用可能换主机：换主机时保留原值，交给下游 URL 安全校验拒绝。
        if (value.startsWith("//")) {
            val baseHost = try {
                URI(base).host
            } catch (_: Exception) {
                null
            }
            val resolvedHost = try {
                URI(resolved).host
            } catch (_: Exception) {
                null
            }
            if (baseHost == null || resolvedHost == null || !baseHost.equals(resolvedHost, true)) {
                return value
            }
        }
        return resolved
    }

    private fun hasScheme(value: String): Boolean = SCHEME.containsMatchIn(value)

    private fun baseOf(url: String): String {
        val cut = url.lastIndexOf('/')
        return if (cut in 0 until url.length - 1) url.substring(0, cut + 1) else url
    }
}

/** 一次性交接的解析结果：[Miss] 时必须回退正常网络路径。 */
sealed interface VodOneShotResolution {
    data object Miss : VodOneShotResolution

    data class Hit(
        val rewrittenManifestText: String,
        val finalPlaylistUrl: String,
        val bytes: ByteArray,
    ) : VodOneShotResolution
}

/**
 * 把 `(generation, sessionKey)` 的一次性清单交接接到 DataSource 上。
 *
 * 只有在世代/会话命中、未过期且请求 URL 与预读时登记的地址一致时才消费；命中后立刻
 * 从内存删除，重复请求或错世代一律 [VodOneShotResolution.Miss]，回退网络路径。
 */
object VodOneShotManifestResolver {
    fun resolve(
        handoff: VodOneShotManifestHandoff?,
        generation: Long,
        sessionKey: String?,
        expectedPlaylistUrl: String?,
        actualPlaylistUrl: String,
        nowMs: Long,
    ): VodOneShotResolution {
        if (handoff == null || sessionKey.isNullOrBlank() || generation < 0L) {
            return VodOneShotResolution.Miss
        }
        if (expectedPlaylistUrl != null && expectedPlaylistUrl != actualPlaylistUrl) {
            return VodOneShotResolution.Miss
        }
        val entry = handoff.take(generation, sessionKey, nowMs) ?: return VodOneShotResolution.Miss
        if (!VodUrlSafetyPolicy.isAllowed(entry.finalPlaylistUrl)) {
            return VodOneShotResolution.Miss
        }
        val rewritten = VodManifestUrlRewriter.rewrite(entry.manifestText, entry.finalPlaylistUrl)
        return VodOneShotResolution.Hit(
            rewrittenManifestText = rewritten,
            finalPlaylistUrl = entry.finalPlaylistUrl,
            bytes = rewritten.toByteArray(Charsets.UTF_8),
        )
    }
}
