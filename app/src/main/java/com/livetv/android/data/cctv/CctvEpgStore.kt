package com.livetv.android.data.cctv

import com.livetv.android.domain.epg.CctvEpgProgram
import java.util.concurrent.ConcurrentHashMap

/**
 * 纯内存节目缓存条目（按 epgId 归档）。
 *
 * [fetchedAtEpochMillis] 是成功抓取的时钟时刻，用于 TTL 判过期；缓存不含世代，
 * 因此不会因切台世代变化丢弃合法数据——那是 UI 侧的职责。
 */
data class CachedCctvEpg(
    val programs: List<CctvEpgProgram>,
    val fetchedAtEpochMillis: Long,
)

/**
 * CCTV EPG 进程内缓存（纯 Kotlin，可 JVM 单测）。
 *
 * 只做三件事：按 epgId 存解析结果 + 时间戳、TTL 判过期、合法响应落缓存。
 * 不碰网络、不落磁盘、不持有世代。多频道各自独立，切回复用旧台合法缓存由「是否过期」决定。
 */
class CctvEpgStore(
    private val ttlMs: Long = EPG_CACHE_TTL_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {

    private val entries = ConcurrentHashMap<String, CachedCctvEpg>()

    /**
     * 读有效缓存：过期或不存在返回 null，并顺手淘汰过期条目，避免脏数据长期驻留。
     * `nowMs - fetchedAt` 为负（时钟回拨）同样视为过期。
     */
    fun get(epgId: String): CachedCctvEpg? {
        val entry = entries[epgId] ?: return null
        val age = nowMs() - entry.fetchedAtEpochMillis
        if (age !in 0L until ttlMs) {
            entries.remove(epgId, entry)
            return null
        }
        return entry
    }

    /** 读取有效节目列表，未命中返回空列表。 */
    fun programs(epgId: String): List<CctvEpgProgram> = get(epgId)?.programs ?: emptyList()

    /** 成功且业务有效：按 epgId 覆盖写入并刷新时间戳。 */
    fun putValid(epgId: String, programs: List<CctvEpgProgram>) {
        entries[epgId] = CachedCctvEpg(programs = programs.toList(), fetchedAtEpochMillis = nowMs())
    }

    /**
     * 成功但业务为空：仅当当前无有效缓存时记一条空命中，避免覆盖已有的有效缓存。
     */
    fun recordEmptyIfAbsent(epgId: String) {
        if (get(epgId) != null) return
        entries.putIfAbsent(epgId, CachedCctvEpg(programs = emptyList(), fetchedAtEpochMillis = nowMs()))
    }

    fun clear(epgId: String) {
        entries.remove(epgId)
    }

    fun clearAll() {
        entries.clear()
    }

    companion object {
        /** 覆盖一次直播窗口后过期重取：10 分钟，介于单档节目时长与实时性之间。 */
        const val EPG_CACHE_TTL_MS: Long = 10 * 60 * 1_000L
    }
}
