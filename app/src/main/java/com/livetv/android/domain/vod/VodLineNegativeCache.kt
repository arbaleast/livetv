package com.livetv.android.domain.vod

/**
 * 短期负缓存逻辑键（纯 Kotlin）。
 *
 * 仅以 `siteKey + lineId`（非 URL、非凭据）建键，严禁传入完整签名 URL 或带查询串的地址，
 * 避免查询参数变化导致缓存穿透或凭据泄漏。
 */
data class VodLineNegativeKey(
    val siteKey: String,
    val lineId: String,
) {
    init {
        require(siteKey.isNotBlank()) { "siteKey must not be blank" }
        require(lineId.isNotBlank()) { "lineId must not be blank" }
        require(
            !lineId.contains("://") && !lineId.contains('?') && !lineId.contains('&'),
        ) { "lineId must be a stable logical identifier, not a URL or query string" }
        val trimmedLineId = lineId.trim()
        require(!PURE_INDEX_PATTERN.matches(trimmedLineId)) {
            "lineId must not be a pure index fallback: $lineId"
        }
        require(!trimmedLineId.startsWith(":") && !trimmedLineId.startsWith("|")) {
            "lineId must not have an empty providerId prefix: $lineId"
        }
    }

    companion object {
        private val PURE_INDEX_PATTERN = Regex("^(?:\\d+|line-\\d+)$", RegexOption.IGNORE_CASE)

        /**
         * 构造稳定逻辑键 `(siteKey, providerId, sourceId, episodeId, normalizedRouteKey)`。
         *
         * 显式拒绝空 `providerId`、纯下标退化键及带 URL/query 特征的参数。
         */
        fun fromStableIdentity(
            siteKey: String,
            providerId: String,
            sourceId: String,
            episodeId: String,
            normalizedRouteKey: String = "",
        ): VodLineNegativeKey {
            val s = siteKey.trim()
            val p = providerId.trim()
            val src = sourceId.trim()
            val ep = episodeId.trim()
            val route = normalizedRouteKey.trim()
            require(s.isNotEmpty()) { "siteKey must not be blank" }
            require(p.isNotEmpty()) { "providerId must not be blank" }
            require(!PURE_INDEX_PATTERN.matches(p)) { "providerId must not be a pure index fallback" }
            require(src.isNotEmpty()) { "sourceId must not be blank" }
            require(ep.isNotEmpty()) { "episodeId must not be blank" }
            val parts = buildList {
                add(p)
                add(src)
                add(ep)
                if (route.isNotEmpty()) add(route)
            }
            parts.forEach { part ->
                require(!part.contains("://") && !part.contains('?') && !part.contains('&')) {
                    "logical key part must not contain URL or query characters"
                }
            }
            return VodLineNegativeKey(siteKey = s, lineId = parts.joinToString("|"))
        }
    }
}

/**
 * 会话内线路短期负缓存（纯 Kotlin，仅驻留进程内存，零 Android 依赖）。
 *
 * - 由单调时钟 [clockMs] 驱动短 TTL 与固定容量上限（超限淘汰最旧条目），到期自动失效；
 * - 写入边界严格防误杀：无网络 / 本地 DNS 故障（[VodSiteError.NetworkUnavailable]）、
 *   单次瞬时超时（[VodSiteError.Timeout]）、用户主动取消（`userCancelled = true`）与
 *   尚未消耗重取预算的 [VodSiteError.SignedUrlExpired] 绝不写入负缓存；
 * - 支持按单线路（手动重试 / L3 人工切回）或按站点（[invalidateSite]）立即清除。
 */
class VodLineNegativeCache(
    private val clockMs: () -> Long,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    init {
        require(ttlMs > 0L) { "ttlMs must be positive" }
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    private data class Entry(
        val expiresAtMs: Long,
        val reason: VodSiteError,
    )

    private val entries = LinkedHashMap<VodLineNegativeKey, Entry>(16, 0.75f, true)

    /** 判断某次失败是否属于可写入负缓存的确定性失效。 */
    fun shouldCacheFailure(
        error: VodSiteError,
        userCancelled: Boolean = false,
    ): Boolean {
        if (userCancelled) return false
        return when (error) {
            VodSiteError.NetworkUnavailable -> false
            is VodSiteError.Timeout -> false
            VodSiteError.SignedUrlExpired -> false
            is VodSiteError.AmbiguousMatch -> false
            VodSiteError.NoTrustedMatch -> false
            is VodSiteError.HttpStatus -> error.code == 403 || error.code == 404 || error.code == 410
            is VodSiteError.ContractMismatch -> true
            VodSiteError.GeoOrRoleBlocked -> true
            is VodSiteError.TlsOrSafetyReject -> true
            VodSiteError.EmptyPlayableSources -> true
        }
    }

    /**
     * 按写入边界记录线路失效；非确定性故障（无网 / DNS / 瞬时超时 / 用户取消）直接忽略并返回 false。
     */
    @Synchronized
    fun recordFailure(
        key: VodLineNegativeKey,
        error: VodSiteError,
        userCancelled: Boolean = false,
    ): Boolean {
        if (!shouldCacheFailure(error, userCancelled)) return false
        val now = clockMs()
        pruneExpiredLocked(now)
        entries[key] = Entry(expiresAtMs = now + ttlMs, reason = error)
        while (entries.size > maxEntries) {
            val eldest = entries.entries.iterator().next().key
            entries.remove(eldest)
        }
        return true
    }

    /** 便捷重载：按 `siteKey + lineId` 记录失败。 */
    fun recordFailure(
        siteKey: String,
        lineId: String,
        error: VodSiteError,
        userCancelled: Boolean = false,
    ): Boolean = recordFailure(VodLineNegativeKey(siteKey, lineId), error, userCancelled)

    /** 命中且未过 TTL 返回 true；已过期条目同步惰性清理。 */
    @Synchronized
    fun isNegative(key: VodLineNegativeKey): Boolean {
        val entry = entries[key] ?: return false
        val now = clockMs()
        if (now >= entry.expiresAtMs) {
            entries.remove(key)
            return false
        }
        return true
    }

    /** 便捷重载：按 `siteKey + lineId` 查询是否命中短期负缓存。 */
    fun isNegative(siteKey: String, lineId: String): Boolean =
        isNegative(VodLineNegativeKey(siteKey, lineId))

    /** 用户手动点重试或人工切回该线路时立即清除。 */
    @Synchronized
    fun invalidate(siteKey: String, lineId: String) {
        entries.remove(VodLineNegativeKey(siteKey, lineId))
    }

    /** 站点失效/刷新时清除该站所有负缓存条目。 */
    @Synchronized
    fun invalidateSite(siteKey: String) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().key.siteKey == siteKey) {
                iterator.remove()
            }
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun size(): Int {
        pruneExpiredLocked(clockMs())
        return entries.size
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMs >= iterator.next().value.expiresAtMs) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 120_000L
        const val DEFAULT_MAX_ENTRIES: Int = 128
    }
}
