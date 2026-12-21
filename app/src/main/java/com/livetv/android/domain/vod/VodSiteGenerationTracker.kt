package com.livetv.android.domain.vod

/**
 * 站点请求世代管理。
 *
 * 同一站点的请求在发起时记录当前世代；`invalidateSite` 同步递增世代后，旧世代的
 * 在途结果都会被判定为过期，调用方据此丢弃结果而不影响其他站点。
 */
class VodSiteGenerationTracker {
    private val lock = Any()
    private val generations = mutableMapOf<String, Long>()

    fun currentGeneration(siteKey: String): Long = synchronized(lock) {
        generations[siteKey] ?: INITIAL_GENERATION
    }

    fun current(siteKey: String): Long = currentGeneration(siteKey)

    /** 递增指定站点世代并返回新值；其他站点世代不变。 */
    fun invalidateSite(siteKey: String): Long = synchronized(lock) {
        val next = (generations[siteKey] ?: INITIAL_GENERATION) + 1L
        generations[siteKey] = next
        next
    }

    fun beginRequest(siteKey: String): Long = currentGeneration(siteKey)

    fun isCurrent(siteKey: String, generation: Long): Boolean = synchronized(lock) {
        (generations[siteKey] ?: INITIAL_GENERATION) == generation
    }

    fun isStale(siteKey: String, generation: Long): Boolean = !isCurrent(siteKey, generation)

    /** 测试或完整重建注册表时清理进程内状态。 */
    fun clear() = synchronized(lock) {
        generations.clear()
    }

    companion object {
        const val INITIAL_GENERATION = 0L
    }
}
