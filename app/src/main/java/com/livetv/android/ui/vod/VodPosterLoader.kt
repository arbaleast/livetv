package com.livetv.android.ui.vod

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.ImageView
import com.livetv.android.R
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** 海报命中来源（脱敏埋点使用，严禁输出原始 URL）。 */
enum class VodPosterSource(val tag: String) {
    MEM("mem"),
    DISK("disk"),
    NET("net"),
    COALESCED("coalesced"),
    NONE("none"),
}

/** 取消统计结果（用于脱敏埋点与单测断言）。 */
data class VodPosterCancelStats(
    val cancelledInFlightCount: Int,
    val cancelledQueuedCount: Int,
) {
    val totalCancelled: Int get() = cancelledInFlightCount + cancelledQueuedCount
}

/** 共享引擎当前队列快照（仅用于诊断日志）。 */
data class VodPosterQueueStats(
    val inFlight: Int,
    val queued: Int,
)

/** 单张海报 ImageView 当前绑定目标快照（用于列表复用判定，不暴露内部 Token）。 */
data class VodPosterTargetState(
    val siteKey: String,
    val url: String,
    val targetWidthPx: Int,
    val targetHeightPx: Int,
    val displayed: Boolean,
)

/** 列表复用时的海报加载动作。 */
internal enum class VodPosterReuseAction {
    SKIP,
    LOAD_KEEP_EXISTING,
    LOAD_RESET,
}

/**
 * 海报目标复用策略：
 * - 同站点 / 同 URL / 同尺寸且已成功展示：跳过重复加载，保持当前 Drawable；
 * - 同目标但尚未展示（在途、被取消或仅内存未命中）：重新加载时保留当前 Drawable，避免占位闪烁；
 * - 目标不同（卡片复用为新作品或尺寸变化）：必须重置占位图后再加载，严禁串图。
 */
internal object VodPosterReusePolicy {
    fun decide(
        state: VodPosterTargetState?,
        siteKey: String,
        url: String,
        targetWidthPx: Int,
        targetHeightPx: Int,
    ): VodPosterReuseAction {
        val sameTarget = state != null &&
            state.siteKey == siteKey &&
            state.url == url &&
            state.targetWidthPx == targetWidthPx &&
            state.targetHeightPx == targetHeightPx
        return when {
            !sameTarget -> VodPosterReuseAction.LOAD_RESET
            state?.displayed == true -> VodPosterReuseAction.SKIP
            else -> VodPosterReuseAction.LOAD_KEEP_EXISTING
        }
    }
}

/**
 * 是否保留同一个 View 上仍活跃的在途海报请求：
 * 必须同规范化 URL 键、同内存尺寸桶、同 loader scope；策略上允许“网络请求继续服务 memoryOnly 新请求”，
 * 但不允许“仅内存请求拦截需要发网的新请求”。
 */
internal fun shouldRetainPosterInFlight(
    tokenActive: Boolean,
    sameNormalizedCacheKey: Boolean,
    sameMemoryKey: Boolean,
    sameScope: Boolean,
    previousMemoryOnly: Boolean,
    requestedMemoryOnly: Boolean,
): Boolean {
    if (!tokenActive || !sameNormalizedCacheKey || !sameMemoryKey || !sameScope) return false
    if (previousMemoryOnly == requestedMemoryOnly) return true
    return !previousMemoryOnly && requestedMemoryOnly
}

/**
 * 纯 Kotlin 字节级 single-flight 与引用计数真取消调度核心（无 Android 依赖，便于纯 JVM 单测）。
 */
