package com.livetv.android.domain.vod

/**
 * 预读清单的一次性交接项。
 *
 * `finalPlaylistUrl` 是重定向后的最终 playlist URI；Media3 必须用它解析相对 TS 与
 * `enc.key`，不能使用重定向前地址。该对象只在内存中短暂存在，不写入磁盘或缓存。
 */
data class VodOneShotManifestEntry(
    val siteKey: String,
    val generation: Long,
    val sessionKey: String,
    val manifestText: String,
    val finalPlaylistUrl: String,
    val expiresAtMs: Long,
)

/**
 * 纯内存单次清单交接槽位。
 *
 * 以 `(generation, sessionKey)` 定位；使用 `VodKeys.catalogKey` 的长度前缀编码避免
 * 分隔符碰撞。消费即删除，过期或世代不匹配即拒绝；容量上限采用最旧插入淘汰。
 */
class VodOneShotManifestHandoff(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxTtlMs: Long = DEFAULT_MAX_TTL_MS,
    private val maxManifestBytes: Int = DEFAULT_MAX_MANIFEST_BYTES,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxTtlMs > 0L) { "maxTtlMs must be positive" }
        require(maxManifestBytes > 0) { "maxManifestBytes must be positive" }
    }

    private val entries = LinkedHashMap<String, VodOneShotManifestEntry>()

    @Synchronized
    fun put(entry: VodOneShotManifestEntry): Boolean {
        val now = clockMs()
        if (entry.generation < 0L ||
            entry.siteKey.isBlank() ||
            entry.sessionKey.isBlank() ||
            entry.expiresAtMs <= now ||
            entry.manifestText.isBlank() ||
            entry.manifestText.toByteArray(Charsets.UTF_8).size > maxManifestBytes ||
            !VodUrlSafetyPolicy.isAllowed(entry.finalPlaylistUrl)
        ) {
            return false
        }
        clearExpired(now)
        val capped = entry.copy(
            expiresAtMs = minOf(entry.expiresAtMs, now + maxTtlMs),
        )
        val key = key(capped.generation, capped.sessionKey)
        entries.remove(key)
        entries[key] = capped
        while (entries.size > maxEntries) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
        return true
    }

    /**
     * 只查看不消费：供 DataSource 在决定是否为某次 playlist 请求走交接前校验 URL。
     * 命中条件与 [take] 完全一致，不会清世代旧项，也不会删除过期项。
     */
    @Synchronized
    fun peek(
        generation: Long,
        sessionKey: String,
        nowMs: Long = clockMs(),
    ): VodOneShotManifestEntry? {
        val exact = entries[key(generation, sessionKey)] ?: return null
        return if (exact.generation == generation &&
            exact.sessionKey == sessionKey &&
            nowMs < exact.expiresAtMs
        ) {
            exact
        } else {
            null
        }
    }

    /**
     * 取出并删除一次交接项。错误世代不会命中，并会清除该 session 下其他世代的旧项；
     * 过期项在返回前删除。重复调用返回 `null`。
     */
    @Synchronized
    fun take(
        generation: Long,
        sessionKey: String,
        nowMs: Long = clockMs(),
    ): VodOneShotManifestEntry? {
        val key = key(generation, sessionKey)
        val exact = entries.remove(key)
        if (exact != null) {
            return if (exact.generation == generation &&
                exact.sessionKey == sessionKey &&
                nowMs < exact.expiresAtMs
            ) {
                exact
            } else {
                null
            }
        }
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val candidate = iterator.next().value
            if (candidate.sessionKey == sessionKey && candidate.generation != generation) {
                iterator.remove()
            }
        }
        return null
    }

    @Synchronized
    fun clearSite(siteKey: String) {
        entries.entries.removeIf { it.value.siteKey == siteKey }
    }

    @Synchronized
    fun clearGeneration(generation: Long) {
        entries.entries.removeIf { it.value.generation == generation }
    }

    @Synchronized
    fun clearExpired(nowMs: Long = clockMs()) {
        entries.entries.removeIf { it.value.expiresAtMs <= nowMs }
    }

    @Synchronized
    fun size(): Int = entries.size

    private fun key(generation: Long, sessionKey: String): String =
        VodKeys.catalogKey(
            siteKey = "manifest-handoff",
            categoryId = generation.toString(),
            pageCursor = sessionKey,
            filterDigest = "",
        )

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 16
        const val DEFAULT_MAX_TTL_MS: Long = 30_000L
        const val DEFAULT_MAX_MANIFEST_BYTES: Int = 2 * 1024 * 1024
    }
}
