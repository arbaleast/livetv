package com.livetv.android.media

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import kotlin.math.abs

/**
 * 播放层向进度条投影层提供的脱敏只读缓存上下文（绝不含原始签名 URL 或底层 Cache 实例）。
 */
data class VodCacheProjectionContext(
    val identity: VodCacheIdentity?,
    val streamKind: String?,
    val progressiveCacheKey: String?,
    val isFallbackUsed: Boolean,
    val isLive: Boolean,
)

/**
 * 主线程一次性抓取的缓存投影快照，可安全移交后台线程计算。
 */
@UnstableApi
data class VodCacheProjectionSnapshot(
    val context: VodCacheProjectionContext,
    val durationMs: Long,
    val hlsMediaPlaylist: HlsMediaPlaylist? = null,
    /** 纯 Kotlin 测试/注入入口：跳过 Android UriUtil，直接提供分片元信息列表。 */
    val hlsSegmentsOverride: List<HlsSegmentDescriptor>? = null,
    /** 供纯 Kotlin 入口做引用相等（===）缓存命中的清单身份对象。 */
    val manifestToken: Any? = hlsMediaPlaylist,
)

/** 纯 Kotlin HLS 分片描述（零 Android 依赖，供纯 JVM 单测与生产共享投影）。 */
data class HlsSegmentDescriptor(
    val resolvedUri: String,
    val startMs: Long,
    val endMs: Long,
    val byteRangeOffset: Long = 0L,
    val byteRangeLength: Long = C.LENGTH_UNSET.toLong(),
)

/**
 * 点播磁盘已缓存区间投影器（Manifest 级分片 Key 复用 + 归一化打包 FloatArray）。
 *
 * 首次遇到新 `HlsMediaPlaylist`（按引用身份 `===` 与 `identity ==` 判定）时一次性计算全部分片的
 * SHA-256 缓存 Key 并缓存；后续 2s 周期刷新直接复用，实现 0 次重复 SHA-256。
 */
