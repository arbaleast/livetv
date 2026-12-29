package com.livetv.android.data.vod.lxyy

import com.livetv.android.domain.vod.VodCrossSiteMatcher
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.net.URI
import java.text.Normalizer
import java.util.Base64
import java.util.Locale

enum class LxyyMediaType(val code: String) {
    UNKNOWN("u"),
    MOVIE("m"),
    SERIES("t"),
}

data class LxyyWorkKey(
    val normalizedTitle: String,
    val year: Int?,
    val mediaType: LxyyMediaType,
    val season: Int?,
    val markers: Set<String>,
)

data class LxyySourceKey(
    val source: String,
    val group: String,
    val upstreamId: String,
)

data class LxyyEpisodeKey(
    val source: String,
    val group: String,
    val normalizedName: String,
)

/** lxyy 纯协议与可逆标识实现。 */
object LxyyProtocol {
    const val SITE_KEY: String = "lxyy"
    const val SITE_HOST: String = "tv.lxyy.club"
    const val NORMALIZED_HOST: String = "https://tv.lxyy.club"
    const val API_PATH: String = "/api/proxy.php"

    val DIRECT_SOURCES: List<String> = listOf("mj", "360zy", "ik", "md")
    val EXCLUDED_SOURCES: Set<String> = setOf("qilin", "fy", "jlplayer", "jl", "dytt")
    private val MARKER_CODES: Set<String> = setOf("DC", "EX", "UC", "PR", "TC", "SPL", "REC", "MOV", "OVA", "SP")
    private val MARKER_BY_KEY: Map<String, String> = mapOf(
        "DIRECTOR_CUT" to "DC",
        "EXTENDED" to "EX",
        "UNCUT" to "UC",
        "PREVIEW" to "PR",
        "TC" to "TC",
        "SPECIAL" to "SPL",
        "RECAP" to "REC",
        "THEATRICAL" to "MOV",
        "OVA" to "OVA",
        "SP" to "SP",
    )
    private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val YEAR_REGEX = Regex("^\\d{4}$")
    private val YEAR_RANGE_REGEX = Regex("^([0-9]{4})\\s*[-–—~～]\\s*([0-9]{4})?$")
    private val SEASON_REGEX = Regex("^s(\\d+)$")
    private val EPISODE_SEASON_SPLIT = Regex("[\\s\\u00A0\\u3000]+")
    private val TC_PATTERN = Regex("(?<![A-Za-z])TC(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val OVA_PATTERN = Regex("(?<![A-Za-z])OVA(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val SP_PATTERN = Regex("(?<![A-Za-z])SP(?![A-Za-z])", RegexOption.IGNORE_CASE)
    private val SEASON_PATTERN = Regex(
        "(?i)(?<![A-Za-z])S\\s*(\\d{1,2})(?!\\d)|第\\s*([0-9零一二两三四五六七八九十百]+)\\s*季|" +
            "(?<![A-Za-z])Season\\s*(\\d{1,2})(?!\\d)",
    )
    private val SPECIAL_MARKER_PATTERNS: List<Regex> = listOf(
        Regex("导演剪辑版"),
        Regex("加长版"),
        Regex("未删减"),
        Regex("抢先版"),
        TC_PATTERN,
        Regex("特别篇"),
        Regex("总集篇"),
        Regex("剧场版"),
        OVA_PATTERN,
        SP_PATTERN,
    )

    fun isDirectSource(source: String): Boolean = source in DIRECT_SOURCES

    fun mediaType(rawType: String?): LxyyMediaType {
        val text = rawType?.trim().orEmpty()
        if (text.isEmpty()) return LxyyMediaType.UNKNOWN
        val seriesHints = listOf("剧", "综艺", "国综", "日综", "韩综", "港综", "台综", "动漫", "动画", "番剧")
        if (seriesHints.any { text.contains(it) }) return LxyyMediaType.SERIES
        if (text.contains("电影") || text.endsWith("片")) return LxyyMediaType.MOVIE
        return LxyyMediaType.UNKNOWN
    }

    fun parseYear(raw: String?): Int? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val startText: String
        val endText: String?
        if (YEAR_REGEX.matches(text)) {
            startText = text
            endText = null
        } else {
            val match = YEAR_RANGE_REGEX.matchEntire(text) ?: return null
            startText = match.groupValues[1]
            endText = match.groupValues[2].takeIf { it.isNotEmpty() }
        }
        val start = startText.toIntOrNull()?.takeIf { it in MIN_YEAR..MAX_YEAR } ?: return null
        if (endText != null) {
            val end = endText.toIntOrNull()?.takeIf { it in MIN_YEAR..MAX_YEAR } ?: return null
            if (end < start) return null
        }
        return start
    }

    fun titleIdentity(rawTitle: String): TitleIdentity {
        val normalized = Normalizer.normalize(rawTitle, Normalizer.Form.NFKC)
        val markers = specialMarkers(normalized).mapNotNull { MARKER_BY_KEY[it] }.toSet()
        val season = seasonMarkers(normalized).singleOrNull()
        var stripped = normalized
        SPECIAL_MARKER_PATTERNS.forEach { stripped = it.replace(stripped, " ") }
        SEASON_PATTERN.replace(stripped, " ").let { stripped = it }
        return TitleIdentity(
            normalizedTitle = VodCrossSiteMatcher.normalizeTitle(stripped),
            season = season,
            markers = markers,
        )
    }

    fun workKey(rawTitle: String, year: Int?, rawType: String?): LxyyWorkKey {
        val identity = titleIdentity(rawTitle)
        return LxyyWorkKey(
            normalizedTitle = identity.normalizedTitle,
            year = year,
            mediaType = mediaType(rawType),
            season = identity.season,
            markers = identity.markers,
        )
    }

    fun encodeWorkId(key: LxyyWorkKey): String? {
        val titleBytes = key.normalizedTitle.toByteArray(Charsets.UTF_8)
        if (key.normalizedTitle.isEmpty() || titleBytes.size > 300) return null
        if (key.markers.any { it !in MARKER_CODES }) return null
        val titlePart = encodeBase64Url(key.normalizedTitle) ?: return null
        val yearPart = key.year?.toString() ?: "n"
        if (key.year != null &&
            (key.year !in MIN_YEAR..MAX_YEAR || !YEAR_REGEX.matches(yearPart))
        ) {
            return null
        }
        val seasonPart = key.season?.let { "s$it" } ?: "sx"
        val markerPart = if (key.markers.isEmpty()) "0" else key.markers.sorted().joinToString("-")
        val value = "lxyy-1.$titlePart.$yearPart.${key.mediaType.code}.$seasonPart.$markerPart"
        if (value.length > 512 || !SAFE_ID_REGEX.matches(value)) return null
        return value
    }

    fun decodeWorkId(value: String): LxyyWorkKey? {
        if (value.length > 512 || !SAFE_ID_REGEX.matches(value)) return null
        val parts = value.split('.')
        if (parts.size != 6 || parts[0] != "lxyy-1") return null
        val title = decodeBase64Url(parts[1]) ?: return null
        if (title.isEmpty() || title.toByteArray(Charsets.UTF_8).size > 300) return null
        if (title != VodCrossSiteMatcher.normalizeTitle(title)) return null
        val year = if (parts[2] == "n") {
            null
        } else {
            if (!YEAR_REGEX.matches(parts[2])) return null
            parseYear(parts[2]) ?: return null
        }
        val mediaType = LxyyMediaType.entries.firstOrNull { it.code == parts[3] } ?: return null
        val season = if (parts[4] == "sx") {
            null
        } else {
            val match = SEASON_REGEX.matchEntire(parts[4]) ?: return null
            match.groupValues[1].toIntOrNull() ?: return null
        }
        val markers = if (parts[5] == "0") {
            emptySet()
        } else {
            val codes = parts[5].split('-')
            if (codes.any { it !in MARKER_CODES } ||
                codes != codes.sorted() ||
                codes.toSet().size != codes.size
            ) {
                return null
            }
            codes.toSet()
        }
        return LxyyWorkKey(title, year, mediaType, season, markers)
    }

    fun encodeSourceId(source: String, group: String, upstreamId: String): String? {
        if (source.isBlank() || group.isBlank() || upstreamId.isBlank()) return null
        val a = encodeBase64Url(source) ?: return null
        val b = encodeBase64Url(group) ?: return null
        val c = encodeBase64Url(upstreamId) ?: return null
        val value = "s-1.$a.$b.$c"
        if (value.length > 256 || !SAFE_ID_REGEX.matches(value)) return null
        return value
    }

    fun decodeSourceId(value: String): LxyySourceKey? {
        if (value.length > 256 || !SAFE_ID_REGEX.matches(value)) return null
        val parts = value.split('.')
        if (parts.size != 4 || parts[0] != "s-1") return null
        val source = decodeBase64Url(parts[1]) ?: return null
        val group = decodeBase64Url(parts[2]) ?: return null
        val upstreamId = decodeBase64Url(parts[3]) ?: return null
        if (source.isBlank() || group.isBlank() || upstreamId.isBlank()) return null
        return LxyySourceKey(source, group, upstreamId)
    }

    fun encodeEpisodeId(source: String, group: String, episodeName: String): String? {
        val normalized = normalizeEpisodeName(episodeName)
        if (source.isBlank() || group.isBlank() || normalized.isEmpty()) return null
        val a = encodeBase64Url(source) ?: return null
        val b = encodeBase64Url(group) ?: return null
        val c = encodeBase64Url(normalized) ?: return null
        val value = "e-1.$a.$b.$c"
        if (value.length > 192 || !SAFE_ID_REGEX.matches(value)) return null
        return value
    }

    fun decodeEpisodeId(value: String): LxyyEpisodeKey? {
        if (value.length > 192 || !SAFE_ID_REGEX.matches(value)) return null
        val parts = value.split('.')
        if (parts.size != 4 || parts[0] != "e-1") return null
        val source = decodeBase64Url(parts[1]) ?: return null
        val group = decodeBase64Url(parts[2]) ?: return null
        val name = decodeBase64Url(parts[3]) ?: return null
        if (source.isBlank() || group.isBlank() || name.isEmpty()) return null
        if (name != normalizeEpisodeName(name)) return null
        return LxyyEpisodeKey(source, group, name)
    }

    fun normalizeEpisodeName(raw: String): String =
        raw.replace(EPISODE_SEASON_SPLIT, " ").trim()

    fun searchUrl(query: String, page: Int): String? {
        if (page < 1 || query.isBlank()) return null
        val encoded = percentEncodeUtf8(query.trim())
        return "$NORMALIZED_HOST$API_PATH?action=search&wd=$encoded&page=$page"
    }

    fun detailUrl(source: String, upstreamId: String): String? {
        if (source !in DIRECT_SOURCES || upstreamId.isBlank()) return null
        val encodedSource = percentEncodeUtf8(source)
        val encodedId = percentEncodeUtf8(upstreamId)
        return "$NORMALIZED_HOST$API_PATH?action=detail&source=$encodedSource&id=$encodedId"
    }

    fun isChallenge(headers: Map<String, String>, body: String): Boolean {
        val challenged = headers.entries.any { (key, value) ->
            key.equals("cf-mitigated", ignoreCase = true) && value.equals("challenge", ignoreCase = true)
        }
        return challenged || body.contains("Just a moment", ignoreCase = false)
    }

    fun isDirectHttpsHls(rawUrl: String): Boolean {
        val url = rawUrl.trim()
        if (!VodUrlSafetyPolicy.isAllowed(url)) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase(Locale.ROOT) != "https") return false
        return uri.path.orEmpty().endsWith(".m3u8", ignoreCase = true)
    }

