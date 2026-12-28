package com.livetv.android.data.vod.jisuzhuiju

import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.net.URI
import java.util.Locale

/** jisuzhuiju 站点的纯 URL、页面链接与响应挑战判定规则。 */
internal object JisuzhuijuProtocol {
    const val SITE_HOST = "jisuzhuiju.com"
    const val SITE_KEY = "jisuzhuiju"
    const val BASE_URL = "https://$SITE_HOST"

    private val CATEGORY_CHANNELS = mapOf(
        "dianying" to 2,
        "dianshiju" to 1,
        "dongman" to 3,
        "zongyi" to 4,
        "duanju" to 5,
    )
    private val PLAY_FROM_RE = Regex("""^[a-z0-9]+$""")
    private val POSITIVE_INDEX_RE = Regex("""^[1-9][0-9]*$""")
    private val DETAIL_PATH_RE = Regex("""^/detail/([0-9]+)\.html$""")
    private val PLAY_PATH_RE = Regex("""^/vodplay/([0-9]+)-([a-z0-9]+)-([1-9][0-9]*)\.html$""")
    private const val HEX_DIGITS = "0123456789ABCDEF"

    fun channelFor(categoryId: String): Int? = CATEGORY_CHANNELS[categoryId]

    fun categoryEntryUrl(categoryId: String): String? =
        channelFor(categoryId)?.let { "$BASE_URL/filter?channel=$it&sort=hot&page=1" }

    fun categoryPageUrl(categoryId: String, page: Int): String? {
        if (page < 1) return null
        val channel = channelFor(categoryId) ?: return null
        return "$BASE_URL/filter?channel=$channel&sort=hot&page=$page"
    }

    fun searchPageUrl(query: String, page: Int): String? {
        val normalized = query.trim()
        if (page < 1 || normalized.isEmpty()) return null
        return "$BASE_URL/search?keyword=${percentEncodeUtf8(normalized)}" +
            "&field=all&page=$page&sort=hits"
    }

    fun detailPageUrl(workId: String): String? =
        if (isDigits(workId)) "$BASE_URL/detail/$workId.html" else null

    fun playPageUrl(workId: String, playFrom: String, index: String): String? =
        if (isDigits(workId) && PLAY_FROM_RE.matches(playFrom) && POSITIVE_INDEX_RE.matches(index)) {
            "$BASE_URL/vodplay/$workId-$playFrom-$index.html"
        } else {
            null
        }

    fun apiUrl(workId: String, playFrom: String, index: String): String? =
        if (isDigits(workId) && PLAY_FROM_RE.matches(playFrom) && POSITIVE_INDEX_RE.matches(index)) {
            "$BASE_URL/api/play-url?vodId=$workId&playFrom=$playFrom&index=$index"
        } else {
            null
        }

    fun parseDetailHref(rawHref: String): String? {
        val uri = resolveSiteUri(rawHref) ?: return null
        if (!isSiteUri(uri)) return null
        return DETAIL_PATH_RE.matchEntire(uri.rawPath.orEmpty())?.groupValues?.get(1)
    }

    fun parsePlayHref(rawHref: String): PlayLink? {
        val uri = resolveSiteUri(rawHref) ?: return null
        if (!isSiteUri(uri)) return null
        val match = PLAY_PATH_RE.matchEntire(uri.rawPath.orEmpty()) ?: return null
        return PlayLink(match.groupValues[1], match.groupValues[2], match.groupValues[3])
    }

    fun resolveSiteUri(rawHref: String): URI? {
        val trimmed = rawHref.trim()
        if (trimmed.isEmpty()) return null
        val candidate = when {
            trimmed.startsWith("https://") || trimmed.startsWith("http://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$BASE_URL$trimmed"
            else -> "$BASE_URL/$trimmed"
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

    fun normalizePosterUrl(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val candidate = when {
            trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("http://") -> return ""
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$BASE_URL$trimmed"
            else -> "$BASE_URL/$trimmed"
        }
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return ""
        if (uri.scheme?.lowercase(Locale.ROOT) != "https") return ""
        if (!VodUrlSafetyPolicy.isAllowed(candidate)) return ""
        return candidate
    }

    fun isChallenge(headers: Map<String, String>, body: String): Boolean {
        val mitigated = headers.entries.firstOrNull {
            it.key.equals("cf-mitigated", ignoreCase = true)
        }?.value.orEmpty()
        return mitigated.equals("challenge", ignoreCase = true) ||
            body.contains("Just a moment", ignoreCase = true)
    }

    fun isDigits(value: String): Boolean = value.isNotEmpty() && value.all { it in '0'..'9' }

    fun isPlayFrom(value: String): Boolean = PLAY_FROM_RE.matches(value)

    fun isPositiveIndex(value: String): Boolean = POSITIVE_INDEX_RE.matches(value)

    /** RFC 3986 UTF-8 百分号编码；空格为 %20，斜杠为 %2F。 */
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

    data class PlayLink(
        val workId: String,
        val playFrom: String,
        val index: String,
    )
}
