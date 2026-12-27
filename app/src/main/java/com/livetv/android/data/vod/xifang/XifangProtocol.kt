package com.livetv.android.data.vod.xifang

import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import org.json.JSONObject
import java.math.BigInteger
import java.net.URI
import java.util.Locale

/** xifang 站点的纯 URL/签名页/错误提示协议规则。 */
internal object XifangProtocol {
    const val SITE_HOST = "www.xifanys.com"
    const val SITE_KEY = "xifang"

    fun typeId(categoryId: String): Int? = when (categoryId) {
        "dianying" -> 1
        "dianshiju" -> 2
        "zongyi" -> 3
        "dongman" -> 4
        "duanju" -> 5
        else -> null
    }

    fun categoryEntryUrl(categoryId: String): String? =
        typeId(categoryId)?.let { "https://$SITE_HOST/vodtype/$it.html" }

    fun categoryPageUrl(categoryId: String, page: Int): String? {
        if (page < 1) return null
        val type = typeId(categoryId) ?: return null
        return "https://$SITE_HOST/vodshow/$type--------$page---.html"
    }

    fun searchPageUrl(query: String, page: Int): String? {
        val normalized = decodePercentEscapes(query.trim())
        if (page < 1 || normalized.isEmpty() || normalized.contains('/')) return null
        val encoded = percentEncodeUtf8(normalized)
        return "https://$SITE_HOST/vodsearch/$encoded----------$page---.html"
    }

