package com.livetv.android.domain.vod.ui

import java.util.Locale

/**
 * VOD 播放页左上角三段式副标题纯 Kotlin 格式化器：
 * - 固定顺序：`[分辨率] · [站点名] · [线路简称]`；
 * - 缺项即省略，绝不输出悬挂 `·`、`未知来源` 或空占位；
 * - 自动去除 `优选线路 · ` / `默认线路` 等泛前缀及站点/线路重名；
 * - 白名单安全校验：拒绝 URL、域名、裸 IP、query 参数或过长异常串。
 */
object VodPlayerSubtitleFormatter {

    private val GENERIC_PREFIXES = listOf(
        "当前来源：",
        "当前来源:",
        "优选线路 · ",
        "高速线路 · ",
        "星帆线路 · ",
        "稀饭线路 · ",
        "洛雪线路 · ",
        "自动线路 · ",
        "默认线路 · ",
    )

    private val GENERIC_PLACEHOLDERS = setOf(
        "优选线路",
        "高速线路",
        "星帆线路",
        "稀饭线路",
        "洛雪线路",
        "自动线路",
        "默认线路",
        "未知来源",
        "未知",
        "auto",
        "default",
    )

    private val IPV4_RE = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}\b""")
    private val DOMAIN_RE = Regex("""(?i)\b[a-z0-9-]+\.(?:com|cn|net|org|top|cc|tv|me|io|vip|xyz)\b""")

    /** 从结构化字段拼装三段式只读副标题；全空返回 null。 */
    fun format(
        resolutionLabel: String?,
        siteDisplayName: String?,
        rawLineLabel: String?,
    ): String? {
        val res = sanitizeSegment(resolutionLabel, maxLen = 12)
        val inferredSite = inferSiteName(siteDisplayName, rawLineLabel)
        val site = sanitizeSegment(inferredSite, maxLen = 16)
        val cleanedLine = cleanLineLabel(rawLineLabel)
        val line = sanitizeSegment(cleanedLine, maxLen = 20)
            ?.takeIf { site == null || !it.equals(site, ignoreCase = true) }

        val parts = listOfNotNull(res, site, line)
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun inferSiteName(siteDisplayName: String?, rawLineLabel: String?): String? {
        val explicit = siteDisplayName?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit
        val raw = rawLineLabel?.trim().orEmpty()
        return when {
            raw.startsWith("优选线路") -> "ikanbot"
            raw.startsWith("高速线路") -> "ncat22"
            raw.startsWith("星帆线路") -> "星帆"
            raw.startsWith("稀饭线路") -> "稀饭"
            raw.startsWith("洛雪线路") -> "洛雪"
            else -> null
        }
    }

    private fun cleanLineLabel(raw: String?): String? {
        var text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        var changed = true
        while (changed) {
            changed = false
            for (prefix in GENERIC_PREFIXES) {
                if (text.startsWith(prefix)) {
                    text = text.removePrefix(prefix).trim()
                    changed = true
                }
            }
        }
        if (text.isEmpty() || text.lowercase(Locale.US) in GENERIC_PLACEHOLDERS) {
            return null
        }
        return text
    }

    private fun sanitizeSegment(raw: String?, maxLen: Int): String? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (text.length > maxLen) return null
        val lower = text.lowercase(Locale.US)
        if (lower in GENERIC_PLACEHOLDERS) return null
        if (lower.contains("://") ||
            lower.contains('/') ||
            lower.contains('?') ||
            lower.contains('&') ||
            lower.contains('=') ||
            lower.contains('@') ||
            lower.contains("token") ||
            lower.contains("cookie") ||
            IPV4_RE.containsMatchIn(lower) ||
            DOMAIN_RE.containsMatchIn(lower)
        ) {
            return null
        }
        return text
    }
}
