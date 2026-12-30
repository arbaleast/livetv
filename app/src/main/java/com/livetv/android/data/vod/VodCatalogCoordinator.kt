package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCatalogSnapshot
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodKeys
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary

/**
 * L1/L2 目录协调器（data/vod，纯内存）。
 *
 * L1 按 `siteKey + categoryId + page` 懒加载分页列表，L2 按 `siteKey + workId` 懒加载详情。
 * 每级带请求世代：过期回包不得写入当前快照或详情缓存。单次请求结果与目录快照分离，
 * 单页失败只记入 [VodCatalogSnapshot.failedPages]，绝不覆盖或清空已加载的有效页。
 *
 * 跨页去重键 `siteKey + workId`，按页码升序遍历，保留首次出现顺序。加载网络抓取由注入的
 * loader 完成，本类只做内存聚合与世代隔离，不写磁盘、不接真实站点。
 *
 * 所有公开方法带 `@Synchronized`：调用方可能在多个后台线程并发投递分页/详情回包。
 *
 * @param maxPagesPerCategory 单分类保留的最大内存页数，超限淘汰最旧页。
 * @param clockMs 单调时钟注入；仅在 `ttlMs != null` 时用于过期淘汰。
 * @param ttlMs 可选内存过期时长；null 表示不按时间淘汰（默认）。阈值由参数唯一权威表注入。
 */