internal class VodPosterFlightCoordinator<T>(
    private val executor: ExecutorService,
    private val fetchBytes: (url: String, isCancelled: () -> Boolean, onCancelHook: (() -> Unit) -> Unit) -> Pair<ByteArray?, Int>,
    private val diskGet: (cacheKey: String) -> ByteArray?,
    private val diskPut: (cacheKey: String, bytes: ByteArray) -> Unit,
    private val diskRemove: (cacheKey: String) -> Unit,
    private val isCoolingDown: (cacheKey: String) -> Boolean,
    private val markCooldown: (cacheKey: String) -> Unit,
    private val decode: (bytes: ByteArray, targetWidthPx: Int, targetHeightPx: Int) -> T?,
    private val memoryPut: (cacheKey: String, targetWidthPx: Int, value: T) -> Unit,
    private val deliver: (Subscriber<T>, T?, VodPosterSource) -> Unit,
) {
    data class Subscriber<T>(
        val tokenId: Long,
        val scopeId: Long,
        val cacheKey: String,
        val url: String,
        val targetWidthPx: Int,
        val targetHeightPx: Int,
        val coalesced: Boolean,
        val callback: (T?, VodPosterSource) -> Unit,
    )

    private class InFlight<T>(
        val cacheKey: String,
        val url: String,
    ) {
        val subscribers = LinkedHashMap<Long, Subscriber<T>>()
        val started = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)

        @Volatile
        var future: Future<*>? = null

        @Volatile
        var abortHook: (() -> Unit)? = null
    }

    private val lock = Any()
    private val flights = HashMap<String, InFlight<T>>()
    private val tokenToKey = HashMap<Long, String>()

    fun submit(
        tokenId: Long,
        scopeId: Long,
        cacheKey: String,
        url: String,
        targetWidthPx: Int,
        targetHeightPx: Int,
        callback: (T?, VodPosterSource) -> Unit,
    ): Boolean {
        val flightToStart: InFlight<T>?
        val isCoalesced: Boolean
        synchronized(lock) {
            val existing = flights[cacheKey]
            if (existing != null && !existing.cancelled.get()) {
                isCoalesced = true
                existing.subscribers[tokenId] = Subscriber(
                    tokenId, scopeId, cacheKey, url, targetWidthPx, targetHeightPx, true, callback,
                )
                tokenToKey[tokenId] = cacheKey
                flightToStart = null
            } else {
                isCoalesced = false
                val created = InFlight<T>(cacheKey, url)
                created.subscribers[tokenId] = Subscriber(
                    tokenId, scopeId, cacheKey, url, targetWidthPx, targetHeightPx, false, callback,
                )
                flights[cacheKey] = created
                tokenToKey[tokenId] = cacheKey
                flightToStart = created
            }
        }
        if (flightToStart != null) {
            val future = executor.submit { executeFlight(flightToStart) }
            synchronized(lock) {
                if (flightToStart.cancelled.get()) {
                    future.cancel(true)
                } else {
                    flightToStart.future = future
                }
            }
        }
        return isCoalesced
    }

    fun cancelToken(tokenId: Long): VodPosterCancelStats {
        var inFlight = 0
        var queued = 0
        var toAbort: InFlight<T>? = null
        synchronized(lock) {
            val key = tokenToKey.remove(tokenId) ?: return VodPosterCancelStats(0, 0)
            val flight = flights[key] ?: return VodPosterCancelStats(0, 0)
            flight.subscribers.remove(tokenId)
            if (flight.subscribers.isEmpty()) {
                flight.cancelled.set(true)
                flights.remove(key)
                if (flight.started.get()) inFlight += 1 else queued += 1
                toAbort = flight
            }
        }
        toAbort?.let { abortFlight(it) }
        return VodPosterCancelStats(inFlight, queued)
    }

    /** 判断某个 token 是否仍绑定在活跃（排队或已开始）的飞行请求上。 */
    fun isTokenActive(tokenId: Long): Boolean = synchronized(lock) {
        tokenToKey.containsKey(tokenId)
    }

    fun cancelScope(scopeId: Long, keepUrl: String? = null): VodPosterCancelStats {
        var inFlight = 0
        var queued = 0
        val toAbort = ArrayList<InFlight<T>>()
        synchronized(lock) {
            val it = flights.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                val flight = entry.value
                if (keepUrl != null && flight.url == keepUrl) continue
                val subIt = flight.subscribers.entries.iterator()
                while (subIt.hasNext()) {
                    val sub = subIt.next()
                    if (sub.value.scopeId == scopeId) {
                        tokenToKey.remove(sub.key)
                        subIt.remove()
                    }
                }
                if (flight.subscribers.isEmpty()) {
                    flight.cancelled.set(true)
                    it.remove()
                    if (flight.started.get()) inFlight += 1 else queued += 1
                    toAbort.add(flight)
                }
            }
        }
        toAbort.forEach { abortFlight(it) }
        return VodPosterCancelStats(inFlight, queued)
    }

    /** 当前共享引擎的在途与排队统计（仅用于诊断日志）。 */
    fun queueStats(): VodPosterQueueStats {
        var inFlight = 0
        var queued = 0
        synchronized(lock) {
            flights.values.forEach { flight ->
                if (flight.started.get()) inFlight += 1 else queued += 1
            }
        }
        return VodPosterQueueStats(inFlight, queued)
    }

    private fun abortFlight(flight: InFlight<T>) {
        runCatching { flight.abortHook?.invoke() }
        flight.future?.cancel(true)
    }

    private fun executeFlight(flight: InFlight<T>) {
        if (flight.cancelled.get() || Thread.currentThread().isInterrupted) return
        flight.started.set(true)
        var bytes: ByteArray? = null
        var source = VodPosterSource.NONE
        try {
            val onDisk = diskGet(flight.cacheKey)
            if (onDisk != null) {
                bytes = onDisk
                source = VodPosterSource.DISK
            }
            if (bytes == null && !flight.cancelled.get() && !isCoolingDown(flight.cacheKey)) {
                val (fetchedBytes, status) = fetchBytes(
                    flight.url,
                    { flight.cancelled.get() || Thread.currentThread().isInterrupted },
                    { hook -> flight.abortHook = hook },
                )
                if (flight.cancelled.get() || Thread.currentThread().isInterrupted) {
                    return
                }
                when {
                    fetchedBytes != null -> {
                        bytes = fetchedBytes
                        source = VodPosterSource.NET
                    }
                    status == 403 || status == 410 -> {
                        diskRemove(flight.cacheKey)
                        markCooldown(flight.cacheKey)
                    }
                }
            }
        } catch (_: Throwable) {
            if (flight.cancelled.get() || Thread.currentThread().isInterrupted) return
        } finally {
            flight.abortHook = null
        }

        val activeSubscribers: List<Subscriber<T>>
        synchronized(lock) {
            if (flights[flight.cacheKey] === flight) {
                flights.remove(flight.cacheKey)
            }
            activeSubscribers = flight.subscribers.values.toList()
            for (sub in activeSubscribers) {
                tokenToKey.remove(sub.tokenId)
            }
            flight.subscribers.clear()
        }
        if (activeSubscribers.isEmpty() || flight.cancelled.get()) return

        var wroteDisk = false
        val decodedBySize = HashMap<Pair<Int, Int>, T?>()
        var anyDecodeSucceeded = false
        for (sub in activeSubscribers) {
            val sizePair = sub.targetWidthPx to sub.targetHeightPx
            val decoded = if (bytes != null) {
                decodedBySize.getOrPut(sizePair) {
                    decode(bytes, sub.targetWidthPx, sub.targetHeightPx)
                }
            } else {
                null
            }
            if (decoded != null) {
                anyDecodeSucceeded = true
                memoryPut(flight.cacheKey, sub.targetWidthPx, decoded)
                if (source == VodPosterSource.NET && !wroteDisk && bytes != null) {
                    diskPut(flight.cacheKey, bytes)
                    wroteDisk = true
                }
            }
            val effectiveSource = if (decoded == null) {
                VodPosterSource.NONE
            } else if (sub.coalesced) {
                VodPosterSource.COALESCED
            } else {
                source
            }
            deliver(sub, decoded, effectiveSource)
        }
        if (bytes != null && !anyDecodeSucceeded && !flight.cancelled.get()) {
            diskRemove(flight.cacheKey)
            if (source == VodPosterSource.NET) {
                markCooldown(flight.cacheKey)
            }
        }
    }
}