@UnstableApi
class VodCachedRangeProjector(
    private val keyBuilder: (kind: String, identity: VodCacheIdentity, uri: String) -> String =
        { k, id, u -> VodCacheKeyFactory.computeKey(k, id, u) },
) {
    private val lock = Any()
    private var lastManifestToken: Any? = null
    private var lastIdentity: VodCacheIdentity? = null
    private var cachedSegmentQueries: List<VodCachedSegmentQuery> = emptyList()

    /**
     * 将只读快照投影为有序、互不相交、限幅在 `[0f, 1f]` 的成对打包 `FloatArray`（`[s0, e0, s1, e1, ...]`）。
     */
    fun project(snapshot: VodCacheProjectionSnapshot?, cache: VodMediaCache?): FloatArray {
        if (snapshot == null || cache == null) return FloatArray(0)
        val ctx = snapshot.context
        if (ctx.isLive || ctx.isFallbackUsed || ctx.identity == null || snapshot.durationMs <= 0L) {
            return FloatArray(0)
        }
        return when (ctx.streamKind) {
            VodCacheStreamClassifier.KIND_PROG -> {
                val key = ctx.progressiveCacheKey ?: return FloatArray(0)
                cache.queryProgressiveCachedFractions(key)
            }

            VodCacheStreamClassifier.KIND_HLS -> {
                val queries = resolveOrReuseSegmentQueries(snapshot, ctx.identity)
                if (queries.isEmpty()) return FloatArray(0)
                val intervals = cache.queryCachedSegmentIntervals(queries)
                if (intervals.isEmpty()) return FloatArray(0)
                val duration = snapshot.durationMs.toDouble()
                val raw = FloatArray(intervals.size * 2)
                var idx = 0
                for (range in intervals) {
                    val s = (range.first.toDouble() / duration).toFloat().coerceIn(0f, 1f)
                    val e = (range.last.toDouble() / duration).toFloat().coerceIn(s, 1f)
                    if (e > s) {
                        raw[idx++] = s
                        raw[idx++] = e
                    }
                }
                if (idx == 0) return FloatArray(0)
                mergeFractions(if (idx == raw.size) raw else raw.copyOf(idx))
            }

            else -> FloatArray(0)
        }
    }

    fun clearCachedManifestKeys() {
        synchronized(lock) {
            lastManifestToken = null
            lastIdentity = null
            cachedSegmentQueries = emptyList()
        }
    }

    private fun resolveOrReuseSegmentQueries(
        snapshot: VodCacheProjectionSnapshot,
        identity: VodCacheIdentity,
    ): List<VodCachedSegmentQuery> {
        val token = snapshot.manifestToken ?: return emptyList()
        synchronized(lock) {
            if (token === lastManifestToken && identity == lastIdentity) {
                return cachedSegmentQueries
            }
        }
        val built = buildSegmentQueries(snapshot, identity)
        synchronized(lock) {
            lastManifestToken = token
            lastIdentity = identity
            cachedSegmentQueries = built
        }
        return built
    }

    private fun buildSegmentQueries(
        snapshot: VodCacheProjectionSnapshot,
        identity: VodCacheIdentity,
    ): List<VodCachedSegmentQuery> {
        val overrideList = snapshot.hlsSegmentsOverride
        if (overrideList != null) {
            return overrideList.mapNotNull { seg ->
                if (seg.endMs <= seg.startMs || seg.resolvedUri.isEmpty()) return@mapNotNull null
                VodCachedSegmentQuery(
                    cacheKey = keyBuilder(VodCacheStreamClassifier.KIND_HLS, identity, seg.resolvedUri),
                    startMs = seg.startMs,
                    endMs = seg.endMs,
                    byteRangeOffset = seg.byteRangeOffset,
                    byteRangeLength = seg.byteRangeLength,
                )
            }
        }
        val playlist = snapshot.hlsMediaPlaylist ?: return emptyList()
        val baseUri = playlist.baseUri
        val result = ArrayList<VodCachedSegmentQuery>(playlist.segments.size)
        for (segment in playlist.segments) {
            val startMs = segment.relativeStartTimeUs / 1_000L
            val endMs = (segment.relativeStartTimeUs + segment.durationUs) / 1_000L
            if (endMs <= startMs) continue
            val resolvedUri = UriUtil.resolveToUri(baseUri, segment.url).toString()
            if (resolvedUri.isEmpty()) continue
            result.add(
                VodCachedSegmentQuery(
                    cacheKey = keyBuilder(VodCacheStreamClassifier.KIND_HLS, identity, resolvedUri),
                    startMs = startMs,
                    endMs = endMs,
                    byteRangeOffset = segment.byteRangeOffset,
                    byteRangeLength = segment.byteRangeLength,
                ),
            )
        }
        return result
    }

    companion object {
        const val DEFAULT_FRACTION_TOLERANCE: Float = 0.002f

        /**
         * 判断归一化落点 [fraction] 是否处于磁盘已缓存段内（含微小边界容差）。
         */
        fun containsFraction(
            ranges: FloatArray,
            fraction: Float,
            tolerance: Float = DEFAULT_FRACTION_TOLERANCE,
        ): Boolean {
            if (ranges.size < 2) return false
            val f = fraction.coerceIn(0f, 1f)
            val tol = tolerance.coerceAtLeast(0f)
            var i = 0
            while (i + 1 < ranges.size) {
                val start = ranges[i]
                val end = ranges[i + 1]
                if (f >= start - tol && f <= end + tol) return true
                i += 2
            }
            return false
        }

        /**
         * 将成对打包的 `[s0, e0, s1, e1, ...]` 限幅至 `[0f, 1f]`、按起点排序并合并相邻/重叠区间。
         */
        fun mergeFractions(
            pairs: FloatArray,
            gapTolerance: Float = DEFAULT_FRACTION_TOLERANCE,
        ): FloatArray {
            if (pairs.size < 2) return FloatArray(0)
            val count = pairs.size / 2
            val list = ArrayList<Pair<Float, Float>>(count)
            for (i in 0 until count) {
                val s = pairs[i * 2].coerceIn(0f, 1f)
                val e = pairs[i * 2 + 1].coerceIn(0f, 1f)
                if (e > s) list.add(s to e)
            }
            if (list.isEmpty()) return FloatArray(0)
            list.sortWith(compareBy<Pair<Float, Float>> { it.first }.thenBy { it.second })
            val tol = gapTolerance.coerceAtLeast(0f)
            val merged = ArrayList<Float>(list.size * 2)
            var curS = list[0].first
            var curE = list[0].second
            for (i in 1 until list.size) {
                val (ns, ne) = list[i]
                if (ns <= curE + tol) {
                    if (ne > curE) curE = ne
                } else {
                    merged.add(curS)
                    merged.add(curE)
                    curS = ns
                    curE = ne
                }
            }
            merged.add(curS)
            merged.add(curE)
            return FloatArray(merged.size) { merged[it] }
        }
    }
}
