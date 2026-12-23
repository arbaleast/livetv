package com.livetv.android.ui.vod

import android.os.Parcelable
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.data.vod.VodDiscoveryItem
import com.livetv.android.data.vod.VodDiscoveryResult
import com.livetv.android.databinding.ItemVodChipBinding
import com.livetv.android.databinding.ViewVodCatalogPaneBinding
import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSiteError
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
 * L1 影视发现分页控制器（ui/vod，Cinematic Broadcast 视觉规格）。
 *
 * 目录与分类（电影/电视剧/动漫/综艺）由 `VodHostWiring.discoveryProvider` 驱动，
 * 不直接耦合底层播放站，列表项绝不触发三站探测；切分类与 L2 返回时保活分类、滚动位与 TV 焦点。
 */
class VodCatalogPaneController(
    private val hostActivity: AppCompatActivity,
    private val binding: ViewVodCatalogPaneBinding,
    initialCategoryId: String? = null,
    private val showTopScrim: Boolean = true,
) {

    private val posterLoader = VodPosterLoader()
    private val workAdapter: VodWorkAdapter by lazy {
        VodWorkAdapter(posterLoader) { work ->
            lastFocusedWorkId = work.workId
            openDetail(work)
        }
    }

    private val siteKey: String = DISCOVERY_SITE_KEY
    private val categories: List<VodCategory> = DEFAULT_CATEGORIES
    private var currentCategory: VodCategory =
        categories.firstOrNull { it.categoryId == initialCategoryId } ?: categories.first()
    private val scrollStates = HashMap<String, Parcelable?>()
    private var lastFocusedWorkId: String? = null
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
                if (attached) {
                    render()
                    restoreFocusIfNeeded()
                }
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
        cancelJobs()
        VodHostWiring.catalogCoordinator.endPageLoad(siteKey, currentCategory.categoryId, 1)
        loadPage(1)
    }

    /**
     * 主视觉「立即播放」定位：电影直接 S1E1；电视剧查询本地库进度，有进度续播上次集数，否则默认 S1E1。
     */
    fun resolvePrimaryPlayTarget(workId: String, isSeries: Boolean): Pair<Int, Int> {
        if (!isSeries) return 1 to 1
        val progress = VodHostWiring.localLibraryStore(hostActivity).findProgress(workId)
        return if (progress != null) progress.seasonNumber to progress.episodeNumber else 1 to 1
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
        binding.vodWorkRecycler.layoutManager?.onSaveInstanceState()?.let { saved ->
            scrollStates[currentCategory.categoryId] = saved
        }
        currentCategory = category
        buildCategoryTabs()
        val memoryFresh = VodCatalogCachePolicy.isMemoryFresh(
            VodHostWiring.catalogCoordinator.snapshotOf(siteKey, category.categoryId)?.loadedPages,
        )
        when (VodCatalogCachePolicy.entryPlan(memoryFresh, forceRefresh = false)) {
            VodCatalogCachePolicy.EntryPlan.USE_MEMORY -> {
                cancelJobs()
                activeGeneration = VodHostWiring.catalogCoordinator
                    .currentCatalogGeneration(siteKey, category.categoryId)
                render()
                restoreScrollState(category.categoryId)
            }
            else -> loadFromSnapshotThenRefresh(category)
        }
    }

    private fun restoreScrollState(categoryId: String) {
        val saved = scrollStates[categoryId] ?: return
        binding.vodWorkRecycler.post {
            binding.vodWorkRecycler.layoutManager?.onRestoreInstanceState(saved)
        }
    }

    private fun restoreFocusIfNeeded() {
        val targetId = lastFocusedWorkId ?: return
        val index = workAdapter.currentList.indexOfFirst { it.workId == targetId }
        if (index < 0) return
        binding.vodWorkRecycler.post {
            binding.vodWorkRecycler.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
        }
    }

    private fun cancelJobs() {
        loadJob?.cancel()
        loadJob = null
        snapshotJob?.cancel()
        snapshotJob = null
    }

    private fun loadFromSnapshotThenRefresh(category: VodCategory) {
        cancelJobs()
        val categoryId = category.categoryId
        val snapshotGeneration = VodCatalogGenerationPolicy.beginReload(generationOps, siteKey, categoryId)
        activeGeneration = snapshotGeneration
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
                activeGeneration = VodCatalogGenerationPolicy.beginReload(generationOps, siteKey, categoryId)
            }
            loadPage(1)
        }
    }

    private fun loadPage(page: Int) {
        val categoryId = currentCategory.categoryId
        if (!VodHostWiring.catalogCoordinator.beginPageLoad(siteKey, categoryId, page)) return
        val generation = activeGeneration
        render()
        loadJob?.cancel()
        loadJob = hostActivity.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val discovery = VodHostWiring.discoveryProvider(hostActivity).discover(categoryId, page)
                    toPageResult(categoryId, page, discovery)
                }
                if (generation != activeGeneration || categoryId != currentCategory.categoryId) return@launch
                val applied = VodHostWiring.catalogCoordinator.applyPageResult(siteKey, categoryId, result, generation)
                if (generation == VodHostWiring.catalogCoordinator.currentCatalogGeneration(siteKey, categoryId)) {
                    VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, page)
                }
                render()
                if (page == 1) restoreScrollState(categoryId)
                if (applied != null && page == 1 && result is VodPageResult.Success) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            VodHostWiring.snapshotStore(hostActivity)
                                .save(siteKey, categoryId, 1, result.works, result.hasMore)
                        }
                    }
                }
            } finally {
                if (generation == VodHostWiring.catalogCoordinator.currentCatalogGeneration(siteKey, categoryId)) {
                    VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, page)
                }
            }
        }
    }

    private fun toPageResult(
        categoryId: String,
        page: Int,
        result: VodDiscoveryResult<List<VodDiscoveryItem>>,
    ): VodPageResult = when (result) {
        is VodDiscoveryResult.Success -> {
            val works = result.data.map { item -> item.toWorkSummary(categoryId) }
            VodPageResult.Success(page = page, works = works, hasMore = works.isNotEmpty())
        }
        is VodDiscoveryResult.Failure -> VodPageResult.PageError(
            page = page,
            error = mapDiscoveryError(result.error),
        )
    }

    private fun mapDiscoveryError(error: VodSiteError): VodLoadError = when (error) {
        VodSiteError.NetworkUnavailable -> VodLoadError.NETWORK
        is VodSiteError.Timeout -> VodLoadError.TIMEOUT
        is VodSiteError.ContractMismatch -> VodLoadError.PARSE
        else -> VodLoadError.UPSTREAM
    }

    private fun VodDiscoveryItem.toWorkSummary(categoryId: String): VodWorkSummary {
        val year = metadata.releaseDate?.take(4)?.toIntOrNull()
        val id = tmdbId?.takeIf { it.isNotBlank() } ?: canonicalId
        return VodWorkSummary(
            siteKey = DISCOVERY_SITE_KEY,
            workId = id,
            categoryId = mediaType.ifBlank { categoryId },
            title = metadata.titleZh.ifBlank { metadata.originalTitle.orEmpty() },
            posterUrl = metadata.posterUrl.orEmpty(),
            detailPageUrl = "",
            subtitle = year?.toString().orEmpty(),
            year = year,
            area = metadata.region,
            tmdbRating = metadata.tmdbRating,
            doubanRating = metadata.doubanRating,
        )
    }

    private fun maybeLoadMore() {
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
        VodLoadError.UPSTREAM -> "元数据服务异常，请稍后重试"
        null -> "加载失败，请稍后重试"
    }

    private fun openDetail(work: VodWorkSummary) {
        hostActivity.startActivity(VodDetailActivity.createIntent(hostActivity, work))
    }

    companion object {
        private const val DISCOVERY_SITE_KEY = "tmdb"
        private const val PULL_REFRESH_THRESHOLD_PX = 240
        private const val WIDE_BREAKPOINT_DP = 600
        private const val SPAN_COMPACT = 3
        private const val SPAN_WIDE = 5
        private const val GRID_H_SPACING_DP = 10
        private const val GRID_V_SPACING_DP = 14

        private val DEFAULT_CATEGORIES: List<VodCategory> = listOf(
            VodCategory(DISCOVERY_SITE_KEY, "movie", "电影"),
            VodCategory(DISCOVERY_SITE_KEY, "tv", "电视剧"),
            VodCategory(DISCOVERY_SITE_KEY, "anime", "动漫"),
            VodCategory(DISCOVERY_SITE_KEY, "variety", "综艺"),
        )
    }
}