class VodCatalogCoordinator(
    private val maxPagesPerCategory: Int,
    private val clockMs: () -> Long = { 0L },
    private val ttlMs: Long? = null,
) {

    private data class CategoryState(
        val snapshot: VodCatalogSnapshot,
        /** 每页抓取的作品，按页码存放；淘汰最旧页时一起移除。 */
        val pageWorks: LinkedHashMap<Int, List<VodWorkSummary>>,
        /** 页码 -> 站点画像的不透明游标；淘汰最旧页时一起移除，对外暴露为 loadedCursors。 */
        val pageCursors: Map<Int, String> = emptyMap(),
    )

    private data class TimedDetail(val detail: VodWorkDetail, val updatedAt: Long)

    /** 在途分页占用的所有者：请求身份 + 目录世代，只有所有者本人能释放。 */
    private data class PageLoadOwner(val requestToken: Long, val catalogGeneration: Long)

    private val categories = HashMap<String, CategoryState>()
    private val details = HashMap<String, TimedDetail>()
    private val categoryUpdatedAt = HashMap<String, Long>()

    /** L1 目录加载世代：切分类或刷新递增，当前有效值用于回包校验。 */
    private val catalogGeneration = HashMap<String, Long>()
    /**
     * 站点级单调世代游标：只增不减，不受 [invalidateSite] 影响。
     * 世代从本游标取值后再写入 [catalogGeneration]，确保切分类 A→B→A 或显式清站后
     * 重新加载拿到的世代必然大于此前所有值，杜绝归零复用导致的迟到回包撞号。
     */
    private val catalogGenerationSeq = HashMap<String, Long>()
    /** 每键最近一次 L2 世代，供 [currentDetailGeneration] 读取。 */
    private val detailGeneration = HashMap<String, Long>()
    /**
     * 当前活跃的详情世代与目标键。按 siteKey|workId 分桶会让作品 A→B 后 A 的回包仍被视为有效，
     * 因此改用单一活跃世代：切到另一作品即递增，A 的迟到回包世代过期直接被丢弃。
     */
    private var activeDetailKey: String? = null
    private var activeDetailGeneration: Long = 0L

    /** 同页在途请求去重，避免重复分页任务重复提交同一页；值为占用者身份。 */
    private val inFlightPages = HashMap<String, PageLoadOwner>()

    @Synchronized
    fun currentCatalogGeneration(siteKey: String, categoryId: String): Long =
        catalogGeneration[VodKeys.categoryKey(siteKey, categoryId)] ?: 0L

    @Synchronized
    fun nextCatalogGeneration(siteKey: String, categoryId: String): Long {
        // 世代取站点级单调游标，而非 (catalogGeneration[key] ?: 0) + 1。
        // 后者在 invalidateSite 清空世代表后会从 0 重来，切分类 A→B→A 时第二次 A
        // 拿到与第一次相同的 g=1，放行第一次 A 的在途迟到回包。
        val next = (catalogGenerationSeq[siteKey] ?: 0L) + 1L
        catalogGenerationSeq[siteKey] = next
        catalogGeneration[VodKeys.categoryKey(siteKey, categoryId)] = next
        return next
    }

    @Synchronized
    fun currentDetailGeneration(siteKey: String, workId: String): Long =
        detailGeneration[VodKeys.workKey(siteKey, workId)] ?: 0L

    @Synchronized
    fun nextDetailGeneration(siteKey: String, workId: String): Long {
        val key = VodKeys.workKey(siteKey, workId)
        activeDetailGeneration++
        activeDetailKey = key
        detailGeneration[key] = activeDetailGeneration
        return activeDetailGeneration
    }

    /** 尝试占用一次分页请求：站点、分类与不透明游标共同参与键，已在途返回 false。 */
    @Synchronized
    fun beginPageLoad(siteKey: String, categoryId: String, pageCursor: String?): Boolean =
        beginPageLoad(
            siteKey, categoryId, pageCursor,
            requestToken = LEGACY_REQUEST_TOKEN,
            catalogGeneration = LEGACY_GENERATION,
        )

    /**
     * 占用一次分页请求并绑定请求身份与目录世代。
     *
     * 同一世代（或更旧世代）重复占用返回 false，确保幂等激活不重复启动；
     * 新世代可接管旧世代仍占用的槽位，旧请求随后结束时因 token 不匹配无法释放新占用。
     */
    @Synchronized
    fun beginPageLoad(
        siteKey: String,
        categoryId: String,
        pageCursor: String?,
        requestToken: Long,
        catalogGeneration: Long,
    ): Boolean {
        val key = inFlightKey(siteKey, categoryId, pageCursor)
        val existing = inFlightPages[key]
        if (existing != null && existing.catalogGeneration >= catalogGeneration) return false
        inFlightPages[key] = PageLoadOwner(requestToken, catalogGeneration)
        return true
    }

    /** 分页请求结束（成功或失败）后释放占用。 */
    @Synchronized
    fun endPageLoad(siteKey: String, categoryId: String, pageCursor: String?) {
        endPageLoad(siteKey, categoryId, pageCursor, LEGACY_REQUEST_TOKEN)
    }

    /**
     * 仅当前占用的请求所有者可释放；返回是否真正释放。
     * 旧请求（世代过期/已被接管）的结束回调不会误删新请求的在途占用。
     */
    @Synchronized
    fun endPageLoad(
        siteKey: String,
        categoryId: String,
        pageCursor: String?,
        requestToken: Long,
    ): Boolean {
        val key = inFlightKey(siteKey, categoryId, pageCursor)
        val owner = inFlightPages[key] ?: return false
        if (owner.requestToken != requestToken) return false
        inFlightPages.remove(key)
        return true
    }

    @Synchronized
    fun hasInFlightPage(siteKey: String, categoryId: String, pageCursor: String?): Boolean =
        inFlightKey(siteKey, categoryId, pageCursor) in inFlightPages

    /** 页码型站点的兼容入口：页码编码为游标串后走同一条不透明游标通道。 */
    @Synchronized
    fun beginPageLoad(siteKey: String, categoryId: String, page: Int): Boolean =
        beginPageLoad(siteKey, categoryId, page.toString())

    @Synchronized
    fun beginPageLoad(
        siteKey: String,
        categoryId: String,
        page: Int,
        requestToken: Long,
        catalogGeneration: Long,
    ): Boolean = beginPageLoad(siteKey, categoryId, page.toString(), requestToken, catalogGeneration)

    @Synchronized
    fun endPageLoad(siteKey: String, categoryId: String, page: Int) =
        endPageLoad(siteKey, categoryId, page.toString())

    @Synchronized
    fun endPageLoad(siteKey: String, categoryId: String, page: Int, requestToken: Long): Boolean =
        endPageLoad(siteKey, categoryId, page.toString(), requestToken)

    @Synchronized
    fun hasInFlightPage(siteKey: String, categoryId: String, page: Int): Boolean =
        hasInFlightPage(siteKey, categoryId, page.toString())

    private fun inFlightKey(siteKey: String, categoryId: String, pageCursor: String?): String =
        VodKeys.catalogKey(siteKey, categoryId, pageCursor, "")

    /** 把一次分页结果合并进目录快照。世代过期时直接丢弃，返回 null。 */
    @Synchronized
    fun applyPageResult(
        siteKey: String,
        categoryId: String,
        result: VodPageResult,
        generation: Long,
    ): VodCatalogSnapshot? {
        val key = VodKeys.categoryKey(siteKey, categoryId)
        if (generation != (catalogGeneration[key] ?: 0L)) return null
        val now = clockMs()
        evictExpiredLocked(now)

        val existing = categories[key]
        // P1-1：世代切换后的首个成功页必须从干净空页起步，否则刷新世代的第 1 页
        // 会同旧世代残留的第 2、3 页串在一起。失败页不清空有效页，只记入 failedPages。
        val generationChanged = existing != null && existing.snapshot.loadGeneration != generation
        val state = existing ?: CategoryState(
            snapshot = VodCatalogSnapshot(
                siteKey = siteKey,
                categoryId = categoryId,
                loadedPages = emptySet(),
                orderedWorks = emptyList(),
                hasMore = true,
                failedPages = emptyMap(),
                loadGeneration = generation,
            ),
            pageWorks = LinkedHashMap(),
        )
        val startFresh = generationChanged && result is VodPageResult.Success
        var loadedPages = if (startFresh) emptySet() else state.snapshot.loadedPages
        var failedPages = if (startFresh) emptyMap() else state.snapshot.failedPages
        val pageWorks = LinkedHashMap<Int, List<VodWorkSummary>>()
        if (!startFresh) pageWorks.putAll(state.pageWorks)
        var hasMore = if (startFresh) true else state.snapshot.hasMore
        var pageCursors = if (startFresh) emptyMap() else state.pageCursors

        when (result) {
            is VodPageResult.PageError -> {
                // 只记失败页，绝不覆盖已加载的有效页；世代保持旧值，使后续成功页
                // 仍能识别到世代切换并清空旧页。
                failedPages = failedPages + (result.page to result.error)
            }
            is VodPageResult.Success -> {
                loadedPages = loadedPages + result.page
                failedPages = failedPages - result.page
                pageWorks[result.page] = result.works
                // 页码型站点缺省用 page.toString() 作游标，保留既有按页分页语义。
                pageCursors = pageCursors + (result.page to (result.pageCursor ?: result.page.toString()))
                // P1-1：仅当本页是当前已加载的最大页时才更新 hasMore，避免乱序重试的
                // 旧页把「后面是否还有页」标志改错。
                if (result.page >= (loadedPages.maxOrNull() ?: 0)) {
                    hasMore = result.hasMore
                }
                // 超限先淘汰最旧页
                while (pageWorks.size > maxPagesPerCategory) {
                    val oldest = pageWorks.keys.firstOrNull() ?: break
                    pageWorks.remove(oldest)
                    loadedPages = loadedPages - oldest
                    pageCursors = pageCursors - oldest
                }
            }
        }

        // 按页码升序遍历，再按 siteKey + workId 去重，保留首次出现顺序；
        // 防止「第 2 页失败后先加载第 3 页、再重试第 2 页」造成作品顺序倒置。
        val seen = HashSet<String>()
        val ordered = ArrayList<VodWorkSummary>()
        pageWorks.entries.sortedBy { it.key }.forEach { (_, works) ->
            works.forEach { work ->
                val dedupKey = VodKeys.workKey(work.siteKey, work.workId)
                if (seen.add(dedupKey)) ordered += work
            }
        }

        val updated = state.snapshot.copy(
            loadedPages = loadedPages,
            orderedWorks = ordered,
            hasMore = hasMore,
            failedPages = failedPages,
            // 失败页沿用旧世代值，保证后续成功页仍能触发一次干净起步。
            loadGeneration = if (result is VodPageResult.Success) generation else state.snapshot.loadGeneration,
            loadedCursors = pageCursors.values.toSet(),
        )
        categories[key] = CategoryState(updated, pageWorks, pageCursors)
        categoryUpdatedAt[key] = now
        return updated
    }

    @Synchronized
    fun snapshotOf(siteKey: String, categoryId: String): VodCatalogSnapshot? {
        val key = VodKeys.categoryKey(siteKey, categoryId)
        if (isExpiredLocked(categoryUpdatedAt[key], clockMs())) {
            categories.remove(key)
            categoryUpdatedAt.remove(key)
            return null
        }
        return categories[key]?.snapshot
    }

    /**
     * 仅用 L1 本地缓存叠加结果原地替换已加载页中的同作品摘要，保持页序、分页边界与世代不变。
     * 调用方必须先在 IO 线程完成只读缓存叠加。
     */
    @Synchronized
    fun applyLocalWorkOverlay(
        siteKey: String,
        categoryId: String,
        generation: Long,
        overlaid: List<VodWorkSummary>,
    ): VodCatalogSnapshot? {
        val key = VodKeys.categoryKey(siteKey, categoryId)
        if (generation != (catalogGeneration[key] ?: 0L)) return null
        val state = categories[key] ?: return null
        if (overlaid.isEmpty()) return state.snapshot
        val byKey = overlaid.associateBy { VodKeys.workKey(it.siteKey, it.workId) }
        fun merge(works: List<VodWorkSummary>): List<VodWorkSummary> = works.map { work ->
            byKey[VodKeys.workKey(work.siteKey, work.workId)] ?: work
        }
        val newPageWorks = LinkedHashMap<Int, List<VodWorkSummary>>()
        state.pageWorks.forEach { (page, works) ->
            newPageWorks[page] = merge(works)
        }
        val updated = state.snapshot.copy(
            orderedWorks = merge(state.snapshot.orderedWorks),
        )
        categories[key] = state.copy(
            snapshot = updated,
            pageWorks = newPageWorks,
        )
        categoryUpdatedAt[key] = clockMs()
        return updated
    }

    /**
     * 仅移除指定页的失败标记，保留已加载有效页、顺序与世代。
     * 供分页 Footer 的精确重试在重新发起原页请求前调用；不存在该失败页返回 false。
     */
    @Synchronized
    fun clearFailedPage(siteKey: String, categoryId: String, page: Int): Boolean {
        val key = VodKeys.categoryKey(siteKey, categoryId)
        val state = categories[key] ?: return false
        if (page !in state.snapshot.failedPages) return false
        categories[key] = state.copy(
            snapshot = state.snapshot.copy(
                failedPages = state.snapshot.failedPages - page,
            ),
        )
        return true
    }

    /**
     * L2 详情提交：世代过期或与当前活跃作品不符时返回 null（调用方据此区分丢弃与提交）；
     * [VodDetailResult.Failure] 只返回错误，不覆盖有效详情缓存。
     */
    @Synchronized
    fun applyDetailResult(
        siteKey: String,
        workId: String,
        result: VodDetailResult,
        generation: Long,
    ): VodDetailResult? {
        val key = VodKeys.workKey(siteKey, workId)
        if (generation != activeDetailGeneration || key != activeDetailKey) return null
        when (result) {
            is VodDetailResult.Success -> details[key] = TimedDetail(result.detail, clockMs())
            is VodDetailResult.Failure -> Unit
        }
        return result
    }

    @Synchronized
    fun detailOf(siteKey: String, workId: String): VodWorkDetail? {
        val key = VodKeys.workKey(siteKey, workId)
        val entry = details[key] ?: return null
        if (isExpiredLocked(entry.updatedAt, clockMs())) {
            details.remove(key)
            return null
        }
        return entry.detail
    }

    /**
     * L2 详情返回规范 `posterUrl` 后回写所有已缓存目录页里的同一作品摘要，避免列表继续显示旧缩略图。
     * 只改海报地址，不动页码、顺序与世代；空地址或无匹配返回 false。
     */
    @Synchronized
    fun overrideWorkPoster(siteKey: String, workId: String, posterUrl: String): Boolean {
        if (posterUrl.isBlank()) return false
        val prefix = VodKeys.sitePrefix(siteKey)
        var changed = false
        fun patch(work: VodWorkSummary): VodWorkSummary =
            if (work.workId == workId && work.posterUrl != posterUrl) {
                changed = true
                work.copy(posterUrl = posterUrl)
            } else {
                work
            }
        for (key in categories.keys.filter { it.startsWith(prefix) }) {
            val state = categories[key] ?: continue
            state.pageWorks.replaceAll { _, works -> works.map(::patch) }
            categories[key] = state.copy(
                snapshot = state.snapshot.copy(orderedWorks = state.snapshot.orderedWorks.map(::patch)),
            )
        }
        return changed
    }

    /** 显式扫一遍过期项，供调用方在内存紧张时主动回收。 */
    @Synchronized
    fun evictExpired() = evictExpiredLocked(clockMs())

    @Synchronized
    fun invalidateSite(siteKey: String) {
        val prefix = VodKeys.sitePrefix(siteKey)
        categories.keys.removeAll { it.startsWith(prefix) }
        categoryUpdatedAt.keys.removeAll { it.startsWith(prefix) }
        details.keys.removeAll { it.startsWith(prefix) }
        catalogGeneration.keys.removeAll { it.startsWith(prefix) }
        detailGeneration.keys.removeAll { it.startsWith(prefix) }
        inFlightPages.keys.removeAll { it.startsWith(prefix) }
        if (activeDetailKey?.startsWith(prefix) == true) {
            activeDetailKey = null
            activeDetailGeneration++
        }
    }

    @Synchronized
    fun clearAll() {
        categories.clear()
        categoryUpdatedAt.clear()
        details.clear()
        catalogGeneration.clear()
        detailGeneration.clear()
        inFlightPages.clear()
        activeDetailKey = null
        activeDetailGeneration++
    }

    private companion object {
        /** 兼容旧无身份入口的哨兵值：不带 token/世代时仍按同页去重语义工作。 */
        const val LEGACY_REQUEST_TOKEN = 0L
        const val LEGACY_GENERATION = Long.MIN_VALUE
    }

    private fun evictExpiredLocked(now: Long) {
        val ttl = ttlMs ?: return
        val expiredCategories = categoryUpdatedAt.filter { (_, ts) -> now - ts >= ttl }.map { it.key }
        expiredCategories.forEach { key ->
            categories.remove(key)
            categoryUpdatedAt.remove(key)
        }
        val expiredDetails = details.filter { (_, entry) -> now - entry.updatedAt >= ttl }.map { it.key }
        expiredDetails.forEach { details.remove(it) }
    }

    private fun isExpiredLocked(updatedAt: Long?, now: Long): Boolean {
        val ttl = ttlMs ?: return false
        return updatedAt != null && now - updatedAt >= ttl
    }
}
