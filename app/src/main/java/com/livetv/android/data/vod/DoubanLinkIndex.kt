package com.livetv.android.data.vod

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.json.JSONArray
import org.json.JSONObject

/** 豆瓣映射记录状态；负缓存只允许显式业务结果。 */
enum class DoubanLinkStatus {
    LINKED,
    MANUAL,
    NOT_FOUND,
    AMBIGUOUS,
}

/** 独立豆瓣映射与负缓存条目。 */
data class DoubanLinkEntry(
    val workKey: String,
    val status: DoubanLinkStatus,
    val doubanId: String? = null,
    val matchLevel: String? = null,
    val tmdbFingerprint: String,
    val matcherVersion: Int,
    val updatedAtMs: Long,
    val freshUntilMs: Long? = null,
    val staleUntilMs: Long? = null,
)

/**
 * 豆瓣映射与负缓存索引（独立文件 `vod_douban_links.json`，纯 JVM 可测）。
 *
 * - 最大 2000 条，按最近访问时间 LRU 淘汰；
 * - 使用 `LinkedHashMap(accessOrder = true)`，访问会刷新 LRU 顺序；
 * - 落盘采用临时文件 + 原子重命名，读损坏文件降级为空索引；
 * - `MANUAL` 永久有效且不被自动匹配覆盖；
 * - 只有明确的 `NOT_FOUND` / `AMBIGUOUS` 业务结果才允许写负缓存。
 */
