package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodEpisodeProgress
import com.livetv.android.domain.vod.VodWatchHistoryEntry
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import org.json.JSONArray
import org.json.JSONObject

/**
 * `vod_watch_history_v2` 单键 JSON 编解码。
 *
 * 顶层结构或版本非法时标记只读；单条记录字段非法时跳过该条并保留其余记录。
 */
object VodWatchHistoryJson {

    data class Decoded(
        val entries: List<VodWatchHistoryEntry> = emptyList(),
        val readOnly: Boolean = false,
        val skippedEntries: Int = 0,
        val schemaVersion: Int? = null,
    )

    private class InvalidField : RuntimeException()

    fun decode(raw: String?): Decoded {
        if (raw == null) return Decoded()
        val root = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return Decoded(readOnly = true)
        }
        val versionValue = root.opt("schemaVersion")
        val version = (versionValue as? Number)?.toInt() ?: return Decoded(readOnly = true)
        val readOnly = version != VodWatchHistoryPolicy.SCHEMA_VERSION
        val entriesValue = root.opt("entries")
        if (entriesValue !is JSONArray) return Decoded(readOnly = true, schemaVersion = version)

        var skipped = 0
        val entries = ArrayList<VodWatchHistoryEntry>(entriesValue.length())
        for (index in 0 until entriesValue.length()) {
            val item = entriesValue.opt(index)
            val parsed = (item as? JSONObject)?.let { parseEntryOrNull(it) }
            if (parsed == null) {
                skipped++
            } else {
                entries.add(parsed)
            }
        }
        return Decoded(
            entries = VodWatchHistoryPolicy.limitWorks(entries),
            readOnly = readOnly,
            skippedEntries = skipped,
            schemaVersion = version,
        )
    }

    fun encode(entries: List<VodWatchHistoryEntry>): String {
        val array = JSONArray()
        VodWatchHistoryPolicy.limitWorks(entries).forEach { entry ->
            array.put(encodeEntry(entry))
        }
        return JSONObject()
            .put("schemaVersion", VodWatchHistoryPolicy.SCHEMA_VERSION)
            .put("entries", array)
            .toString()
    }

    fun emptyDocument(): String = JSONObject()
        .put("schemaVersion", VodWatchHistoryPolicy.SCHEMA_VERSION)
        .put("entries", JSONArray())
        .toString()

    private fun encodeEntry(entry: VodWatchHistoryEntry): JSONObject {
        val episodes = JSONArray()
        entry.episodes.take(VodWatchHistoryPolicy.MAX_EPISODES_PER_WORK).forEach { episode ->
            episodes.put(encodeEpisode(episode))
        }
        return JSONObject()
            .put("workKey", entry.workKey)
            .put("originSiteKey", entry.originSiteKey ?: JSONObject.NULL)
            .put("originWorkId", entry.originWorkId ?: JSONObject.NULL)
            .put("title", entry.title)
            .put("posterUrl", entry.posterUrl ?: JSONObject.NULL)
            .put("backdropUrl", entry.backdropUrl ?: JSONObject.NULL)
            .put("titleLogoUrl", entry.titleLogoUrl ?: JSONObject.NULL)
            .put("categoryId", entry.categoryId ?: JSONObject.NULL)
            .put("mediaType", entry.mediaType?.name ?: JSONObject.NULL)
            .put("year", entry.year ?: JSONObject.NULL)
            .put("area", entry.area ?: JSONObject.NULL)
            .put("genres", JSONArray(entry.genres))
            .put("verifiedAliases", JSONArray(entry.verifiedAliases))
            .put("seasonNumber", entry.seasonNumber)
            .put("episodeNumber", entry.episodeNumber)
            .put("episodeName", entry.episodeName ?: JSONObject.NULL)
            .put("positionMs", entry.positionMs ?: JSONObject.NULL)
            .put("durationMs", entry.durationMs ?: JSONObject.NULL)
            .put("completed", entry.completed)
            .put("lastPlayedAt", entry.lastPlayedAt)
            .put("episodes", episodes)
    }

    private fun encodeEpisode(episode: VodEpisodeProgress): JSONObject = JSONObject()
        .put("seasonNumber", episode.seasonNumber)
        .put("episodeNumber", episode.episodeNumber)
        .put("episodeName", episode.episodeName ?: JSONObject.NULL)
        .put("positionMs", episode.positionMs ?: JSONObject.NULL)
        .put("durationMs", episode.durationMs ?: JSONObject.NULL)
        .put("completed", episode.completed)
        .put("lastWatchedAt", episode.lastWatchedAt)

    private fun parseEntryOrNull(obj: JSONObject): VodWatchHistoryEntry? = try {
        parseEntryOrThrow(obj)
    } catch (_: InvalidField) {
        null
    }

    private fun parseEntryOrThrow(obj: JSONObject): VodWatchHistoryEntry {
        val workKey = obj.requiredString("workKey").trim()
        if (workKey.isEmpty() || workKey.contains("://")) throw InvalidField()
        val originSiteKey = obj.nullableString("originSiteKey")
        val originWorkId = obj.nullableString("originWorkId")
        val title = VodWatchHistoryPolicy.titleForStorage(
            obj.requiredString("title"),
            originWorkId ?: workKey,
        )
        val parsedMediaType = when (val mediaType = obj.opt("mediaType")) {
            null, JSONObject.NULL -> null
            is String -> VodCrossSiteMediaType.entries.firstOrNull { it.name.equals(mediaType, true) }
            else -> throw InvalidField()
        }
        val rawSeason = obj.requiredInt("seasonNumber")
        val rawEpisode = obj.requiredInt("episodeNumber")
        if (rawSeason < 0 || rawEpisode < 1) throw InvalidField()
        val normalized = VodWatchHistoryPolicy.normalizeSeasonEpisodes(
            mediaType = parsedMediaType,
            workKey = workKey,
            seasonNumber = rawSeason,
            episodeNumber = rawEpisode,
        )
        val seasonNumber = normalized.first
        val episodeNumber = normalized.second

        val lastPlayedAt = obj.requiredLong("lastPlayedAt")
        val completed = obj.requiredBoolean("completed")
        val positionMs = obj.nullableLong("positionMs")
        if (positionMs != null && positionMs < 0L) throw InvalidField()
        val rawDuration = obj.nullableLong("durationMs")
        if (rawDuration != null && rawDuration < 0L) throw InvalidField()
        val durationMs = rawDuration?.takeIf { it > 0L }
        val effectivePosition = if (completed) null else positionMs?.takeIf { it > 0L }
        val episodeName = obj.nullableString("episodeName")
        val episodesValue = obj.opt("episodes")
        val episodes = when {
            episodesValue == null || episodesValue == JSONObject.NULL -> emptyList()
            episodesValue is JSONArray -> {
                val list = ArrayList<VodEpisodeProgress>(episodesValue.length())
                for (index in 0 until episodesValue.length()) {
                    val item = episodesValue.opt(index) as? JSONObject ?: continue
                    parseEpisode(item)?.let { list.add(it) }
                }
                list
            }
            else -> throw InvalidField()
        }
        val topEpisode = VodEpisodeProgress(
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeName = episodeName,
            positionMs = effectivePosition,
            durationMs = durationMs,
            completed = completed,
            lastWatchedAt = lastPlayedAt,
        )
        val mergedEpisodes = (episodes.filterNot {
            it.seasonNumber == seasonNumber && it.episodeNumber == episodeNumber
        } + topEpisode)
            .sortedWith(
                compareByDescending<VodEpisodeProgress> { it.lastWatchedAt }
                    .thenByDescending { it.seasonNumber }
                    .thenByDescending { it.episodeNumber },
            )
            .take(VodWatchHistoryPolicy.MAX_EPISODES_PER_WORK)

        return VodWatchHistoryEntry(
            workKey = workKey,
            originSiteKey = originSiteKey,
            originWorkId = originWorkId,
            title = title,
            posterUrl = obj.nullableString("posterUrl"),
            backdropUrl = obj.nullableString("backdropUrl"),
            titleLogoUrl = obj.nullableString("titleLogoUrl"),
            categoryId = obj.nullableString("categoryId"),
            mediaType = parsedMediaType,
            year = obj.nullableInt("year"),
            area = obj.nullableString("area"),
            genres = parseStringArray(obj.opt("genres")),
            verifiedAliases = parseStringArray(obj.opt("verifiedAliases")),
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeName = episodeName,
            positionMs = effectivePosition,
            durationMs = durationMs,
            completed = completed,
            lastPlayedAt = lastPlayedAt,
            episodes = mergedEpisodes,
        )
    }

    private fun parseEpisode(obj: JSONObject): VodEpisodeProgress? = try {
        val season = obj.requiredInt("seasonNumber")
        val episode = obj.requiredInt("episodeNumber")
        if (season < 0 || episode < 1) throw InvalidField()
        val lastWatchedAt = obj.requiredLong("lastWatchedAt")
        val completed = obj.requiredBoolean("completed")
        val rawPosition = obj.nullableLong("positionMs")
        if (rawPosition != null && rawPosition < 0L) throw InvalidField()
        val rawDuration = obj.nullableLong("durationMs")
        if (rawDuration != null && rawDuration < 0L) throw InvalidField()
        VodEpisodeProgress(
            seasonNumber = season,
            episodeNumber = episode,
            episodeName = obj.nullableString("episodeName"),
            positionMs = if (completed) null else rawPosition?.takeIf { it > 0L },
            durationMs = rawDuration?.takeIf { it > 0L },
            completed = completed,
            lastWatchedAt = lastWatchedAt,
        )
    } catch (_: InvalidField) {
        null
    }

    private fun parseStringArray(value: Any?): List<String> {
        if (value == null || value == JSONObject.NULL) return emptyList()
        if (value !is JSONArray) throw InvalidField()
        val result = ArrayList<String>(value.length())
        for (index in 0 until value.length()) {
            when (val item = value.opt(index)) {
                is String -> result.add(item)
                JSONObject.NULL -> Unit
                else -> throw InvalidField()
            }
        }
        return result
    }

    private fun JSONObject.requiredString(key: String): String =
        opt(key) as? String ?: throw InvalidField()

    private fun JSONObject.requiredInt(key: String): Int =
        (opt(key) as? Number)?.toInt() ?: throw InvalidField()

    private fun JSONObject.requiredLong(key: String): Long =
        (opt(key) as? Number)?.toLong() ?: throw InvalidField()

    private fun JSONObject.requiredBoolean(key: String): Boolean =
        opt(key) as? Boolean ?: throw InvalidField()

    private fun JSONObject.nullableString(key: String): String? {
        val value = opt(key)
        if (value == null || value == JSONObject.NULL) return null
        return value as? String ?: throw InvalidField()
    }

    private fun JSONObject.nullableInt(key: String): Int? {
        val value = opt(key)
        if (value == null || value == JSONObject.NULL) return null
        return (value as? Number)?.toInt() ?: throw InvalidField()
    }

    private fun JSONObject.nullableLong(key: String): Long? {
        val value = opt(key)
        if (value == null || value == JSONObject.NULL) return null
        return (value as? Number)?.toLong() ?: throw InvalidField()
    }
}
