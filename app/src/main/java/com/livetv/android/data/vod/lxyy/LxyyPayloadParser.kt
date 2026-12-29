package com.livetv.android.data.vod.lxyy

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal sealed interface LxyyParseResult<out T> {
    data class Success<T>(val value: T, val partial: Boolean) : LxyyParseResult<T>
    data class Invalid(val detailCode: String = "parse_error") : LxyyParseResult<Nothing>
    data class Rejected(val detailCode: String) : LxyyParseResult<Nothing>
}

internal data class LxyySearchRow(
    val source: String,
    val upstreamId: String,
    val rawTitle: String,
    val year: Int?,
    val area: String,
    val typeRaw: String,
    val posterUrl: String,
    val remarks: String,
    val sourceName: String,
)

internal data class LxyySearchGroup(
    val key: LxyyWorkKey,
    val workId: String,
    val rows: List<LxyySearchRow>,
) {
    fun orderedRows(): List<LxyySearchRow> {
        val direct = LxyyProtocol.DIRECT_SOURCES.flatMap { source -> rows.filter { it.source == source } }
        val other = rows.filter { it.source !in LxyyProtocol.DIRECT_SOURCES }
        return direct + other
    }

    fun usableRows(): List<LxyySearchRow> = LxyyProtocol.DIRECT_SOURCES.mapNotNull { source ->
        val sourceRows = rows.filter { it.source == source }
        if (sourceRows.map { it.upstreamId }.distinct().size == 1) sourceRows.firstOrNull() else null
    }

    fun isVisible(): Boolean = usableRows().isNotEmpty()
}

internal data class LxyyEpisode(
    val name: String,
    val url: String,
)

internal data class LxyyEpisodeGroup(
    val group: String,
    val episodes: List<LxyyEpisode>,
    val hadEpisodeEntries: Boolean,
    val hadDirectHlsEntry: Boolean,
    val nonHlsNames: Set<String> = emptySet(),
)

internal data class LxyyDetailRow(
    val source: String,
    val upstreamId: String,
    val name: String,
    val posterUrl: String,
    val area: String?,
    val typeRaw: String,
    val year: Int?,
    val remarks: String,
    val sourceName: String,
    val synopsis: String,
    val groups: List<LxyyEpisodeGroup>,
)

/** lxyy JSON 信封、搜索聚合与详情结构的纯解析器。 */
internal object LxyyPayloadParser {
    fun parseSearch(body: String): LxyyParseResult<List<LxyySearchGroup>> {
        val envelope = when (val parsed = parseEnvelope(body)) {
            is LxyyParseResult.Invalid -> return parsed
            is LxyyParseResult.Rejected -> return parsed
            is LxyyParseResult.Success -> parsed
        }
        val json = envelope.value
        val partial = envelope.partial
        val parsed = try {
            val results = json.opt("results")
            if (results !is JSONArray) throw LxyyParseFailure()
            val rows = ArrayList<LxyySearchRow>()
            for (index in 0 until results.length()) {
                val item = results.opt(index)
                if (item !is JSONObject) throw LxyyParseFailure()
                parseSearchRow(item)?.let { rows.add(it) }
            }
            aggregateSearchRows(rows)
        } catch (_: LxyyParseFailure) {
            return LxyyParseResult.Invalid()
        }
        return LxyyParseResult.Success(parsed, partial)
    }

    fun parseDetails(body: String, isMovie: Boolean): LxyyParseResult<List<LxyyDetailRow>> {
        val envelope = when (val parsed = parseEnvelope(body)) {
            is LxyyParseResult.Invalid -> return parsed
            is LxyyParseResult.Rejected -> return parsed
            is LxyyParseResult.Success -> parsed
        }
        val json = envelope.value
        val partial = envelope.partial
        val rows = try {
            val details = json.opt("details")
            if (details !is JSONArray) throw LxyyParseFailure()
            val parsed = ArrayList<LxyyDetailRow>()
            for (index in 0 until details.length()) {
                val item = details.opt(index)
                if (item !is JSONObject) throw LxyyParseFailure()
                parseDetailRow(item, isMovie)?.let { parsed.add(it) }
            }
            parsed
        } catch (_: LxyyParseFailure) {
            return LxyyParseResult.Invalid()
        }
        return LxyyParseResult.Success(rows, partial)
    }

