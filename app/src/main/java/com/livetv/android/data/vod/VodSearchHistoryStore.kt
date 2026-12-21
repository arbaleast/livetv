package com.livetv.android.data.vod

import android.content.Context
import com.livetv.android.domain.vod.ui.VodSearchHistoryPolicy

/**
 * VOD 站内搜索历史独立轻量本地偏好存储。
 *
 * 与直播偏好（PlayerUiPreferences）使用完全独立的 SharedPreferences 文件名，
 * 只保存规范化后的搜索关键词，严禁落盘流地址、会话凭据或播放定位。
 */
class VodSearchHistoryStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): List<String> {
        val raw = prefs.getString(KEY_RECENT_QUERIES, "").orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split(SEPARATOR)
            .map { VodSearchHistoryPolicy.normalize(it) }
            .filter { it.isNotEmpty() }
            .take(VodSearchHistoryPolicy.MAX_HISTORY_SIZE)
    }

    fun record(query: String): List<String> {
        val next = VodSearchHistoryPolicy.record(load(), query)
        save(next)
        return next
    }

    fun remove(query: String): List<String> {
        val next = VodSearchHistoryPolicy.remove(load(), query)
        save(next)
        return next
    }

    fun clear(): List<String> {
        prefs.edit().remove(KEY_RECENT_QUERIES).apply()
        return VodSearchHistoryPolicy.clear()
    }

    private fun save(items: List<String>) {
        if (items.isEmpty()) {
            prefs.edit().remove(KEY_RECENT_QUERIES).apply()
        } else {
            val sanitized = items.map { it.replace(SEPARATOR, " ") }
            prefs.edit().putString(KEY_RECENT_QUERIES, sanitized.joinToString(SEPARATOR)).apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "vod_search_history_prefs"
        private const val KEY_RECENT_QUERIES = "recent_queries"
        private const val SEPARATOR = "\u001F"
    }
}
