package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodWorkSummary
import org.json.JSONObject

/**
 * L1 目录的本地豆瓣缓存只读叠加（纯 JVM，调用方必须在 IO 线程执行）。
 *
 * 只读取 [DoubanLinkIndex] 与 [VodMetadataDiskCache] 已存在的条目，
 * 不发网络、不触发后台刷新、不改写海报/背景图/TMDB 评分与作品身份。
 */
class VodCatalogDoubanCacheOverlay(
    private val linkIndex: DoubanLinkIndex,
    private val diskCache: VodMetadataDiskCache,
    private val matcherVersion: Int = DoubanLinkIndex.CURRENT_MATCHER_VERSION,
) {

    fun overlay(
        categoryId: String,
        works: List<VodWorkSummary>,
    ): List<VodWorkSummary> {
        if (works.isEmpty()) return works
        var changed = false
        val overlaid = ArrayList<VodWorkSummary>(works.size)
        works.forEach { work ->
            val enhanced = overlayWork(categoryId, work)
            if (enhanced != work) changed = true
            overlaid += enhanced
        }
        return if (changed) overlaid else works
    }

    fun overlayWork(
        categoryId: String,
        work: VodWorkSummary,
    ): VodWorkSummary {
        val mediaType = mediaTypeOf(categoryId, work) ?: return work
        val workKey = "$mediaType:${work.workId}"
        val entry = linkIndex.lookup(
            workKey = workKey,
            tmdbFingerprint = null,
            matcherVersion = matcherVersion,
        ) ?: return work
        if (entry.status != DoubanLinkStatus.LINKED && entry.status != DoubanLinkStatus.MANUAL) {
            return work
        }
        val doubanId = entry.doubanId?.takeIf { it.isNotBlank() } ?: return work
        val cached = diskCache.getEntry(
            cacheKey = doubanCacheKey(doubanId),
            freshTtlMs = VodMetadataDiskCache.DOUBAN_DETAIL_FRESH_TTL_MS,
        ) ?: return work
        val enhancement = decodeEnhancement(cached.payload) ?: return work
        val title = enhancement.first?.takeIf { it.isNotBlank() } ?: work.title
        val doubanRating = enhancement.second ?: work.doubanRating
        if (title == work.title && doubanRating == work.doubanRating) return work
        return work.copy(
            title = title,
            doubanRating = doubanRating,
        )
    }

    private fun mediaTypeOf(categoryId: String, work: VodWorkSummary): String? {
        if (!work.siteKey.equals(DISCOVERY_SITE_KEY, ignoreCase = true)) return null
        val workCategory = work.categoryId.trim().lowercase()
        return when (workCategory) {
            "movie" -> "movie"
            "tv", "anime", "variety" -> "tv"
            else -> when (categoryId.trim().lowercase()) {
                "movie" -> "movie"
                "tv", "anime", "variety" -> "tv"
                else -> null
            }
        }
    }

    private fun decodeEnhancement(payload: String): Pair<String?, Double?>? {
        val root = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        val title = root.optCleanString("titleZh")
        val rating = if (!root.has("rating") || root.isNull("rating")) {
            null
        } else {
            when (val value = root.opt("rating")) {
                is Number -> value.toDouble()
                is String -> value.trim().toDoubleOrNull()
                else -> null
            }?.takeIf { it.isFinite() && it > 0.0 && it <= 10.0 }
        }
        if (title == null && rating == null) return null
        return title to rating
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = optString(key, "").trim()
        return value.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun doubanCacheKey(doubanId: String): String = "douban:detail:$doubanId"

    private companion object {
        const val DISCOVERY_SITE_KEY: String = "tmdb"
    }
}
