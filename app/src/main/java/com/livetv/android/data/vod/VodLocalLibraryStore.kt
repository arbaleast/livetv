package com.livetv.android.data.vod

import android.content.Context
import android.content.SharedPreferences

/** 零账号本地收藏记录（仅保存无凭据逻辑键与时间戳）。 */
data class VodLocalFavorite(
    val workId: String,
    val updatedAt: Long,
) {
    init {
        require(workId.isNotBlank()) { "workId must not be blank" }
    }
}

/** 零账号本地观看历史记录（仅保存逻辑定位键与毫秒进度，严禁落盘流地址或凭据）。 */
data class VodLocalWatchHistory(
    val workId: String,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val positionMs: Long,
    val updatedAt: Long,
) {
    init {
        require(workId.isNotBlank()) { "workId must not be blank" }
        require(seasonNumber >= 0) { "seasonNumber must be >= 0" }
        require(episodeNumber >= 1) { "episodeNumber must be >= 1" }
        require(positionMs >= 0L) { "positionMs must be >= 0" }
    }
}

/**
 * VOD 独立本地收藏与观看历史存储（`vod_local_library_prefs`）。
 *
 * 严格零账号、与直播 `PlayerUiPreferences` 完全隔离，仅持久化逻辑键与播放位置。
 */
class VodLocalLibraryStore(
    private val backend: VodKeyValueBackend,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val maxHistoryEntries: Int = DEFAULT_MAX_HISTORY,
) {
    constructor(
        context: Context,
        clockMs: () -> Long = System::currentTimeMillis,
        maxHistoryEntries: Int = DEFAULT_MAX_HISTORY,
    ) : this(
        backend = object : VodKeyValueBackend {
            private val prefs: SharedPreferences =
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

            override fun getString(key: String): String? = prefs.getString(key, null)

            override fun putString(key: String, value: String?) {
                val editor = prefs.edit()
                if (value == null) editor.remove(key) else editor.putString(key, value)
                editor.apply()
            }
        },
        clockMs = clockMs,
        maxHistoryEntries = maxHistoryEntries,
    )

    fun loadFavorites(): List<VodLocalFavorite> {
        val raw = backend.getString(KEY_FAVORITES).orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split(RECORD_SEP).mapNotNull { line ->
            val parts = line.split(FIELD_SEP)
            if (parts.size != 2) return@mapNotNull null
            val workId = parts[0].trim()
            val updatedAt = parts[1].toLongOrNull() ?: return@mapNotNull null
            if (workId.isEmpty() || containsForbiddenUrl(workId)) return@mapNotNull null
            VodLocalFavorite(workId, updatedAt)
        }.sortedByDescending { it.updatedAt }
    }

    fun toggleFavorite(workId: String): Boolean {
        val cleaned = workId.trim()
        require(cleaned.isNotEmpty() && !containsForbiddenUrl(cleaned)) { "invalid workId" }
        val current = loadFavorites().toMutableList()
        val existed = current.removeAll { it.workId == cleaned }
        if (!existed) {
            current.add(0, VodLocalFavorite(cleaned, clockMs()))
        }
        saveFavorites(current)
        return !existed
    }

    fun isFavorite(workId: String): Boolean = loadFavorites().any { it.workId == workId.trim() }

    fun loadWatchHistory(): List<VodLocalWatchHistory> {
        val raw = backend.getString(KEY_HISTORY).orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split(RECORD_SEP).mapNotNull { line ->
            val parts = line.split(FIELD_SEP)
            if (parts.size != 5) return@mapNotNull null
            val workId = parts[0].trim()
            val season = parts[1].toIntOrNull() ?: return@mapNotNull null
            val episode = parts[2].toIntOrNull() ?: return@mapNotNull null
            val positionMs = parts[3].toLongOrNull() ?: return@mapNotNull null
            val updatedAt = parts[4].toLongOrNull() ?: return@mapNotNull null
            if (workId.isEmpty() || containsForbiddenUrl(workId) || season < 0 || episode < 1 || positionMs < 0L) {
                return@mapNotNull null
            }
            VodLocalWatchHistory(workId, season, episode, positionMs, updatedAt)
        }.sortedByDescending { it.updatedAt }
    }

    fun findProgress(workId: String): VodLocalWatchHistory? =
        loadWatchHistory().firstOrNull { it.workId == workId.trim() }

    fun recordWatchProgress(
        workId: String,
        seasonNumber: Int,
        episodeNumber: Int,
        positionMs: Long,
    ) {
        val cleaned = workId.trim()
        require(cleaned.isNotEmpty() && !containsForbiddenUrl(cleaned)) { "invalid workId" }
        require(seasonNumber >= 0 && episodeNumber >= 1 && positionMs >= 0L) { "invalid progress" }
        val updated = loadWatchHistory().filterNot { it.workId == cleaned }.toMutableList()
        updated.add(
            0,
            VodLocalWatchHistory(
                workId = cleaned,
                seasonNumber = seasonNumber,
                episodeNumber = episodeNumber,
                positionMs = positionMs,
                updatedAt = clockMs(),
            ),
        )
        saveHistory(updated.take(maxHistoryEntries))
    }

    fun clearAll() {
        backend.putString(KEY_FAVORITES, null)
        backend.putString(KEY_HISTORY, null)
    }

    /** 仅清理观看历史，保留收藏；供移动端 v2 删除/清空时同步旧入口。 */
    fun clearWatchHistory() {
        backend.putString(KEY_HISTORY, null)
    }

    fun removeWatchHistory(workId: String) {
        val cleaned = workId.trim()
        if (cleaned.isEmpty()) return
        val remaining = loadWatchHistory().filterNot { it.workId == cleaned }
        saveHistory(remaining)
    }

    private fun saveFavorites(items: List<VodLocalFavorite>) {
        if (items.isEmpty()) {
            backend.putString(KEY_FAVORITES, null)
            return
        }
        val encoded = items.joinToString(RECORD_SEP) { "${sanitize(it.workId)}$FIELD_SEP${it.updatedAt}" }
        backend.putString(KEY_FAVORITES, encoded)
    }

    private fun saveHistory(items: List<VodLocalWatchHistory>) {
        if (items.isEmpty()) {
            backend.putString(KEY_HISTORY, null)
            return
        }
        val encoded = items.joinToString(RECORD_SEP) {
            listOf(sanitize(it.workId), it.seasonNumber, it.episodeNumber, it.positionMs, it.updatedAt)
                .joinToString(FIELD_SEP)
        }
        backend.putString(KEY_HISTORY, encoded)
    }

    private fun sanitize(value: String): String =
        value.replace(RECORD_SEP, " ").replace(FIELD_SEP, " ")

    private fun containsForbiddenUrl(value: String): Boolean =
        value.contains("://") || value.contains('?') || value.contains('&')

    companion object {
        const val PREFS_NAME: String = "vod_local_library_prefs"
        const val DEFAULT_MAX_HISTORY: Int = 100
        private const val KEY_FAVORITES = "vod_favorites_v1"
        private const val KEY_HISTORY = "vod_watch_history_v1"
        private const val RECORD_SEP = "\u001E"
        private const val FIELD_SEP = "\u001F"
    }
}
