package com.livetv.android.media

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import com.livetv.android.domain.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodControlCancellation
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodSourceResolver
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * 下一集开头静默预取的纯策略与网络门控。
 */
object VodNextEpisodePrefetchPolicy {
    const val DEFAULT_REMAINING_THRESHOLD_MS: Long = 60_000L
    const val DEFAULT_PROGRESS_THRESHOLD: Float = 0.90f
    const val DEFAULT_HLS_SEGMENTS_TO_PREFETCH: Int = 3
    const val DEFAULT_PROGRESSIVE_PREFETCH_BYTES: Long = 5L * 1024L * 1024L

    fun shouldTrigger(
        positionMs: Long,
        durationMs: Long,
        hasNextInSameSeason: Boolean,
        isUnmeteredNetwork: Boolean,
        isCacheFallbackUsed: Boolean,
        alreadyTriggeredForEpisode: Boolean,
        remainingThresholdMs: Long = DEFAULT_REMAINING_THRESHOLD_MS,
        progressThreshold: Float = DEFAULT_PROGRESS_THRESHOLD,
    ): Boolean {
        if (!hasNextInSameSeason || !isUnmeteredNetwork || isCacheFallbackUsed || alreadyTriggeredForEpisode) {
            return false
        }
        if (durationMs <= 0L || positionMs < 0L) return false
        val remainingMs = (durationMs - positionMs).coerceAtLeast(0L)
        val progress = positionMs.toFloat() / durationMs.toFloat()
        return remainingMs <= remainingThresholdMs || progress >= progressThreshold
    }

    /** 仅同 `siteKey + providerId` 允许对齐 7 元组 `VodCacheIdentity` 预取；跨源跳过。 */
    fun isSameOriginForPrefetch(
        current: VodCacheIdentity,
        next: VodCacheIdentity,
    ): Boolean =
        current.siteKey.isNotBlank() &&
            current.siteKey == next.siteKey &&
            current.providerId.isNotBlank() &&
            current.providerId == next.providerId

    /** 仅非计费网络（手机 Wi-Fi / TV 有线以太网）允许预取，排除蜂窝与计费热点。 */
    fun isUnmeteredNetwork(context: Context): Boolean = try {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val active = cm?.activeNetwork
        val caps = if (active != null) cm.getNetworkCapabilities(active) else null
        caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
    } catch (_: Throwable) {
        false
    }
}

/**
 * 下一集开头静默预取执行器。
 *
 * 拥有独立低优先级单线程执行器与独立 [VodPreparationToken]，
 * 严禁复用当前播放会话的 [VodControlCancellation.Scope] 或写入 `VodTraceRecorder` 故障事件。
 */
