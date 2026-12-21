package com.livetv.android.domain.vod.ui

/**
 * L1 目录进入策略（纯 Kotlin，零 Android 依赖）。
 *
 * 链路固定为：门控拦截（由宿主在创建控制器前完成）、内存短 TTL、磁盘兜底快照、网络。
 * 本策略只回答“这一次进入某分类该走哪条路”：
 *
 * - 内存里有未过期且含第 1 页的快照，并且不是强制刷新：直接复用，不发请求；
 * - 强制刷新（手动或下拉）：递增世代后直接走网络，绕过旧快照并覆盖；
 * - 其他情况：先读磁盘兜底快照立即展示，再递增世代发后台刷新。
 */
object VodCatalogCachePolicy {

    enum class EntryPlan { USE_MEMORY, SNAPSHOT_THEN_REFRESH, REFRESH_ONLY }

    fun entryPlan(memoryFresh: Boolean, forceRefresh: Boolean): EntryPlan = when {
        forceRefresh -> EntryPlan.REFRESH_ONLY
        memoryFresh -> EntryPlan.USE_MEMORY
        else -> EntryPlan.SNAPSHOT_THEN_REFRESH
    }

    /** 内存快照是否可视为新鲜：存在且已加载第 1 页（过期项由协调器在读取时剔除）。 */
    fun isMemoryFresh(loadedPages: Set<Int>?): Boolean = loadedPages?.contains(1) == true
}