    private fun parseEnvelope(body: String): LxyyParseResult<JSONObject> {
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            return LxyyParseResult.Invalid()
        }
        return try {
            val success = json.opt("success")
            if (success !is Boolean) throw LxyyParseFailure()
            val partial = when (val raw = json.opt("partial")) {
                null, JSONObject.NULL -> false
                is Boolean -> raw
                else -> throw LxyyParseFailure()
            }
            val captcha = when (val raw = json.opt("need_captcha")) {
                null, JSONObject.NULL -> false
                is Boolean -> raw
                else -> throw LxyyParseFailure()
            }
            when {
                captcha -> LxyyParseResult.Rejected("need_captcha")
                !success -> LxyyParseResult.Rejected("upstream_rejected")
                else -> LxyyParseResult.Success(json, partial)
            }
        } catch (_: LxyyParseFailure) {
            LxyyParseResult.Invalid()
        }
    }

    private fun parseSearchRow(item: JSONObject): LxyySearchRow? {
        val source = item.requiredString("source")?.trim().orEmpty()
        val upstreamId = item.idString("id")?.trim().orEmpty()
        val title = item.requiredString("name")?.trim().orEmpty()
        if (source.isEmpty() || upstreamId.isEmpty()) throw LxyyParseFailure()
        if (title.isEmpty()) return null
        val normalizedTitle = LxyyProtocol.titleIdentity(title).normalizedTitle
        if (normalizedTitle.isEmpty()) return null
        return LxyySearchRow(
            source = source,
            upstreamId = upstreamId,
            rawTitle = title,
            year = item.yearValue("year"),
            area = item.optionalString("area").orEmpty().trim(),
            typeRaw = item.optionalString("type").orEmpty().trim(),
            posterUrl = item.optionalString("pic").orEmpty(),
            remarks = item.optionalString("remarks").orEmpty().trim(),
            sourceName = item.optionalString("source_name").orEmpty().trim(),
        )
    }

    private fun parseDetailRow(item: JSONObject, isMovie: Boolean): LxyyDetailRow? {
        val source = item.requiredString("source")?.trim().orEmpty()
        val upstreamId = item.idString("id")?.trim().orEmpty()
        val name = item.requiredString("name")?.trim().orEmpty()
        if (source.isEmpty() || upstreamId.isEmpty()) throw LxyyParseFailure()
        if (name.isEmpty()) return null
        val episodes = item.opt("episodes")
        if (episodes !is JSONArray) throw LxyyParseFailure()
        val typeRaw = item.optionalString("type").orEmpty().trim()
        val year = item.yearValue("year")
        val groups = parseGroups(episodes, isMovie)
        return LxyyDetailRow(
            source = source,
            upstreamId = upstreamId,
            name = name,
            posterUrl = LxyyProtocol.normalizePosterUrl(item.optionalString("pic").orEmpty()).orEmpty(),
            area = item.optionalString("area")?.trim()?.takeIf { it.isNotEmpty() },
            typeRaw = typeRaw,
            year = year,
            remarks = item.optionalString("remarks").orEmpty().trim(),
            sourceName = item.optionalString("source_name").orEmpty().trim(),
            synopsis = item.optionalString("content").orEmpty().trim(),
            groups = groups,
        )
    }

    private fun parseGroups(episodes: JSONArray, isMovie: Boolean): List<LxyyEpisodeGroup> {
        val groups = ArrayList<LxyyEpisodeGroup>()
        for (index in 0 until episodes.length()) {
            val groupItem = episodes.opt(index)
            if (groupItem !is JSONObject) continue
            val groupName = (groupItem.opt("group") as? String)?.trim().orEmpty()
            if (groupName.isEmpty()) continue
            val rawEpisodes = groupItem.opt("episodes")
            if (rawEpisodes !is JSONArray) continue
            val candidates = ArrayList<LxyyEpisode>()
            val nonHlsNames = LinkedHashSet<String>()
            for (episodeIndex in 0 until rawEpisodes.length()) {
                val episode = rawEpisodes.opt(episodeIndex)
                if (episode !is JSONObject) continue
                val rawName = episode.opt("name") as? String ?: continue
                val rawUrl = episode.opt("url") as? String ?: continue
                val name = LxyyProtocol.normalizeEpisodeName(rawName)
                val url = rawUrl.trim()
                if (name.isEmpty()) continue
                if (!LxyyProtocol.isDirectHttpsHls(url)) {
                    nonHlsNames.add(name)
                    continue
                }
                candidates.add(LxyyEpisode(name, url))
            }
            val hadDirectHlsEntry = candidates.isNotEmpty()
            val counts = candidates.groupingBy { it.name }.eachCount()
            val unique = candidates.filter { counts[it.name] == 1 }
            val kept = if (isMovie) unique.take(1) else unique
            groups.add(
                LxyyEpisodeGroup(
                    group = groupName,
                    episodes = kept,
                    hadEpisodeEntries = rawEpisodes.length() > 0,
                    hadDirectHlsEntry = hadDirectHlsEntry,
                    nonHlsNames = nonHlsNames,
                ),
            )
        }
        return groups
    }

    private fun aggregateSearchRows(rows: List<LxyySearchRow>): List<LxyySearchGroup> {
        val baseGroups = LinkedHashMap<BaseKey, MutableList<BaseRow>>()
        for (row in rows) {
            val identity = LxyyProtocol.titleIdentity(row.rawTitle)
            if (identity.normalizedTitle.isEmpty()) continue
            val baseKey = BaseKey(identity.normalizedTitle, row.year, identity.season, identity.markers)
            baseGroups.getOrPut(baseKey) { ArrayList() }.add(
                BaseRow(row, LxyyProtocol.mediaType(row.typeRaw)),
            )
        }

        val out = ArrayList<LxyySearchGroup>()
        val merged = LinkedHashMap<LxyyWorkKey, MutableList<LxyySearchRow>>()
        for ((baseKey, baseRows) in baseGroups) {
            val hasMovie = baseRows.any { it.mediaType == LxyyMediaType.MOVIE }
            val hasSeries = baseRows.any { it.mediaType == LxyyMediaType.SERIES }
            for (entry in baseRows) {
                val assigned = when {
                    entry.mediaType != LxyyMediaType.UNKNOWN -> entry.mediaType
                    hasMovie && !hasSeries -> LxyyMediaType.MOVIE
                    hasSeries && !hasMovie -> LxyyMediaType.SERIES
                    else -> LxyyMediaType.UNKNOWN
                }
                val key = LxyyWorkKey(
                    normalizedTitle = baseKey.normalizedTitle,
                    year = baseKey.year,
                    mediaType = assigned,
                    season = baseKey.season,
                    markers = baseKey.markers,
                )
                LxyyProtocol.encodeWorkId(key) ?: continue
                merged.getOrPut(key) { ArrayList() }.add(entry.row)
            }
        }

        for ((key, groupRows) in merged) {
            val workId = LxyyProtocol.encodeWorkId(key) ?: continue
            val group = LxyySearchGroup(key, workId, groupRows)
            if (groupRows.isNotEmpty()) out.add(group)
        }
        return out
    }

    private fun JSONObject.requiredString(key: String): String? {
        val value = opt(key)
        return when (value) {
            is String -> value
            else -> throw LxyyParseFailure()
        }
    }

    private fun JSONObject.optionalString(key: String): String? {
        val value = opt(key)
        return when (value) {
            null, JSONObject.NULL -> null
            is String -> value
            else -> throw LxyyParseFailure()
        }
    }

    private fun JSONObject.idString(key: String): String? {
        val value = opt(key)
        return when (value) {
            is String -> value
            is Number -> value.toString()
            else -> throw LxyyParseFailure()
        }
    }

    private fun JSONObject.yearValue(key: String): Int? {
        val value = opt(key)
        return when (value) {
            null, JSONObject.NULL -> null
            is String -> LxyyProtocol.parseYear(value)
            is Number -> {
                val asLong = value.toLong()
                if (value.toDouble() != asLong.toDouble()) throw LxyyParseFailure()
                LxyyProtocol.parseYear(asLong.toString())
            }
            else -> throw LxyyParseFailure()
        }
    }

    private data class BaseKey(
        val normalizedTitle: String,
        val year: Int?,
        val season: Int?,
        val markers: Set<String>,
    )

    private data class BaseRow(
        val row: LxyySearchRow,
        val mediaType: LxyyMediaType,
    )

    private class LxyyParseFailure : RuntimeException()
}