class DoubanLinkIndex(
    private val file: File,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private val lock = Any()
    private var loaded = false
    private val entries = LinkedHashMap<String, DoubanLinkEntry>(16, 0.75f, true)

    /** 查询有效记录；负缓存过期或指纹/版本不匹配时提前失效并淘汰旧负缓存。 */
    fun lookup(
        workKey: String,
        tmdbFingerprint: String?,
        matcherVersion: Int,
    ): DoubanLinkEntry? = synchronized(lock) {
        ensureLoadedLocked()
        val entry = entries[workKey] ?: return null
        val now = clockMs()
        val isManual = entry.status == DoubanLinkStatus.MANUAL
        val fingerprintMatches = isManual ||
            tmdbFingerprint == null ||
            entry.tmdbFingerprint == tmdbFingerprint
        val versionMatches = isManual || entry.matcherVersion >= matcherVersion
        if (!fingerprintMatches || !versionMatches) {
            if (entry.isNegative()) {
                entries.remove(workKey)
                persistLocked()
            }
            return null
        }
        if (isExpired(entry, now)) {
            entries.remove(workKey)
            persistLocked()
            return null
        }
        entry
    }

    fun recordLinked(
        workKey: String,
        doubanId: String,
        matchLevel: String,
        tmdbFingerprint: String,
        matcherVersion: Int,
    ): Boolean {
        val now = clockMs()
        return put(
            DoubanLinkEntry(
                workKey = workKey,
                status = DoubanLinkStatus.LINKED,
                doubanId = doubanId,
                matchLevel = matchLevel,
                tmdbFingerprint = tmdbFingerprint,
                matcherVersion = matcherVersion,
                updatedAtMs = now,
                freshUntilMs = now + LINK_FRESH_MS,
                staleUntilMs = now + LINK_STALE_MS,
            ),
        )
    }

    fun recordManual(
        workKey: String,
        doubanId: String,
        tmdbFingerprint: String,
        matcherVersion: Int,
    ): Boolean {
        val now = clockMs()
        return put(
            DoubanLinkEntry(
                workKey = workKey,
                status = DoubanLinkStatus.MANUAL,
                doubanId = doubanId,
                matchLevel = "MANUAL",
                tmdbFingerprint = tmdbFingerprint,
                matcherVersion = matcherVersion,
                updatedAtMs = now,
                freshUntilMs = null,
                staleUntilMs = null,
            ),
        )
    }

    fun recordNotFound(
        workKey: String,
        tmdbFingerprint: String,
        matcherVersion: Int,
        releaseDate: String?,
    ): Boolean {
        val now = clockMs()
        val freshMs = if (isRecentRelease(releaseDate)) NOT_FOUND_NEW_FRESH_MS else NOT_FOUND_OLD_FRESH_MS
        return put(
            DoubanLinkEntry(
                workKey = workKey,
                status = DoubanLinkStatus.NOT_FOUND,
                doubanId = null,
                matchLevel = null,
                tmdbFingerprint = tmdbFingerprint,
                matcherVersion = matcherVersion,
                updatedAtMs = now,
                freshUntilMs = now + freshMs,
                staleUntilMs = null,
            ),
        )
    }

    fun recordAmbiguous(
        workKey: String,
        tmdbFingerprint: String,
        matcherVersion: Int,
    ): Boolean {
        val now = clockMs()
        return put(
            DoubanLinkEntry(
                workKey = workKey,
                status = DoubanLinkStatus.AMBIGUOUS,
                doubanId = null,
                matchLevel = null,
                tmdbFingerprint = tmdbFingerprint,
                matcherVersion = matcherVersion,
                updatedAtMs = now,
                freshUntilMs = now + AMBIGUOUS_FRESH_MS,
                staleUntilMs = null,
            ),
        )
    }

    /** 写入条目；已存在 MANUAL 时，自动匹配结果不得覆盖。 */
    fun put(entry: DoubanLinkEntry): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        val existing = entries[entry.workKey]
        if (existing?.status == DoubanLinkStatus.MANUAL && entry.status != DoubanLinkStatus.MANUAL) {
            return false
        }
        entries.remove(entry.workKey)
        entries[entry.workKey] = entry
        trimLocked()
        persistLocked()
    }

    /** 批量写入并统一裁剪/落盘，供导入与批量回填使用。 */
    fun putAll(newEntries: List<DoubanLinkEntry>): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        if (newEntries.isEmpty()) return true
        newEntries.forEach { entry ->
            val existing = entries[entry.workKey]
            if (existing?.status == DoubanLinkStatus.MANUAL && entry.status != DoubanLinkStatus.MANUAL) {
                return@forEach
            }
            entries.remove(entry.workKey)
            entries[entry.workKey] = entry
        }
        trimLocked()
        persistLocked()
    }

    /** 404 仅失效对应 LINKED 映射；MANUAL 与负缓存不受影响。 */
    fun invalidateLinked(workKey: String, doubanId: String? = null): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        val entry = entries[workKey] ?: return false
        if (entry.status != DoubanLinkStatus.LINKED) return false
        if (doubanId != null && entry.doubanId != doubanId) return false
        entries.remove(workKey)
        persistLocked()
    }

    fun remove(workKey: String): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        val removed = entries.remove(workKey) != null
        if (removed) persistLocked()
        removed
    }

    fun clear(): Boolean = synchronized(lock) {
        ensureLoadedLocked()
        entries.clear()
        persistLocked()
    }

    fun snapshot(): List<DoubanLinkEntry> = synchronized(lock) {
        ensureLoadedLocked()
        entries.values.toList()
    }

    /** 仅判断记录当前是否仍处于 Fresh 窗口；MANUAL 恒为 Fresh。 */
    fun isFresh(entry: DoubanLinkEntry): Boolean {
        val now = clockMs()
        return when (entry.status) {
            DoubanLinkStatus.MANUAL -> true
            DoubanLinkStatus.LINKED,
            DoubanLinkStatus.NOT_FOUND,
            DoubanLinkStatus.AMBIGUOUS -> entry.freshUntilMs?.let { now <= it } ?: false
        }
    }

    fun size(): Int = synchronized(lock) {
        ensureLoadedLocked()
        entries.size
    }

    /** 首映/首播在 90 天内、尚未上映或日期缺失均视为新片。 */
    fun isRecentRelease(releaseDate: String?): Boolean {
        if (releaseDate.isNullOrBlank()) return true
        val date = runCatching {
            LocalDate.parse(releaseDate.trim().take(10))
        }.getOrNull()
        val today = Instant.ofEpochMilli(clockMs()).atZone(ZoneOffset.UTC).toLocalDate()
        if (date == null) {
            val year = releaseDate.trim().take(4).toIntOrNull() ?: return true
            return year >= today.year
        }
        return !date.isBefore(today.minusDays(NEW_RELEASE_WINDOW_DAYS))
    }

    private fun isExpired(entry: DoubanLinkEntry, now: Long): Boolean = when (entry.status) {
        DoubanLinkStatus.MANUAL -> false
        DoubanLinkStatus.LINKED -> entry.staleUntilMs?.let { now > it } ?: true
        DoubanLinkStatus.NOT_FOUND,
        DoubanLinkStatus.AMBIGUOUS -> entry.freshUntilMs?.let { now > it } ?: true
    }

    private fun DoubanLinkEntry.isNegative(): Boolean =
        status == DoubanLinkStatus.NOT_FOUND || status == DoubanLinkStatus.AMBIGUOUS

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (text.isNullOrBlank()) return
        val root = runCatching { JSONObject(text) }.getOrNull()
        if (root == null || root.optInt("schemaVersion", -1) != SCHEMA_VERSION) {
            runCatching { file.delete() }
            return
        }
        val array = root.optJSONArray("entries") ?: run {
            runCatching { file.delete() }
            return
        }
        entries.clear()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val entry = parseEntry(obj) ?: continue
            entries[entry.workKey] = entry
        }
        trimLocked()
    }

    private fun parseEntry(obj: JSONObject): DoubanLinkEntry? {
        val workKey = obj.optCleanString("workKey") ?: return null
        val status = obj.optCleanString("status")
            ?.let { raw -> runCatching { DoubanLinkStatus.valueOf(raw) }.getOrNull() }
            ?: return null
        val tmdbFingerprint = obj.optCleanString("tmdbFingerprint") ?: return null
        val matcherVersion = obj.optInt("matcherVersion", -1)
        if (matcherVersion < 0) return null
        val updatedAtMs = obj.optLong("updatedAtMs", -1L)
        if (updatedAtMs < 0L) return null
        return DoubanLinkEntry(
            workKey = workKey,
            status = status,
            doubanId = obj.optCleanString("doubanId"),
            matchLevel = obj.optCleanString("matchLevel"),
            tmdbFingerprint = tmdbFingerprint,
            matcherVersion = matcherVersion,
            updatedAtMs = updatedAtMs,
            freshUntilMs = obj.optNullableLong("freshUntilMs"),
            staleUntilMs = obj.optNullableLong("staleUntilMs"),
        )
    }

    private fun encodeEntry(entry: DoubanLinkEntry): JSONObject = JSONObject().apply {
        put("workKey", entry.workKey)
        put("status", entry.status.name)
        put("doubanId", entry.doubanId ?: JSONObject.NULL)
        put("matchLevel", entry.matchLevel ?: JSONObject.NULL)
        put("tmdbFingerprint", entry.tmdbFingerprint)
        put("matcherVersion", entry.matcherVersion)
        put("updatedAtMs", entry.updatedAtMs)
        put("freshUntilMs", entry.freshUntilMs ?: JSONObject.NULL)
        put("staleUntilMs", entry.staleUntilMs ?: JSONObject.NULL)
    }

    private fun persistLocked(): Boolean {
        val parent = file.absoluteFile.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) return false
        val array = JSONArray()
        entries.values.forEach { array.put(encodeEntry(it)) }
        val root = JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("entries", array)
        }
        val tmp = File(parent, "${file.name}.tmp${System.nanoTime()}")
        return try {
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (tmp.renameTo(file)) {
                true
            } else {
                tmp.delete()
                false
            }
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    private fun trimLocked() {
        while (entries.size > maxEntries) {
            val eldest = entries.entries.firstOrNull()?.key ?: break
            entries.remove(eldest)
        }
    }

    private fun JSONObject.optNullableLong(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key)
        return when (value) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull()
            else -> null
        }
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = optString(key, "").trim()
        return value.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    companion object {
        const val FILE_NAME: String = "vod_douban_links.json"
        const val SCHEMA_VERSION: Int = 1
        const val MAX_ENTRIES: Int = 2000
        const val CURRENT_MATCHER_VERSION: Int = 1
        const val NEW_RELEASE_WINDOW_DAYS: Long = 90L

        const val HOUR_MS: Long = 60L * 60L * 1000L
        const val DAY_MS: Long = 24L * HOUR_MS

        const val LINK_FRESH_MS: Long = 30L * DAY_MS
        const val LINK_STALE_MS: Long = 90L * DAY_MS
        const val NOT_FOUND_NEW_FRESH_MS: Long = 48L * HOUR_MS
        const val NOT_FOUND_OLD_FRESH_MS: Long = 14L * DAY_MS
        const val AMBIGUOUS_FRESH_MS: Long = 14L * DAY_MS
    }
}
