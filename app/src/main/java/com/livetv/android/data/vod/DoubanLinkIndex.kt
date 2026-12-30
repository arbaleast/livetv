package com.livetv.android.data.vod

import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
    /** 合并写防抖窗口；0 表示不做延迟，直接交给执行器合并。 */
    private val debounceMs: Long = DEFAULT_PERSIST_DEBOUNCE_MS,
    /**
     * 合并落盘使用的单线程执行器；测试可注入手动执行器验证异步合并与 flush。
     * 默认线程为 daemon，避免测试或进程退出被持久化线程阻塞。
     */
    private val persistExecutor: Executor = sharedPersistExecutor,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(debounceMs >= 0L) { "debounceMs must be non-negative" }
    }

    /** 只保护内存状态，绝不在持锁期间做文件 IO。 */
    private val stateLock = Any()

    /** 只串行化文件读写；不与 stateLock 嵌套持有。 */
    private val ioLock = Any()

    @Volatile
    private var loaded = false
    private val entries = LinkedHashMap<String, DoubanLinkEntry>(16, 0.75f, true)
    private var dirty = false
    private var version = 0L
    private var lastWrittenVersion = 0L
    private val flushScheduled = AtomicBoolean(false)
    private val debounceLock = Any()
    private var pendingDebounce: ScheduledFuture<*>? = null

    /** 查询有效记录；负缓存过期或指纹/版本不匹配时提前失效并淘汰旧负缓存。 */
    fun lookup(
        workKey: String,
        tmdbFingerprint: String?,
        matcherVersion: Int,
    ): DoubanLinkEntry? {
        ensureLoaded()
        var changed = false
        val result = synchronized(stateLock) {
            val entry = entries[workKey] ?: return@synchronized null
            val now = clockMs()
            val isManual = entry.status == DoubanLinkStatus.MANUAL
            val fingerprintMatches = isManual ||
                tmdbFingerprint == null ||
                entry.tmdbFingerprint == tmdbFingerprint
            val versionMatches = isManual || entry.matcherVersion >= matcherVersion
            if (!fingerprintMatches || !versionMatches) {
                if (entry.isNegative()) {
                    entries.remove(workKey)
                    markDirtyLocked()
                    changed = true
                }
                return@synchronized null
            }
            if (isExpired(entry, now)) {
                entries.remove(workKey)
                markDirtyLocked()
                changed = true
                return@synchronized null
            }
            entry
        }
        // 普通命中只读内存；只有真正淘汰条目时才异步合并落盘。
        if (changed) requestPersist()
        return result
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
        val recorded = put(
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
        if (recorded) flush()
        return recorded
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
    fun put(entry: DoubanLinkEntry): Boolean {
        ensureLoaded()
        val accepted = synchronized(stateLock) {
            val existing = entries[entry.workKey]
            if (existing?.status == DoubanLinkStatus.MANUAL && entry.status != DoubanLinkStatus.MANUAL) {
                return false
            }
            entries.remove(entry.workKey)
            entries[entry.workKey] = entry
            trimLocked()
            markDirtyLocked()
            true
        }
        if (accepted) requestPersist()
        return accepted
    }

    /** 批量写入并统一裁剪/落盘，供导入与批量回填使用。 */
    fun putAll(newEntries: List<DoubanLinkEntry>): Boolean {
        ensureLoaded()
        if (newEntries.isEmpty()) return true
        synchronized(stateLock) {
            newEntries.forEach { entry ->
                val existing = entries[entry.workKey]
                if (existing?.status == DoubanLinkStatus.MANUAL && entry.status != DoubanLinkStatus.MANUAL) {
                    return@forEach
                }
                entries.remove(entry.workKey)
                entries[entry.workKey] = entry
            }
            trimLocked()
            markDirtyLocked()
        }
        requestPersist()
        return true
    }

    /** 404 仅失效对应 LINKED 映射；MANUAL 与负缓存不受影响。 */
    fun invalidateLinked(workKey: String, doubanId: String? = null): Boolean {
        ensureLoaded()
        val changed = synchronized(stateLock) {
            val entry = entries[workKey] ?: return@synchronized false
            if (entry.status != DoubanLinkStatus.LINKED) return@synchronized false
            if (doubanId != null && entry.doubanId != doubanId) return@synchronized false
            entries.remove(workKey)
            markDirtyLocked()
            true
        }
        if (changed) requestPersist()
        return changed
    }

    fun remove(workKey: String): Boolean {
        ensureLoaded()
        val removed = synchronized(stateLock) {
            val existed = entries.remove(workKey) != null
            if (existed) markDirtyLocked()
            existed
        }
        if (removed) requestPersist()
        return removed
    }

    fun clear(): Boolean {
        ensureLoaded()
        synchronized(stateLock) {
            entries.clear()
            markDirtyLocked()
        }
        return flush()
    }

    fun snapshot(): List<DoubanLinkEntry> {
        ensureLoaded()
        return synchronized(stateLock) {
            entries.values.toList()
        }
    }

    /** 等待当前状态同步落盘；供测试与需要确定持久化结果的调用方使用。 */
    fun flush(): Boolean {
        ensureLoaded()
        val pending = synchronized(stateLock) {
            dirty = false
            version to entries.values.toList()
        }
        val flushed = writeSnapshot(pending.first, pending.second)
        // 通知可能已排队的异步任务在下一轮看到无脏数据后自行退出。
        return flushed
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

    fun size(): Int {
        ensureLoaded()
        return synchronized(stateLock) {
            entries.size
        }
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

    /**
     * 懒加载：读取只持 ioLock，解析完成后释放 ioLock，再持 stateLock 应用内存状态。
     * 两个锁不会嵌套持有，避免后台落盘与查询互相阻塞。
     */
    private fun ensureLoaded() {
        if (loaded) return
        val diskEntries = synchronized(ioLock) { readEntriesLocked() }
        synchronized(stateLock) {
            if (loaded) return
            loaded = true
            entries.clear()
            diskEntries.forEach { entry -> entries[entry.workKey] = entry }
            trimLocked()
        }
    }

    private fun readEntriesLocked(): List<DoubanLinkEntry> {
        if (!file.isFile) return emptyList()
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        if (text.isNullOrBlank()) return emptyList()
        val root = runCatching { JSONObject(text) }.getOrNull()
        if (root == null || root.optInt("schemaVersion", -1) != SCHEMA_VERSION) {
            runCatching { file.delete() }
            return emptyList()
        }
        val array = root.optJSONArray("entries") ?: run {
            runCatching { file.delete() }
            return emptyList()
        }
        val result = ArrayList<DoubanLinkEntry>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val entry = parseEntry(obj) ?: continue
            result.add(entry)
        }
        return result
    }

    /** 调用方必须持有 stateLock。 */
    private fun markDirtyLocked() {
        version++
        dirty = true
    }

    /** 防抖窗口内的连续修改只保留一个待写任务；任务内部再循环 drain 最新快照。 */
    private fun requestPersist() {
        if (debounceMs == 0L) {
            if (!flushScheduled.compareAndSet(false, true)) return
            submitPersistDrain()
            return
        }
        synchronized(debounceLock) {
            pendingDebounce?.cancel(false)
            pendingDebounce = try {
                sharedPersistScheduler.schedule(
                    { submitPersistDrain() },
                    debounceMs,
                    TimeUnit.MILLISECONDS,
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun submitPersistDrain() {
        try {
            persistExecutor.execute { drainPersistQueue() }
        } catch (_: Exception) {
            flushScheduled.set(false)
        }
    }

    private fun drainPersistQueue() {
        while (true) {
            val pending = synchronized(stateLock) {
                if (!dirty) {
                    flushScheduled.set(false)
                    null
                } else {
                    dirty = false
                    version to entries.values.toList()
                }
            } ?: return
            writeSnapshot(pending.first, pending.second)
        }
    }

    private fun writeSnapshot(snapshotVersion: Long, snapshot: List<DoubanLinkEntry>): Boolean =
        synchronized(ioLock) {
            if (snapshotVersion <= lastWrittenVersion) return@synchronized true
            val parent = file.absoluteFile.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                return@synchronized false
            }
            val array = JSONArray()
            snapshot.forEach { array.put(encodeEntry(it)) }
            val root = JSONObject().apply {
                put("schemaVersion", SCHEMA_VERSION)
                put("entries", array)
            }
            val tmp = File(parent, "${file.name}.tmp${System.nanoTime()}")
            try {
                tmp.writeText(root.toString(), Charsets.UTF_8)
                if (tmp.renameTo(file)) {
                    lastWrittenVersion = snapshotVersion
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
        const val DEFAULT_PERSIST_DEBOUNCE_MS: Long = 600L

        private val sharedPersistScheduler: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "douban-link-debounce").apply { isDaemon = true }
            }
        }

        private val sharedPersistExecutor: Executor by lazy {
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "douban-link-persist").apply { isDaemon = true }
            }
        }
    }
}