/**
 * 海报隔离加载器（ui/vod，全局共享 4 并发引擎 + 页面 Scope 句柄）。
 *
 * - 全局共享引擎按 URL 级字节 single-flight 合并并发下载与写盘；
 * - 每个在途请求维护活跃订阅者引用计数，`cancel(view)` / `cancelScope()` 仅移除订阅，
 *   订阅者归零时真正中止 `Future` 并 `disconnect()` `HttpURLConnection`，且主动取消不记冷却；
 * - 内存缓存按 `cacheKey + sizeBucket` 分桶，避免小图与大图互相击穿或覆盖。
 */
class VodPosterLoader(
    private val main: Handler = Handler(Looper.getMainLooper()),
    private val placeholderRes: Int = R.drawable.vod_poster_placeholder,
) {
    private class ViewState(
        val siteKey: String,
        val url: String,
        val targetWidthPx: Int,
        val targetHeightPx: Int,
        val scopeId: Long,
        var tokenId: Long = 0L,
        var displayed: Boolean = false,
        var memoryOnly: Boolean = false,
    )

    private val scopeId: Long = scopeSeq.incrementAndGet()

    fun load(
        url: String,
        view: ImageView,
        targetWidthPx: Int = 0,
        targetHeightPx: Int = 0,
        keepExistingDrawable: Boolean = false,
        onResultWithSource: ((Boolean, VodPosterSource) -> Unit)? = null,
        onResult: ((Boolean) -> Unit)? = null,
    ) = load(
        siteKey = LEGACY_SITE_KEY,
        url = url,
        view = view,
        targetWidthPx = targetWidthPx,
        targetHeightPx = targetHeightPx,
        keepExistingDrawable = keepExistingDrawable,
        onResultWithSource = onResultWithSource,
        onResult = onResult,
    )

    fun load(
        siteKey: String,
        url: String,
        view: ImageView,
        targetWidthPx: Int = 0,
        targetHeightPx: Int = 0,
        keepExistingDrawable: Boolean = false,
        memoryOnly: Boolean = false,
        onResultWithSource: ((Boolean, VodPosterSource) -> Unit)? = null,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        val previous = view.tag as? ViewState
        val caches = VodPosterCaches.get(view.context)
        val requestedCacheKey = caches.cacheKey(siteKey, url)
        val requestedMemoryKey = caches.memoryKey(requestedCacheKey, targetWidthPx)
        if (previous != null && previous.tokenId != 0L &&
            url.isNotBlank() && VodUrlSafetyPolicy.isAllowed(url)
        ) {
            val previousCacheKey = caches.cacheKey(previous.siteKey, previous.url)
            val previousMemoryKey = caches.memoryKey(previousCacheKey, previous.targetWidthPx)
            if (shouldRetainPosterInFlight(
                    tokenActive = sharedCoordinator?.isTokenActive(previous.tokenId) == true,
                    sameNormalizedCacheKey = previousCacheKey == requestedCacheKey,
                    sameMemoryKey = previousMemoryKey == requestedMemoryKey,
                    sameScope = previous.scopeId == scopeId,
                    previousMemoryOnly = previous.memoryOnly,
                    requestedMemoryOnly = memoryOnly,
                )
            ) {
                // 同 URL、同尺寸桶、同 scope、兼容的加载策略下保留在途请求，
                // 不 cancel/disconnect 后重新排队，也不清空当前占位或旧图。
                return
            }
        }
        if (previous != null && previous.tokenId != 0L) {
            sharedCoordinator?.cancelToken(previous.tokenId)
        }
        val sameTarget = previous != null &&
            previous.siteKey == siteKey &&
            previous.url == url &&
            previous.targetWidthPx == targetWidthPx &&
            previous.targetHeightPx == targetHeightPx &&
            previous.scopeId == scopeId
        val state = if (sameTarget && previous != null) {
            previous
        } else {
            ViewState(siteKey, url, targetWidthPx, targetHeightPx, scopeId)
        }
        val tokenId = tokenSeq.incrementAndGet()
        state.tokenId = tokenId
        state.displayed = false
        state.memoryOnly = memoryOnly
        view.tag = state
        if (url.isBlank() || !VodUrlSafetyPolicy.isAllowed(url)) {
            if (!keepExistingDrawable) view.setImageResource(placeholderRes)
            state.tokenId = 0L
            onResult?.invoke(false)
            onResultWithSource?.invoke(false, VodPosterSource.NONE)
            return
        }
        val cacheKey = caches.cacheKey(siteKey, url)
        val memKey = caches.memoryKey(cacheKey, targetWidthPx)
        val cached = caches.memory.get(memKey)
        if (cached != null && !cached.isRecycled) {
            view.setImageBitmap(cached)
            state.displayed = true
            state.tokenId = 0L
            onResult?.invoke(true)
            onResultWithSource?.invoke(true, VodPosterSource.MEM)
            return
        }
        if (!keepExistingDrawable) {
            view.setImageResource(placeholderRes)
        }
        if (memoryOnly) {
            // 滚动惯性期间未命中内存的卡片保留占位并解除旧订阅，等滚动静止后按可见区间补齐。
            state.tokenId = 0L
            onResult?.invoke(false)
            onResultWithSource?.invoke(false, VodPosterSource.NONE)
            return
        }
        val coordinator = getOrCreateCoordinator(caches, main)
        coordinator.submit(
            tokenId = tokenId,
            scopeId = scopeId,
            cacheKey = cacheKey,
            url = url,
            targetWidthPx = targetWidthPx,
            targetHeightPx = targetHeightPx,
        ) { bitmap, source ->
            if (view.tag === state && state.tokenId == tokenId) {
                if (bitmap != null) {
                    view.setImageBitmap(bitmap)
                    state.displayed = true
                    state.tokenId = 0L
                    onResult?.invoke(true)
                    onResultWithSource?.invoke(true, source)
                } else {
                    if (!keepExistingDrawable) view.setImageResource(placeholderRes)
                    state.tokenId = 0L
                    onResult?.invoke(false)
                    onResultWithSource?.invoke(false, VodPosterSource.NONE)
                }
            }
        }
    }

    /** 当前 ImageView 上已绑定的海报目标（URL / 尺寸 / 是否已展示），供列表刷新判定复用。 */
    fun targetState(view: ImageView): VodPosterTargetState? {
        val state = view.tag as? ViewState ?: return null
        return VodPosterTargetState(
            siteKey = state.siteKey,
            url = state.url,
            targetWidthPx = state.targetWidthPx,
            targetHeightPx = state.targetHeightPx,
            displayed = state.displayed,
        )
    }

    /** 列表项离屏 / 暂停时移除订阅，保留目标标记与当前 Drawable 供返回后无闪烁复用。 */
    fun cancel(view: ImageView): VodPosterCancelStats {
        val state = view.tag as? ViewState
        val tokenId = state?.tokenId ?: 0L
        state?.tokenId = 0L
        val stats = if (tokenId != 0L) {
            sharedCoordinator?.cancelToken(tokenId) ?: VodPosterCancelStats(0, 0)
        } else {
            VodPosterCancelStats(0, 0)
        }
        if (stats.totalCancelled > 0) {
            Log.d(
                TAG,
                "cancelled_in_flight_count=${stats.cancelledInFlightCount} cancelled_queued_count=${stats.cancelledQueuedCount}",
            )
        }
        return stats
    }

    /** 列表项回收时取消订阅并清空目标标记，防止复用为新作品时被误判为同图。 */
    fun reset(view: ImageView) {
        cancel(view)
        view.tag = null
    }

    /** 暂停或销毁当前页面 Scope 的所有海报请求（可保活 [keepUrl] 给 L2 合并）。 */
    fun cancelScope(keepUrl: String? = null): VodPosterCancelStats {
        val stats = sharedCoordinator?.cancelScope(scopeId, keepUrl) ?: VodPosterCancelStats(0, 0)
        if (stats.totalCancelled > 0) {
            Log.d(
                TAG,
                "scope cancel cancelled_in_flight_count=${stats.cancelledInFlightCount} cancelled_queued_count=${stats.cancelledQueuedCount}",
            )
        }
        return stats
    }

    /** 当前共享引擎的在途与排队统计（仅用于诊断日志）。 */
    fun queueStats(): VodPosterQueueStats =
        sharedCoordinator?.queueStats() ?: VodPosterQueueStats(0, 0)

    /** 仅取消本页面 Scope，不关闭进程级共享线程池。 */
    fun shutdown() {
        cancelScope(keepUrl = null)
    }

    companion object {
        private const val TAG = "VodPosterLoader"
        const val SHARED_CONCURRENCY: Int = 4
        private const val MAX_FETCH_ATTEMPTS: Int = 2
        private const val RETRY_BACKOFF_MS: Long = 250L
        private val TRANSIENT_STATUSES: Set<Int> = setOf(408, 425, 429, 500, 502, 503, 504)
        private const val CONNECT_TIMEOUT_MS: Int = 10_000
        private const val READ_TIMEOUT_MS: Int = 10_000
        private const val LEGACY_SITE_KEY: String = "legacy-unscoped"

        private val scopeSeq = AtomicLong(0L)
        private val tokenSeq = AtomicLong(0L)
        private val sharedExecutor: ExecutorService = Executors.newFixedThreadPool(SHARED_CONCURRENCY) { r ->
            Thread(r, "livetv-vod-poster").apply { isDaemon = true }
        }

        @Volatile
        private var sharedCoordinator: VodPosterFlightCoordinator<Bitmap>? = null

        private fun getOrCreateCoordinator(
            caches: VodPosterCaches,
            main: Handler,
        ): VodPosterFlightCoordinator<Bitmap> {
            sharedCoordinator?.let { return it }
            return synchronized(this) {
                sharedCoordinator ?: VodPosterFlightCoordinator<Bitmap>(
                    executor = sharedExecutor,
                    fetchBytes = { url, isCancelled, onCancelHook ->
                        fetchWithRetry(url, isCancelled, onCancelHook)
                    },
                    diskGet = { key -> caches.disk.get(key) },
                    diskPut = { key, bytes -> caches.disk.put(key, bytes) },
                    diskRemove = { key -> caches.disk.remove(key) },
                    isCoolingDown = { key -> caches.cooldown.isCoolingDown(key) },
                    markCooldown = { key -> caches.cooldown.markFailed(key) },
                    decode = { bytes, tw, th -> decodeSampled(bytes, tw, th) },
                    memoryPut = { key, tw, bmp -> caches.memory.put(caches.memoryKey(key, tw), bmp) },
                    deliver = { sub, bmp, source -> main.post { sub.callback(bmp, source) } },
                ).also { sharedCoordinator = it }
            }
        }

        private fun fetchWithRetry(
            url: String,
            isCancelled: () -> Boolean,
            onCancelHook: (() -> Unit) -> Unit,
        ): Pair<ByteArray?, Int> {
            var last: Pair<ByteArray?, Int> = null to -1
            repeat(MAX_FETCH_ATTEMPTS) { attempt ->
                if (isCancelled()) return null to -1
                last = try {
                    fetchChecked(url, isCancelled, onCancelHook)
                } catch (error: Exception) {
                    if (isCancelled()) return null to -1
                    Log.w(TAG, "poster fetch failed: ${error.javaClass.simpleName}")
                    null to -1
                }
                if (isCancelled()) return null to -1
                val (bytes, status) = last
                if (bytes != null || (status != -1 && status !in TRANSIENT_STATUSES)) {
                    return last
                }
                if (attempt < MAX_FETCH_ATTEMPTS - 1) {
                    try {
                        Thread.sleep(RETRY_BACKOFF_MS * (attempt + 1))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return null to -1
                    }
                }
            }
            return last
        }

        private fun fetchChecked(
            url: String,
            isCancelled: () -> Boolean,
            onCancelHook: (() -> Unit) -> Unit,
        ): Pair<ByteArray?, Int> {
            var current = url
            repeat(VodHostWiring.POSTER_MAX_REDIRECTS + 1) {
                if (isCancelled()) return null to -1
                if (!VodUrlSafetyPolicy.isAllowed(current)) return null to -1
                val connection = URL(current).openConnection() as HttpURLConnection
                onCancelHook { runCatching { connection.disconnect() } }
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_TIMEOUT_MS
                connection.readTimeout = READ_TIMEOUT_MS
                connection.requestMethod = "GET"
                val status = connection.responseCode
                if (isCancelled()) {
                    runCatching { connection.disconnect() }
                    return null to -1
                }
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location")
                    runCatching { connection.inputStream.close() }
                    if (location.isNullOrBlank()) return null to status
                    current = URL(URL(current), location).toString()
                    return@repeat
                }
                if (status !in 200..299) {
                    runCatching { connection.errorStream?.close() }
                    Log.w(TAG, "poster fetch status=$status")
                    return null to status
                }
                return connection.inputStream.use { stream ->
                    readCapped(stream, isCancelled) to status
                }
            }
            return null to -1
        }

        private fun readCapped(input: InputStream, isCancelled: () -> Boolean): ByteArray {
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                if (isCancelled()) throw InterruptedException("poster load cancelled")
                val read = input.read(chunk)
                if (read < 0) break
                total += read
                if (total > VodHostWiring.POSTER_MAX_BYTES) throw IllegalStateException("poster too large")
                out.write(chunk, 0, read)
            }
            return out.toByteArray()
        }

        private fun decodeSampled(bytes: ByteArray, targetWidthPx: Int, targetHeightPx: Int): Bitmap? {
            return try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                var sample = 1
                if (targetWidthPx > 0 && targetHeightPx > 0) {
                    while (bounds.outWidth / (sample * 2) >= targetWidthPx &&
                        bounds.outHeight / (sample * 2) >= targetHeightPx
                    ) {
                        sample *= 2
                    }
                } else {
                    val maxEdge = maxOf(bounds.outWidth, bounds.outHeight)
                    while (maxEdge / sample > VodHostWiring.POSTER_TARGET_EDGE_PX) sample *= 2
                }
                val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }
}
