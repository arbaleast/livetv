package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodKeys
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.VodSourceResolver

/**
 * 播放会话缓存协调器（data/vod，纯内存）。
 *
 * 实现 P1 的 [VodSourceResolver]：对 [VodSourceAdapter.resolve] 的无状态解析结果做
 * 进程内 TTL/LRU 缓存。`forceRefresh = true` 主动失效并覆盖对应缓存键，保证播放期
 * 401/403/410 重解析命中新结果而非刚失败的旧缓存。未命中或强制刷新时才委托适配器。
 *
 * 只驻留进程内存，不落盘：`VodResolvedSession` 含时效凭据与第三方地址，落盘会绕过
 * 有效期与合规边界。缓存键取长度前缀的 [VodKeys.sessionKey]，站点、作品、providerId、
 * 播放源、剧集与策略版本戳共同参与，杜绝分隔符歧义与旧策略会话复活。
 *
 * 按站失效不依赖字符串前缀：长度前缀键无法用 `sitePrefix` 匹配，改由每个条目自带的
 * `siteKey` 元数据判定归属，切站点只清目标站点的会话。
 *
 * 有效期折算（P1-2）：服务端 `expiresAtMs` 与 `resolvedAtMs` 同为绝对时钟，先折算为
 * `serverRemaining = expiresAtMs - resolvedAtMs`，再叠加到本类的单调时钟 `now` 上，
 * 与本地 TTL 取较小值。直接把绝对 `expiresAtMs` 与单调 `now` 比较会跨时钟基准失真。
 * 折算后已过期（`expiresAt <= clockMs()`）的结果不写入缓存。
 *
 * 失效代次（P1-2）：网络 I/O 在锁外执行，期间若发生 `invalidateSite`/`clearAll`
 * （或并发强制刷新）递增 [cacheEpoch]，则本次在途解析结果不再写回，避免把失效前的
 * 旧会话重新塞回缓存。
 *
 * 线程安全：accessOrder=true 的 LinkedHashMap 连读操作都会改链表，所有缓存读写与
 * 失效/清空都在同一把锁内；`adapter.resolve` 的网络 I/O 在锁外执行，避免跨集互相阻塞。
 *
 * @param clockMs 单调时钟注入，便于 JVM 单测推进时间；生产用 `SystemClock.elapsedRealtime`。
 * @param ttlMs 会话缓存有效期；阈值由调用方从参数唯一权威表注入，不在本类写死。
 * @param maxEntries LRU 容量上限；同样由调用方注入。
 * @param policyStamp 站点画像经 `VodKeys.policyStamp` 生成的策略戳，必须显式传入：缺省会让策略变更后的
 * 旧会话被新策略误用，故不提供静默默认值。
 */
class VodSessionCacheResolver(
    private val adapter: VodSourceAdapter,
    private val clockMs: () -> Long,
    private val ttlMs: Long,
    private val maxEntries: Int,
    private val policyStamp: String,
) : VodSourceResolver {

    private data class Entry(
        val session: VodResolvedSession,
        val expiresAt: Long,
        /** key -> siteKey 元数据：长度前缀键不能用 sitePrefix 前缀匹配，按此字段失效。 */
        val siteKey: String,
    )

    private data class Probe(
        val session: VodResolvedSession?,
        val hit: Boolean,
        val epoch: Long,
        val keyGeneration: Long,
    )

    /** accessOrder=true 实现 LRU；键为长度前缀的 sessionKey。所有访问受 [cacheLock] 保护。 */
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, Entry>(maxEntries, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > maxEntries
    }

    /** 失效/清空时递增；网络 I/O 前后比对，阻止在途旧结果写回。 */
    private var cacheEpoch: Long = 0L

    /**
     * 按缓存 key 隔离的强制刷新代次；只由 forceRefresh 递增。
     * 这样 key1 的强刷不会阻断 key2 的正常并发写回，同时仍能阻止慢普通请求覆盖强刷结果。
     */
    private val keyGenerations = HashMap<String, Long>()

    override fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult =
        resolveWithMeta(ref, forceRefresh).first

    /** 解析并返回 `(结果, sessionCacheHit)`，供起播诊断区分「解析缓存命中」与「候选缓存」。 */
    override fun resolveWithMeta(
        ref: VodEpisodeRef,
        forceRefresh: Boolean,
    ): Pair<VodResolveResult, Boolean> {
        val key = VodKeys.sessionKey(ref, ref.providerId, policyStamp)
        val now = clockMs()
        // 命中判定与代次快照在锁内完成；网络 I/O 放到锁外。
        val probe = synchronized(cacheLock) {
            val epoch = cacheEpoch
            val currentKeyGeneration = keyGenerations[key] ?: 0L
            if (!forceRefresh) {
                val found = cache[key]
                if (found != null && now < found.expiresAt) {
                    return@synchronized Probe(found.session, true, epoch, currentKeyGeneration)
                }
                if (found != null) cache.remove(key)
                Probe(null, false, epoch, currentKeyGeneration)
            } else {
                cache.remove(key)
                val nextKeyGeneration = currentKeyGeneration + 1L
                keyGenerations[key] = nextKeyGeneration
                Probe(null, false, epoch, nextKeyGeneration)
            }
        }
        if (probe.hit) return VodResolveResult.Success(probe.session!!) to true

        // 网络 I/O 不持缓存锁：不同剧集的解析互不阻塞；forceRefresh 穿透至适配器以绕过底层解析缓存。
        val result = adapter.resolve(ref, forceRefresh)
        if (result is VodResolveResult.Success) {
            val session = result.session
            // 服务端真实有效期优先：把绝对的 (expiresAtMs - resolvedAtMs) 折算到单调时钟，
            // 再与本地 TTL 取较小值，避免缓存越过凭据有效期，也避免跨时钟基准比较。
            val localExpiry = now + ttlMs
            val expiresAt = if (session.expiresAtMs != null) {
                val serverRemaining = session.expiresAtMs - session.resolvedAtMs
                minOf(localExpiry, now + serverRemaining)
            } else {
                localExpiry
            }
            if (expiresAt > clockMs()) {
                synchronized(cacheLock) {
                    // 失效发生在在途期间则丢弃本次结果，防止旧会话复活。
                    if (cacheEpoch == probe.epoch &&
                        (keyGenerations[key] ?: 0L) == probe.keyGeneration
                    ) {
                        cache[key] = Entry(session, expiresAt, ref.siteKey)
                    }
                }
            }
        }
        return result to false
    }

    /** 切站点或配置变更时按条目元数据只清理该站点的会话缓存，不影响其他站点。 */
    fun invalidateSite(siteKey: String) {
        synchronized(cacheLock) {
            cache.entries.removeAll { it.value.siteKey == siteKey }
            cacheEpoch++
        }
    }

    /** 全局清空只保留给内存紧张场景，不动随包配置。 */
    fun clearAll() {
        synchronized(cacheLock) {
            cache.clear()
            keyGenerations.clear()
            cacheEpoch++
        }
    }

    fun size(): Int = synchronized(cacheLock) { cache.size }
}