@UnstableApi
class VodNextEpisodePrefetcher(
    private val hlsSegmentsToPrefetch: Int = VodNextEpisodePrefetchPolicy.DEFAULT_HLS_SEGMENTS_TO_PREFETCH,
    private val progressivePrefetchBytes: Long = VodNextEpisodePrefetchPolicy.DEFAULT_PROGRESSIVE_PREFETCH_BYTES,
    private val parsePlaylist: (HlsPlaylistParser, Uri, InputStream) -> HlsPlaylist? =
        { parser, uri, input -> parser.parse(uri, input) },
) {
    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "livetv-vod-next-prefetch").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private var activeToken: VodPreparationToken? = null
    private var activeFuture: Future<*>? = null
    private var activeWriter: CacheWriter? = null
    private val triggeredIdentities = HashSet<VodCacheIdentity>()

    fun hasTriggered(identity: VodCacheIdentity): Boolean = synchronized(lock) {
        identity in triggeredIdentities
    }

    fun schedulePrefetch(
        currentIdentity: VodCacheIdentity,
        nextRef: VodEpisodeRef,
        nextIdentity: VodCacheIdentity,
        resolver: VodSourceResolver,
        upstreamFactory: DataSource.Factory,
        cacheManager: VodMediaCache,
        requireHttps: Boolean = true,
        urlSafetyCheck: (String) -> Boolean = { VodUrlSafetyPolicy.isAllowed(it) },
    ): Boolean {
        if (!VodNextEpisodePrefetchPolicy.isSameOriginForPrefetch(currentIdentity, nextIdentity)) {
            return false
        }
        val token: VodPreparationToken
        synchronized(lock) {
            if (nextIdentity in triggeredIdentities) return false
            triggeredIdentities.add(nextIdentity)
            cancelLocked()
            token = VodPreparationToken()
            activeToken = token
        }
        try {
            val future = executor.submit {
                runPrefetch(
                    token = token,
                    nextRef = nextRef,
                    nextIdentity = nextIdentity,
                    resolver = resolver,
                    upstreamFactory = upstreamFactory,
                    cacheManager = cacheManager,
                    requireHttps = requireHttps,
                    urlSafetyCheck = urlSafetyCheck,
                )
            }
            synchronized(lock) {
                if (activeToken === token) {
                    activeFuture = future
                } else {
                    future.cancel(true)
                }
            }
            return true
        } catch (_: Throwable) {
            return false
        }
    }

    fun cancel() {
        synchronized(lock) {
            cancelLocked()
        }
    }

    fun release() {
        cancel()
        executor.shutdownNow()
    }

    private fun cancelLocked() {
        activeToken?.cancel()
        activeToken = null
        activeWriter?.cancel()
        activeWriter = null
        activeFuture?.cancel(true)
        activeFuture = null
    }

    /** 供真机回环测试直接同步验证预取落盘逻辑。 */
    internal fun prefetchMediaSync(
        token: VodPreparationToken,
        mediaUrl: String,
        mimeType: String?,
        nextIdentity: VodCacheIdentity,
        upstreamFactory: DataSource.Factory,
        cacheManager: VodMediaCache,
        requireHttps: Boolean = true,
        urlSafetyCheck: (String) -> Boolean = { VodUrlSafetyPolicy.isAllowed(it) },
    ): Int {
        if (token.isCancelled) return 0
        val streamKind = VodCacheStreamClassifier.classify(mediaUrl, mimeType) ?: return 0
        val cache = cacheManager.getCacheOrNull() ?: return 0
        val keyFactory = VodCacheKeyFactory(streamKind, nextIdentity)
        val cachedFactory = CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheKeyFactory(keyFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        return if (streamKind == VodCacheStreamClassifier.KIND_HLS) {
            prefetchHls(token, mediaUrl, upstreamFactory, cachedFactory, requireHttps, urlSafetyCheck)
        } else {
            prefetchProgressive(token, mediaUrl, cachedFactory, requireHttps, urlSafetyCheck)
        }
    }

    private fun runPrefetch(
        token: VodPreparationToken,
        nextRef: VodEpisodeRef,
        nextIdentity: VodCacheIdentity,
        resolver: VodSourceResolver,
        upstreamFactory: DataSource.Factory,
        cacheManager: VodMediaCache,
        requireHttps: Boolean,
        urlSafetyCheck: (String) -> Boolean,
    ) {
        try {
            if (token.isCancelled) return
            val resolved = VodControlCancellation.withScope(
                VodControlCancellation.Scope(token = token, trace = null),
            ) {
                resolver.resolve(nextRef, forceRefresh = false)
            }
            val success = resolved as? VodResolveResult.Success ?: return
            val primary = success.session.candidates.firstOrNull() ?: return
            if (token.isCancelled) return
            prefetchMediaSync(
                token = token,
                mediaUrl = primary.url,
                mimeType = primary.mimeType,
                nextIdentity = nextIdentity,
                upstreamFactory = upstreamFactory,
                cacheManager = cacheManager,
                requireHttps = requireHttps,
                urlSafetyCheck = urlSafetyCheck,
            )
        } catch (_: Throwable) {
            // 预取失败、超时或 429 静默吞掉，严禁污染当前播放会话。
        } finally {
            synchronized(lock) {
                if (activeToken === token) {
                    activeWriter = null
                }
            }
        }
    }

    private fun prefetchHls(
        token: VodPreparationToken,
        playlistUrl: String,
        upstreamFactory: DataSource.Factory,
        cachedFactory: CacheDataSource.Factory,
        requireHttps: Boolean,
        urlSafetyCheck: (String) -> Boolean,
    ): Int {
        if (!isUrlSafe(playlistUrl, requireHttps, urlSafetyCheck)) return 0
        val parser = HlsPlaylistParser()
        val parsed = fetchAndParsePlaylist(token, Uri.parse(playlistUrl), upstreamFactory, parser) ?: return 0
        val mediaPlaylist: HlsMediaPlaylist = when (parsed) {
            is HlsMediaPlaylist -> parsed
            is HlsMultivariantPlaylist -> {
                // 多码率主清单无法保证与实播 ABR 选轨一致，保守跳过；仅单 variant 主清单继续预取。
                if (parsed.variants.size != 1) return 0
                val variantUri = parsed.variants[0].url
                if (!isUrlSafe(variantUri.toString(), requireHttps, urlSafetyCheck)) return 0
                fetchAndParsePlaylist(token, variantUri, upstreamFactory, parser) as? HlsMediaPlaylist ?: return 0
            }
            else -> return 0
        }

        val specs = ArrayList<DataSpec>(hlsSegmentsToPrefetch + 1)
        val firstInitSeg = mediaPlaylist.segments.firstOrNull()?.initializationSegment
        if (firstInitSeg != null) {
            specs.add(buildSegmentSpec(mediaPlaylist.baseUri, firstInitSeg.url, firstInitSeg.byteRangeOffset, firstInitSeg.byteRangeLength))
        }
        for (segment in mediaPlaylist.segments.take(hlsSegmentsToPrefetch)) {
            specs.add(buildSegmentSpec(mediaPlaylist.baseUri, segment.url, segment.byteRangeOffset, segment.byteRangeLength))
        }

        var prefetchedCount = 0
        for (spec in specs) {
            if (token.isCancelled) break
            if (!isUrlSafe(spec.uri.toString(), requireHttps, urlSafetyCheck)) continue
            val ds = cachedFactory.createDataSource()
            cacheWithWriter(token, ds, spec)
            if (!token.isCancelled) prefetchedCount += 1
        }
        return prefetchedCount
    }

    private fun prefetchProgressive(
        token: VodPreparationToken,
        mediaUrl: String,
        cachedFactory: CacheDataSource.Factory,
        requireHttps: Boolean,
        urlSafetyCheck: (String) -> Boolean,
    ): Int {
        if (token.isCancelled) return 0
        if (!isUrlSafe(mediaUrl, requireHttps, urlSafetyCheck)) return 0
        val ds = cachedFactory.createDataSource()
        val spec = DataSpec.Builder()
            .setUri(Uri.parse(mediaUrl))
            .setPosition(0L)
            .setLength(progressivePrefetchBytes)
            .build()
        cacheWithWriter(token, ds, spec)
        return if (token.isCancelled) 0 else 1
    }

    private fun isUrlSafe(
        url: String,
        requireHttps: Boolean,
        urlSafetyCheck: (String) -> Boolean,
    ): Boolean {
        if (requireHttps && !url.startsWith("https://", ignoreCase = true)) return false
        return urlSafetyCheck(url)
    }

    private fun cacheWithWriter(
        token: VodPreparationToken,
        dataSource: CacheDataSource,
        spec: DataSpec,
    ) {
        val writer = CacheWriter(dataSource, spec, null, null)
        synchronized(lock) {
            if (token.isCancelled) return
            activeWriter = writer
        }
        try {
            writer.cache()
        } finally {
            synchronized(lock) {
                if (activeWriter === writer) {
                    activeWriter = null
                }
            }
        }
    }

    private fun buildSegmentSpec(
        baseUri: String,
        relativeUrl: String,
        byteRangeOffset: Long,
        byteRangeLength: Long,
    ): DataSpec {
        val resolvedUri = UriUtil.resolveToUri(baseUri, relativeUrl)
        val builder = DataSpec.Builder().setUri(resolvedUri)
        if (byteRangeLength != C.LENGTH_UNSET.toLong() && byteRangeLength > 0L) {
            builder.setPosition(byteRangeOffset.coerceAtLeast(0L))
            builder.setLength(byteRangeLength)
        }
        return builder.build()
    }

    internal fun fetchAndParsePlaylist(
        token: VodPreparationToken,
        requestedUri: Uri,
        upstreamFactory: DataSource.Factory,
        parser: HlsPlaylistParser,
    ): HlsPlaylist? {
        if (token.isCancelled) return null
        val ds = upstreamFactory.createDataSource()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        ds.open(DataSpec.Builder().setUri(requestedUri).build())
        val finalUri = runCatching { ds.uri }.getOrNull() ?: requestedUri
        try {
            while (!token.isCancelled) {
                val read = ds.read(buf, 0, buf.size)
                if (read == C.RESULT_END_OF_INPUT) break
                if (read > 0) out.write(buf, 0, read)
            }
        } finally {
            runCatching { ds.close() }
        }
        if (token.isCancelled) return null
        return parsePlaylist(parser, finalUri, ByteArrayInputStream(out.toByteArray()))
    }
}
