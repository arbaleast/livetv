package com.livetv.android.ui.vod

import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.domain.vod.ui.VodMultiSiteUiPolicy
import com.livetv.android.databinding.ItemVodChipBinding
import com.livetv.android.databinding.ViewVodCatalogPaneBinding
import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodCatalogCachePolicy
import com.livetv.android.domain.vod.ui.VodCatalogGenerationPolicy
import com.livetv.android.domain.vod.ui.VodCatalogUiInput
import com.livetv.android.domain.vod.ui.VodCatalogUiReducer
import com.livetv.android.domain.vod.ui.VodCatalogUiState
import com.livetv.android.domain.vod.ui.VodCatalogViewState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * L1 影视目录分页控制器（ui/vod，Cinematic Broadcast 视觉规格）。
 *
 * 封装胶囊分类栏、响应式 3 列（宽屏 5 列）2:3 竖版圆角海报网格、上滑翻页、刷新与滚动位置保活，
 * 供 `MobileMainActivity` 单宿主水平分页与独立 `VodCatalogActivity` 复用。
 * 业务状态归约交由 [VodCatalogUiReducer] 与 [VodHostWiring] 协调器，本类不维护平行目录事实。
 */
class VodCatalogPaneController(
    private val hostActivity: AppCompatActivity,
    private val binding: ViewVodCatalogPaneBinding,
    initialCategoryId: String? = null,
    private val showTopScrim: Boolean = true,
    initialSiteKey: String? = null,
) {

    private val posterLoader = VodPosterLoader()
    private val workAdapter: VodWorkAdapter by lazy {
        VodWorkAdapter(posterLoader) { openDetail(it) }
    }

    private val enabledSites = VodHostWiring.siteRegistry.enabledSites
    private val siteKey: String = initialSiteKey
        ?: VodHostWiring.primaryCatalogSiteKey().orEmpty()
    private val categories: List<VodCategory> =
        VodHostWiring.siteRegistry.findBySiteKey(siteKey)?.profile?.categories.orEmpty()
    private val pagingEnabled: Boolean =
        VodHostWiring.siteRegistry.findBySiteKey(siteKey)?.capabilities?.paging == true
    private var currentCategory: VodCategory =
        categories.firstOrNull { it.categoryId == initialCategoryId }
            ?: categories.firstOrNull()
            ?: error("No enabled VOD catalog site with categories")
    private var activeGeneration: Long = 0L
    private var loadJob: Job? = null
    private var snapshotJob: Job? = null
    private var pullDistance: Int = 0
    private var attached: Boolean = false
    private val baseRecyclerBottomPx: Int = binding.vodWorkRecycler.paddingBottom

    private val generationOps = object : VodCatalogGenerationPolicy.GenerationOps {
        override fun nextCatalogGeneration(siteKey: String, categoryId: String): Long =
            VodHostWiring.catalogCoordinator.nextCatalogGeneration(siteKey, categoryId)
    }

    val selectedCategoryId: String
        get() = currentCategory.categoryId

    fun attachAndLoad() {
        if (attached) return
        attached = true
        binding.vodPaneTopScrim.visibility = if (showTopScrim) View.VISIBLE else View.GONE
        val spanCount = resolveSpanCount()
        workAdapter.posterTargetWidthPx = hostActivity.resources.displayMetrics.widthPixels / spanCount
        hostActivity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                // L2 回写了规范海报后，返回列表时从内存快照重绘，不发请求。
                if (attached) render()
            }
        })
        binding.vodWorkRecycler.layoutManager = GridLayoutManager(hostActivity, spanCount)
        binding.vodWorkRecycler.adapter = workAdapter
        binding.vodWorkRecycler.addItemDecoration(
            VodGridSpacingDecoration(
                spanCount = spanCount,
                horizontalSpacingPx = dpToPx(GRID_H_SPACING_DP),
                verticalSpacingPx = dpToPx(GRID_V_SPACING_DP),
            ),
        )
        binding.vodWorkRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && !recyclerView.canScrollVertically(1)) maybeLoadMore()
                if (dy < 0 && !recyclerView.canScrollVertically(-1)) {
                    pullDistance += -dy
                    if (pullDistance >= PULL_REFRESH_THRESHOLD_PX) {
                        pullDistance = 0
                        refreshCurrentCategory(userInitiated = false)
                    }
                } else if (dy > 0) {
                    pullDistance = 0
                }
            }
        })
        buildCategoryTabs()
        selectCategory(currentCategory)
    }

    fun applyInsets(
        safeLeftPx: Int,
        safeTopPx: Int,
        safeRightPx: Int,
        safeBottomPx: Int,
        headerTotalHeightPx: Int,
    ) {
        val topPadding = if (headerTotalHeightPx > 0) headerTotalHeightPx else safeTopPx
        binding.vodPaneContent.setPadding(safeLeftPx, topPadding, safeRightPx, 0)
        binding.vodWorkRecycler.setPadding(
            binding.vodWorkRecycler.paddingLeft,
            binding.vodWorkRecycler.paddingTop,
            binding.vodWorkRecycler.paddingRight,
            baseRecyclerBottomPx + safeBottomPx,
        )
    }

    fun refreshCurrentCategory(userInitiated: Boolean = true) {
        if (!attached) {
            attachAndLoad()
            return
        }
        activeGeneration = VodCatalogGenerationPolicy.beginReload(
            generationOps, siteKey, currentCategory.categoryId,
        )
        if (userInitiated) {
            Toast.makeText(
                hostActivity,
                "正在刷新${currentCategory.name}",
                Toast.LENGTH_SHORT,
            ).show()
        }
        // 手动 / 下拉刷新直接走网络，绕过旧快照并以新结果覆盖内存与磁盘。
        cancelJobs()
        VodHostWiring.catalogCoordinator.endPageLoad(siteKey, currentCategory.categoryId, 1)
        loadPage(1)
    }

    fun scrollToTop() {
        if (!attached) return
        binding.vodWorkRecycler.smoothScrollToPosition(0)
    }

    fun release() {
        loadJob?.cancel()
        loadJob = null
        snapshotJob?.cancel()
        snapshotJob = null
        posterLoader.shutdown()
    }

    private fun resolveSpanCount(): Int =
        if (hostActivity.resources.configuration.screenWidthDp >= WIDE_BREAKPOINT_DP) {
            SPAN_WIDE
        } else {
            SPAN_COMPACT
        }

    private fun dpToPx(dp: Int): Int =
        (dp * hostActivity.resources.displayMetrics.density).roundToInt()

    private fun buildCategoryTabs() {
        binding.vodCategoryTabs.removeAllViews()
        val inflater = LayoutInflater.from(hostActivity)
        categories.forEach { category ->
            val selected = category.categoryId == currentCategory.categoryId
            val chipBinding = ItemVodChipBinding.inflate(inflater, binding.vodCategoryTabs, false)
            chipBinding.vodChipText.text = category.name
            chipBinding.vodChipRoot.isSelected = selected
            chipBinding.vodChipRoot.setOnClickListener { selectCategory(category) }
            binding.vodCategoryTabs.addView(chipBinding.root)
        }
    }

    private fun selectCategory(category: VodCategory) {
        currentCategory = category
        buildCategoryTabs()
        val siteKeyNow = siteKey
        val memoryFresh = VodCatalogCachePolicy.isMemoryFresh(
            VodHostWiring.catalogCoordinator.snapshotOf(siteKeyNow, category.categoryId)?.loadedPages,
        )
        when (VodCatalogCachePolicy.entryPlan(memoryFresh, forceRefresh = false)) {
            VodCatalogCachePolicy.EntryPlan.USE_MEMORY -> {
                // 内存短 TTL 命中：沿用该分类当前世代，不发请求。
                cancelJobs()
                activeGeneration = VodHostWiring.catalogCoordinator
                    .currentCatalogGeneration(siteKeyNow, category.categoryId)
                render()
            }
            else -> loadFromSnapshotThenRefresh(category)
        }
    }

    private fun cancelJobs() {
        loadJob?.cancel()
        loadJob = null
        snapshotJob?.cancel()
        snapshotJob = null
    }

    /**
     * 内存未命中：先读磁盘兜底快照即时展示，再递增世代发后台刷新覆盖；
     * 快照缺失、过期或损坏则直接走网络。切分类只推进站点级单调世代，不清整站缓存。
     */
    private fun loadFromSnapshotThenRefresh(category: VodCategory) {
        cancelJobs()
        val categoryId = category.categoryId
        val snapshotGeneration = VodCatalogGenerationPolicy.beginReload(generationOps, siteKey, categoryId)
        activeGeneration = snapshotGeneration
        // 取消是异步的，这里主动释放该页占用，避免 A → B → A 快速切换时被旧任务的占用拦住。
        VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, 1)
        if (!VodHostWiring.catalogCoordinator.beginPageLoad(siteKey, categoryId, 1)) return
        render()
        snapshotJob = hostActivity.lifecycleScope.launch {
            val snap = try {
                withContext(Dispatchers.IO) {
                    runCatching { VodHostWiring.snapshotStore(hostActivity).load(siteKey, categoryId) }.getOrNull()
                }
            } finally {
                if (snapshotGeneration == VodHostWiring.catalogCoordinator.currentCatalogGeneration(siteKey, categoryId)) {
                    VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, 1)
                }
            }
            if (snapshotGeneration != activeGeneration || categoryId != currentCategory.categoryId) return@launch
            if (snap != null) {
                VodHostWiring.catalogCoordinator.applyPageResult(
                    siteKey, categoryId,
                    VodPageResult.Success(snap.page, snap.works, snap.hasMore),
                    snapshotGeneration,
                )
                // 快照只用于即时展示，随即递增世代发后台刷新并覆盖。
                activeGeneration = VodCatalogGenerationPolicy.beginReload(generationOps, siteKey, categoryId)
            }
            loadPage(1)
        }
    }

    private fun loadPage(page: Int) {
        if (page > 1 && !VodMultiSiteUiPolicy.pagingEnabled(enabledSites, siteKey)) return
        val categoryId = currentCategory.categoryId
        if (!VodHostWiring.catalogCoordinator.beginPageLoad(siteKey, categoryId, page)) return
        val generation = activeGeneration
        render()
        loadJob?.cancel()
        loadJob = hostActivity.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    checkNotNull(VodHostWiring.catalogLoader(siteKey)) {
                        "No catalog loader for enabled site: $siteKey"
                    }.loadPage(categoryId, page)
                }
                if (generation != activeGeneration || categoryId != currentCategory.categoryId) return@launch
                val applied = VodHostWiring.catalogCoordinator.applyPageResult(siteKey, categoryId, result, generation)
                if (generation == VodHostWiring.catalogCoordinator.currentCatalogGeneration(siteKey, categoryId)) {
                    VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, page)
                }
                render()
                if (applied != null && page == 1 && result is VodPageResult.Success) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            VodHostWiring.snapshotStore(hostActivity)
                                .save(siteKey, categoryId, 1, result.works, result.hasMore)
                        }
                    }
                }
            } finally {
                // 仅在仍属该分类最新世代时释放在途占用，避免旧协程异步取消误清后续新世代的加载态。
                if (generation == VodHostWiring.catalogCoordinator.currentCatalogGeneration(siteKey, categoryId)) {
                    VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, page)
                }
            }
        }
    }

    private fun maybeLoadMore() {
        if (!VodMultiSiteUiPolicy.pagingEnabled(enabledSites, siteKey)) return
        val state = currentState() ?: return
        if (state.view != VodCatalogViewState.LIST || !state.hasMore) return
        val snapshot = VodHostWiring.catalogCoordinator.snapshotOf(siteKey, currentCategory.categoryId)
            ?: return
        val nextPage = (snapshot.loadedPages.maxOrNull() ?: 0) + 1
        if (nextPage in snapshot.loadedPages || nextPage in snapshot.failedPages) return
        if (VodHostWiring.catalogCoordinator.hasInFlightPage(siteKey, currentCategory.categoryId, nextPage)) return
        loadPage(nextPage)
    }

    private fun currentState(): VodCatalogUiState? {
        val snapshot = VodHostWiring.catalogCoordinator.snapshotOf(siteKey, currentCategory.categoryId)
            ?: return null
        val inFlight = (1..(snapshot.loadedPages.maxOrNull() ?: 1)).filter {
            VodHostWiring.catalogCoordinator.hasInFlightPage(siteKey, currentCategory.categoryId, it)
        }.toSet()
        return VodCatalogUiReducer.reduce(VodCatalogUiInput(snapshot, inFlight))
    }

    private fun render() {
        val state = currentState() ?: VodCatalogUiReducer.reduce(
            VodCatalogUiInput(
                snapshot = null,
                inFlightPages = if (
                    VodHostWiring.catalogCoordinator.hasInFlightPage(siteKey, currentCategory.categoryId, 1)
                ) setOf(1) else emptySet(),
            ),
        )
        workAdapter.submitList(state.works)
        when (state.view) {
            VodCatalogViewState.FIRST_LOADING -> showHint(null, loading = true)
            VodCatalogViewState.FIRST_PAGE_ERROR ->
                showHint(loadErrorText(state.loadError), retry = { loadPage(1) })
            VodCatalogViewState.EMPTY -> showHint("当前栏目暂无内容")
            VodCatalogViewState.LIST ->
                showHint(if (state.refreshFailed) "刷新失败，显示上次内容" else null)
            VodCatalogViewState.PARTIAL_RETRY -> {
                val page = state.retryPages.minOrNull() ?: 1
                showHint("部分内容加载失败", retry = { loadPage(page) })
            }
        }
    }

    private fun showHint(text: String?, loading: Boolean = false, retry: (() -> Unit)? = null) {
        binding.vodCatalogLoading.visibility = if (loading) View.VISIBLE else View.GONE
        binding.vodCatalogHintContainer.visibility = if (text == null) View.GONE else View.VISIBLE
        binding.vodCatalogHint.text = text.orEmpty()
        binding.vodCatalogRetry.visibility = if (retry != null) View.VISIBLE else View.GONE
        binding.vodCatalogRetry.setOnClickListener { retry?.invoke() }
    }

    private fun loadErrorText(error: VodLoadError?): String = when (error) {
        VodLoadError.NETWORK -> "网络异常，请检查连接后重试"
        VodLoadError.TIMEOUT -> "请求超时，请稍后重试"
        VodLoadError.PARSE -> "内容解析失败，请稍后重试"
        VodLoadError.UPSTREAM -> "上游服务异常，请稍后重试"
        null -> "加载失败，请稍后重试"
    }

    private fun openDetail(work: VodWorkSummary) {
        hostActivity.startActivity(VodDetailActivity.createIntent(hostActivity, work))
    }

    companion object {
        private const val PULL_REFRESH_THRESHOLD_PX = 240
        private const val WIDE_BREAKPOINT_DP = 600
        private const val SPAN_COMPACT = 3
        private const val SPAN_WIDE = 5
        private const val GRID_H_SPACING_DP = 10
        private const val GRID_V_SPACING_DP = 14
    }
}