    fun detailPageUrl(workId: String): String? =
        workId.takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }
            ?.let { "https://$SITE_HOST/voddetail/$it.html" }

    fun playPageUrl(workId: String, sid: String, nid: String): String? =
        if (!isDigits(workId) || !isDigits(sid) || !isDigits(nid)) null
        else "https://$SITE_HOST/vodplay/$workId-$sid-$nid.html"

    fun parseDetailHref(rawHref: String): String? {
        val uri = resolveSiteUri(rawHref) ?: return null
        if (!isSiteUri(uri)) return null
        return DETAIL_PATH_RE.matchEntire(uri.rawPath.orEmpty())?.groupValues?.get(1)
    }

    fun parsePlayHref(rawHref: String): Triple<String, String, String>? {
        val uri = resolveSiteUri(rawHref) ?: return null
        if (!isSiteUri(uri)) return null
        val match = PLAY_PATH_RE.matchEntire(uri.rawPath.orEmpty()) ?: return null
        return Triple(match.groupValues[1], match.groupValues[2], match.groupValues[3])
    }

    /** 将相对路径或同主机链接补全为绝对地址；只供站点页面内的链接解析。 */
    fun resolveSiteUri(rawHref: String): URI? {
        val trimmed = rawHref.trim()
        if (trimmed.isEmpty()) return null
        val candidate = when {
            trimmed.startsWith("https://") || trimmed.startsWith("http://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "https://$SITE_HOST$trimmed"
            else -> "https://$SITE_HOST/$trimmed"
        }
        return runCatching { URI(candidate) }.getOrNull()
    }

    private fun isSiteUri(uri: URI): Boolean {
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "https" && scheme != "http") return false
        if (!uri.host.equals(SITE_HOST, ignoreCase = true)) return false
        if (uri.port != -1 && uri.port != 443) return false
        return uri.rawUserInfo == null
    }

    /** 海报地址只保留绝对 HTTPS；相对路径按站点基址补全。 */
    fun normalizePosterUrl(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.contains("load.gif") || lower.contains("errorpic.png") || lower.contains("logo1.png")) return ""
        val candidate = when {
            trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("http://") -> return ""
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "https://$SITE_HOST$trimmed"
            else -> "https://$SITE_HOST/$trimmed"
        }
        if (!VodUrlSafetyPolicy.isAllowed(candidate)) return ""
        return candidate
    }

    fun isMissingHint(html: String): Boolean =
        html.contains("错误提示") || html.contains("你要找的影片居然不在这个页面了")

    fun isChallenge(headers: Map<String, String>, body: String): Boolean {
        val mitigated = headers.entries.firstOrNull {
            it.key.equals("cf-mitigated", ignoreCase = true)
        }?.value.orEmpty()
        return mitigated.equals("challenge", ignoreCase = true) ||
            body.contains("Just a moment", ignoreCase = true)
    }

    fun extractPlayerObject(html: String): JSONObject? {
        val marker = PLAYER_MARKER_RE.find(html) ?: return null
        var start = marker.range.last + 1
        while (start < html.length && html[start].isWhitespace()) start++
        if (start >= html.length || html[start] != '{') return null
        val end = findJsonObjectEnd(html, start) ?: return null
        return runCatching { JSONObject(html.substring(start, end + 1)) }.getOrNull()
    }

    fun parsePlayerFields(obj: JSONObject): PlayerFields? {
        val id = numericString(obj.opt("id")) ?: return null
        val sid = numericString(obj.opt("sid")) ?: return null
        val nid = numericString(obj.opt("nid")) ?: return null
        val encrypt = numericString(obj.opt("encrypt")) ?: return null
        val url = obj.opt("url") as? String ?: return null
        return PlayerFields(id = id, sid = sid, nid = nid, encrypt = encrypt, url = url)
    }

    fun isDigits(value: String): Boolean = value.isNotEmpty() && value.all { it in '0'..'9' }

    fun normalizeDigits(value: String): String = value.trimStart('0').ifEmpty { "0" }

    /** RFC 3986 UTF-8 百分号编码；`-` 保持原样，空格为 %20，斜杠为 %2F。 */
    fun percentEncodeUtf8(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size * 2)
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            val unreserved = (b in 'A'.code..'Z'.code) ||
                (b in 'a'.code..'z'.code) ||
                (b in '0'.code..'9'.code) ||
                b == '-'.code || b == '_'.code || b == '.'.code || b == '~'.code
            if (unreserved) {
                out.append(b.toChar())
            } else {
                out.append('%')
                out.append(HEX_DIGITS[b ushr 4])
                out.append(HEX_DIGITS[b and 0x0F])
            }
        }
        return out.toString()
    }

    private fun decodePercentEscapes(value: String): String {
        if ('%' !in value) return value
        val bytes = java.io.ByteArrayOutputStream()
        val out = StringBuilder(value.length)
        var index = 0
        fun flushBytes() {
            if (bytes.size() > 0) {
                out.append(String(bytes.toByteArray(), Charsets.UTF_8))
                bytes.reset()
            }
        }
        while (index < value.length) {
            val c = value[index]
            if (c == '%' && index + 2 < value.length) {
                val high = value[index + 1].digitToIntOrNull(16)
                val low = value[index + 2].digitToIntOrNull(16)
                if (high != null && low != null) {
                    bytes.write((high shl 4) or low)
                    index += 3
                    continue
                }
            }
            flushBytes()
            out.append(c)
            index++
        }
        flushBytes()
        return out.toString()
    }

    private fun numericString(value: Any?): String? = when (value) {
        is String -> value.takeIf { isDigits(it) }
        is Byte -> value.takeIf { it >= 0 }?.toString()
        is Short -> value.takeIf { it >= 0 }?.toString()
        is Int -> value.takeIf { it >= 0 }?.toString()
        is Long -> value.takeIf { it >= 0 }?.toString()
        is BigInteger -> value.takeIf { it.signum() >= 0 }?.toString()
        else -> null
    }

    /** 仅把“发生了重定向且最终落在站点根路径”视为播放页缺失；普通首页响应不参与判断。 */
    fun isSiteRootRedirect(finalUrl: String?, redirectCount: Int): Boolean {
        if (redirectCount <= 0 || finalUrl.isNullOrBlank()) return false
        val uri = runCatching { URI(finalUrl) }.getOrNull() ?: return false
        if (!isSiteUri(uri)) return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val path = uri.rawPath.orEmpty()
        return path.isEmpty() || path == "/"
    }

    private fun findJsonObjectEnd(text: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
            i++
        }
        return null
    }

    data class PlayerFields(
        val id: String,
        val sid: String,
        val nid: String,
        val encrypt: String,
        val url: String,
    )

    private val DETAIL_PATH_RE = Regex("""^/voddetail/([0-9]+)\.html$""")
    private val PLAY_PATH_RE = Regex("""^/vodplay/([0-9]+)-([0-9]+)-([0-9]+)\.html$""")
    private val PLAYER_MARKER_RE = Regex("""var\s+player_aaaa\s*=\s*""")
    private const val HEX_DIGITS = "0123456789ABCDEF"
}