    fun normalizePosterUrl(raw: String): String? {
        val url = raw.trim()
        if (!VodUrlSafetyPolicy.isAllowed(url)) return null
        return url
    }

    fun percentEncodeUtf8(raw: String): String {
        val bytes = raw.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size * 3)
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            val ch = value.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.' || ch == '~') {
                out.append(ch)
            } else {
                out.append('%')
                out.append("0123456789ABCDEF"[value ushr 4])
                out.append("0123456789ABCDEF"[value and 0x0f])
            }
        }
        return out.toString()
    }

    private fun encodeBase64Url(raw: String): String? {
        if (raw.isEmpty()) return null
        return runCatching {
            Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun decodeBase64Url(raw: String): String? {
        if (raw.isEmpty() || raw.contains('=') || !Regex("^[A-Za-z0-9_-]+$").matches(raw)) return null
        return runCatching {
            val bytes = Base64.getUrlDecoder().decode(raw)
            if (bytes.isEmpty()) return null
            val text = String(bytes, Charsets.UTF_8)
            if (!text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) return null
            val canonical = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            if (canonical != raw) return null
            text
        }.getOrNull()
    }

    private fun specialMarkers(value: String): Set<String> {
        return buildSet {
            if ("导演剪辑版" in value) add("DIRECTOR_CUT")
            if ("加长版" in value) add("EXTENDED")
            if ("未删减" in value) add("UNCUT")
            if ("抢先版" in value) add("PREVIEW")
            if (TC_PATTERN.containsMatchIn(value)) add("TC")
            if ("特别篇" in value) add("SPECIAL")
            if ("总集篇" in value) add("RECAP")
            if ("剧场版" in value) add("THEATRICAL")
            if (OVA_PATTERN.containsMatchIn(value)) add("OVA")
            if (SP_PATTERN.containsMatchIn(value)) add("SP")
        }
    }

    private fun seasonMarkers(value: String): List<Int> =
        SEASON_PATTERN.findAll(value)
            .mapNotNull { match ->
                val raw = match.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: return@mapNotNull null
                raw.toIntOrNull() ?: parseChineseNumber(raw)
            }
            .distinct()
            .toList()

    private fun parseChineseNumber(raw: String): Int? {
        if (raw.isEmpty()) return null
        if (raw.all { it.isDigit() }) return raw.toIntOrNull()
        val digits = mapOf(
            '零' to 0,
            '一' to 1,
            '二' to 2,
            '两' to 2,
            '三' to 3,
            '四' to 4,
            '五' to 5,
            '六' to 6,
            '七' to 7,
            '八' to 8,
            '九' to 9,
        )
        val tenIndex = raw.indexOf('十')
        if (tenIndex >= 0) {
            val tens = if (tenIndex == 0) 1 else digits[raw[tenIndex - 1]] ?: return null
            val ones = if (tenIndex == raw.lastIndex) 0 else digits[raw[tenIndex + 1]] ?: return null
            return tens * 10 + ones
        }
        return if (raw.length == 1) digits[raw[0]] else null
    }

    data class TitleIdentity(
        val normalizedTitle: String,
        val season: Int?,
        val markers: Set<String>,
    )

    private const val MIN_YEAR = 1900
    private const val MAX_YEAR = 2100
}
