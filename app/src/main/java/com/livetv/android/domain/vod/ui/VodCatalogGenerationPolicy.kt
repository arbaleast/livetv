package com.livetv.android.domain.vod.ui

/**
 * L1 目录重载的世代推进策略（P5-2A-2 缺陷回归，纯 Kotlin，零 Android 依赖）。
 *
 * 切分类与刷新都只推进一次站点级单调世代，不再对整站调用 [失效][com.livetv.android.data.vod.VodCatalogCoordinator.invalidateSite]。
 * 两条缺陷由此消除：
 *
 * 1. 撞号：协调器的世代取自站点级单调游标，`invalidateSite` 也不会让游标归零，切分类
 *    A→B→A 时第二次 A 拿到的世代必然大于第一次 A，第一次 A 的在途迟到回包因世代不匹配
 *    被丢弃，不再覆盖新快照。
 * 2. 误清缓存：切分类不再清空整站快照，同站其他分类的已加载页与在途分页得以保留；
 *    目标分类在首个成功页由 `applyPageResult` 的 generationChanged 分支从空页重建，
 *    既保住其他分类缓存，又不混入旧世代残留页。
 *
 * 把行为收敛到本纯函数，便于用真实 [com.livetv.android.data.vod.VodCatalogCoordinator]
 * 在 JVM 上覆盖「首载 → 切分类 → 切回 → 刷新 → 迟到响应」完整序列。
 */
object VodCatalogGenerationPolicy {

    /** 目录世代最小操作面；真实协调器与测试 fake 均可实现。 */
    interface GenerationOps {
        fun nextCatalogGeneration(siteKey: String, categoryId: String): Long
    }

    /**
     * 发起一次目录重载并返回本次应携带的单调世代。
     * 不失效任何缓存：切分类保留其他分类快照，目标分类由首个成功页从空页重建。
     */
    fun beginReload(
        ops: GenerationOps,
        siteKey: String,
        categoryId: String,
    ): Long = ops.nextCatalogGeneration(siteKey, categoryId)
}
