package com.livetv.android.media

import androidx.media3.common.MimeTypes
import com.livetv.android.domain.stream.StreamTypeDetector
import java.net.URI
import java.util.Locale

/**
 * 点播缓存流类型判定（纯 Kotlin，Fail-Closed）。
 *
 * 只有明确识别为 HLS 清单或渐进式点播直链时才允许装配媒体缓存；
 * 无法判定时返回 null，由 `PlayerManager` 回落到既有无缓存链路。
 */
internal object VodCacheStreamClassifier {
    const val KIND_HLS = "hls"
    const val KIND_PROG = "prog"

    private val HLS_MIME_TYPES = setOf(
        MimeTypes.APPLICATION_M3U8,
        StreamTypeDetector.MIME_HLS,
    )
    private val PROGRESSIVE_MIME_TYPES = setOf(
        MimeTypes.VIDEO_MP4,
        MimeTypes.VIDEO_WEBM,
        "video/x-matroska",
        "video/quicktime",
        "video/x-m4v",
    )
    private val PROGRESSIVE_EXTENSIONS = setOf(
        ".mp4", ".mkv", ".webm", ".m4v", ".mov",
    )

    fun classify(url: String, mimeType: String?): String? {
        val normalizedMime = (StreamTypeDetector.inferMimeType(url, mimeType) ?: mimeType)
            ?.substringBefore(';')?.trim()?.lowercase(Locale.US)
        val hlsByMime = normalizedMime != null && HLS_MIME_TYPES.any { it.equals(normalizedMime, ignoreCase = true) }
        val hlsByUrl = StreamTypeDetector.inferMimeType(url) == MimeTypes.APPLICATION_M3U8
        if (hlsByMime || hlsByUrl) return KIND_HLS

        if (normalizedMime != null && PROGRESSIVE_MIME_TYPES.any { it.equals(normalizedMime, ignoreCase = true) }) {
            return KIND_PROG
        }
        val path = runCatching { URI(url).rawPath }.getOrNull()
            ?: url.substringBefore('?').substringBefore('#')
        if (PROGRESSIVE_EXTENSIONS.any { path.lowercase(Locale.US).endsWith(it) }) {
            return KIND_PROG
        }
        return null
    }
}
