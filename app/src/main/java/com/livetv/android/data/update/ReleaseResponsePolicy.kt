package com.livetv.android.data.update

import java.util.Locale

/**
 * 更新接口响应判别策略（纯 Kotlin/JVM，零 Android 依赖）：
 * HTML 误判防护（Content-Type / body 前缀）与 APK ZIP 本地头魔数校验。
 */
object ReleaseResponsePolicy {

    private val HTML_CONTENT_TYPES = setOf("text/html", "application/xhtml+xml")
    private val HTML_BODY_PREFIXES = listOf("<!doctype html", "<html", "<head", "<!--")
    private val APK_MAGIC = byteArrayOf(0x50.toByte(), 0x4B.toByte(), 0x03.toByte(), 0x04.toByte())

    /** 忽略大小写与 `; charset=...` 参数，仅识别 text/html 与 application/xhtml+xml。 */
    fun isHtmlContentType(contentType: String?): Boolean {
        if (contentType.isNullOrBlank()) return false
        val mime = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return mime in HTML_CONTENT_TYPES
    }

    /** 去除 BOM 与前导空白后忽略大小写识别四种 HTML body 起始标记。 */
    fun looksLikeHtmlBody(prefix: String): Boolean {
        val normalized = stripLeadingBomAndWhitespace(prefix).lowercase(Locale.ROOT)
        return HTML_BODY_PREFIXES.any { normalized.startsWith(it) }
    }

    /** length 至少 4 且头部前 4 字节严格为 50 4B 03 04（ZIP / APK 本地文件头）。 */
    fun isValidApkMagic(header: ByteArray, length: Int): Boolean {
        if (length < APK_MAGIC.size || header.size < APK_MAGIC.size) return false
        for (i in APK_MAGIC.indices) {
            if (header[i] != APK_MAGIC[i]) return false
        }
        return true
    }

    private fun stripLeadingBomAndWhitespace(value: String): String {
        var index = 0
        while (index < value.length) {
            val ch = value[index]
            if (ch == '\uFEFF' || ch.isWhitespace()) {
                index++
            } else {
                break
            }
        }
        return value.substring(index)
    }
}
