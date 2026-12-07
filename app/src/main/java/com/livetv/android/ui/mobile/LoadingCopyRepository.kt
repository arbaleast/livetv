package com.livetv.android.ui.mobile

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本地持久化缓存条目（纯 Kotlin）。
 */
data class CachedLoadingCopy(
    val rawJson: String,
    val etag: String?,
    val fetchedAtMs: Long,
    val ttlSeconds: Long,
)

/**
 * 本地持久化存储接口（纯 Kotlin，便于 JVM 单测）。
 */
interface LoadingCopyStore {
    fun read(): CachedLoadingCopy?
    fun write(entry: CachedLoadingCopy): Boolean
    fun clear()
}

/**
 * 基于 `filesDir` 的原子落盘实现：写同目录 `.tmp` → `flush` → `sync` → `renameTo` 覆盖；
 * 损坏时静默删除并回退内置兜底。
 */
class FileLoadingCopyStore(
    private val cacheFile: File,
) : LoadingCopyStore {

    override fun read(): CachedLoadingCopy? {
        if (!cacheFile.isFile) return null
        return try {
            val text = cacheFile.readText(StandardCharsets.UTF_8)
            val obj = JSONObject(text)
            val rawJson = obj.optString("rawJson", "")
            if (rawJson.isBlank()) {
                clear()
                return null
            }
            val etag = obj.optString("etag", "").trim().takeIf { it.isNotEmpty() }
            val fetchedAtMs = obj.optLong("fetchedAtMs", 0L)
            val ttlSeconds = obj.optLong("ttlSeconds", LoadingCopyJsonParser.DEFAULT_TTL_SECONDS)
            CachedLoadingCopy(
                rawJson = rawJson,
                etag = etag,
                fetchedAtMs = fetchedAtMs,
                ttlSeconds = if (ttlSeconds > 0L) ttlSeconds else LoadingCopyJsonParser.DEFAULT_TTL_SECONDS,
            )
        } catch (_: Throwable) {
            clear()
            null
        }
    }

    override fun write(entry: CachedLoadingCopy): Boolean {
        val parent = cacheFile.parentFile ?: return false
        if (!parent.exists() && !parent.mkdirs()) return false
        val tmpFile = File(parent, "${cacheFile.name}.tmp")
        return try {
            val envelope = JSONObject().apply {
                put("etag", entry.etag ?: JSONObject.NULL)
                put("fetchedAtMs", entry.fetchedAtMs)
                put("ttlSeconds", entry.ttlSeconds)
                put("rawJson", entry.rawJson)
            }.toString()
            FileOutputStream(tmpFile).use { fos ->
                fos.write(envelope.toByteArray(StandardCharsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (cacheFile.exists()) {
                cacheFile.delete()
            }
            if (!tmpFile.renameTo(cacheFile)) {
                tmpFile.delete()
                false
            } else {
                true
            }
        } catch (_: Throwable) {
            runCatching { tmpFile.delete() }
            false
        }
    }

    override fun clear() {
        runCatching { cacheFile.delete() }
        cacheFile.parentFile?.let { parent ->
            runCatching { File(parent, "${cacheFile.name}.tmp").delete() }
        }
    }
}

/**
 * 手机端切台加载文案仓库：
 * - 初始化时在后台线程预热本地缓存，未就绪前无缝返回内置兜底；
 * - 切台路径仅同步读取 `@Volatile` 不可变快照，零磁盘/网络 IO；
 * - 后台异步刷新受 TTL 节流与 `inFlight` 单飞去重保护。
 */
class LoadingCopyRepository(
    private val defaultUrl: String = "",
    private val currentAppVersionCode: Int,
    private val store: LoadingCopyStore,
    private val fetcher: LoadingCopyHttpFetcher,
    private val urlOverrideProvider: () -> String? = { null },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val executor: Executor = DEFAULT_EXECUTOR,
    private val logSink: LogSink = NoOpLogSink,
    preloadAsync: Boolean = true,
) {

    enum class Source {
        BUILTIN,
        CACHE,
        REMOTE,
    }

    data class Snapshot(
        val config: LoadingCopyConfig?,
        val source: Source,
        val etag: String?,
        val fetchedAtMs: Long,
        val ttlSeconds: Long,
    )

    @Volatile
    private var snapshot: Snapshot = Snapshot(
        config = null,
        source = Source.BUILTIN,
        etag = null,
        fetchedAtMs = 0L,
        ttlSeconds = LoadingCopyJsonParser.DEFAULT_TTL_SECONDS,
    )

    private val inFlight = AtomicBoolean(false)

    init {
        if (preloadAsync) {
            executor.execute { preloadFromStore() }
        } else {
            preloadFromStore()
        }
    }

    fun currentSnapshot(): Snapshot = snapshot

    fun effectiveUrl(): String =
        urlOverrideProvider()?.trim()?.takeIf { it.isNotEmpty() } ?: defaultUrl.trim()

    fun preloadFromStore() {
        val cached = runCatching { store.read() }.getOrNull() ?: return
        val parsed = LoadingCopyJsonParser.parse(cached.rawJson, currentAppVersionCode)
        if (parsed == null) {
            store.clear()
            return
        }
        snapshot = Snapshot(
            config = parsed,
            source = Source.CACHE,
            etag = cached.etag,
            fetchedAtMs = cached.fetchedAtMs,
            ttlSeconds = cached.ttlSeconds,
        )
    }

    fun refreshIfNeededAsync(
        force: Boolean = false,
        onComplete: ((updated: Boolean) -> Unit)? = null,
    ) {
        val url = effectiveUrl()
        if (url.isEmpty()) {
            onComplete?.invoke(false)
            return
        }
        val current = snapshot
        if (!force && current.config != null) {
            val ageMs = nowMs() - current.fetchedAtMs
            if (ageMs in 0L until (current.ttlSeconds * 1_000L)) {
                onComplete?.invoke(false)
                return
            }
        }
        if (!inFlight.compareAndSet(false, true)) {
            onComplete?.invoke(false)
            return
        }
        executor.execute {
            var updated = false
            try {
                updated = refreshSync(url = url, force = force)
            } finally {
                inFlight.set(false)
                onComplete?.invoke(updated)
            }
        }
    }

    private fun refreshSync(url: String, force: Boolean): Boolean {
        val current = snapshot
        val ifNoneMatch = if (force) null else current.etag
        return when (val result = fetcher.fetch(url, ifNoneMatch)) {
            is LoadingCopyFetchResult.Success -> {
                val parsed = LoadingCopyJsonParser.parse(result.body, currentAppVersionCode)
                if (parsed == null) {
                    logSink.w(LogTag.UI_MOBILE) { "loading copy ignored: invalid or incompatible json" }
                    false
                } else {
                    val now = nowMs()
                    val entry = CachedLoadingCopy(
                        rawJson = result.body,
                        etag = result.etag,
                        fetchedAtMs = now,
                        ttlSeconds = parsed.ttlSeconds,
                    )
                    store.write(entry)
                    snapshot = Snapshot(
                        config = parsed,
                        source = Source.REMOTE,
                        etag = result.etag,
                        fetchedAtMs = now,
                        ttlSeconds = parsed.ttlSeconds,
                    )
                    logSink.i(LogTag.UI_MOBILE) { "loading copy updated from remote ttl=${parsed.ttlSeconds}s" }
                    true
                }
            }

            is LoadingCopyFetchResult.NotModified -> {
                val existing = store.read() ?: return false
                val now = nowMs()
                val newEtag = result.etag ?: existing.etag
                val renewed = existing.copy(etag = newEtag, fetchedAtMs = now)
                store.write(renewed)
                snapshot = current.copy(
                    etag = newEtag,
                    fetchedAtMs = now,
                )
                logSink.d(LogTag.UI_MOBILE) { "loading copy 304 not modified, ttl renewed" }
                true
            }

            is LoadingCopyFetchResult.Failed -> {
                logSink.d(LogTag.UI_MOBILE) { "loading copy fetch skipped/failed: ${result.reason}" }
                false
            }
        }
    }

    fun clearCache() {
        store.clear()
        snapshot = Snapshot(
            config = null,
            source = Source.BUILTIN,
            etag = null,
            fetchedAtMs = 0L,
            ttlSeconds = LoadingCopyJsonParser.DEFAULT_TTL_SECONDS,
        )
    }

    companion object {
        private val DEFAULT_EXECUTOR: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "loading-copy-io").apply { isDaemon = true }
        }
    }
}
