package com.livetv.android.ui.vod

import android.os.Parcelable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.livetv.android.data.vod.VodDiscoveryItem
import com.livetv.android.data.vod.VodDiscoveryResult
import com.livetv.android.databinding.ItemVodCatalogPageBinding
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
import com.livetv.android.ui.shared.SpringMotionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * L1 影视发现分页控制器（ui/vod，Cinematic Broadcast 视觉规格）。
 *
 * 目录与分类（电影/电视剧/动漫）由 `VodHostWiring.discoveryProvider`（SWR 持久化缓存）驱动，
 * 内层采用 3 分类横向可滑动 `ViewPager2`（每分类独立列表与滚动状态），支持横屏单行合并顶栏与滚动收起联动。
 */
class VodCatalogPaneController(
    private val hostActivity: AppCompatActivity,
    private val binding: ViewVodCatalogPaneBinding,
    initialCategoryId: String? = null,
    private val showTopScrim: Boolean = true,
    private val onVerticalScroll: ((dy: Int, canScrollVertically: Boolean, isLockedState: Boolean) -> Unit)? = null,
    private val onCategoryStateChanged: ((categories: List<VodCategory>, selectedIndex: Int, isLockedState: Boolean, canScrollVertically: Boolean) -> Unit)? = null,
) {

    private class CategoryPageHolder(
        val category: VodCategory,
        val binding: ItemVodCatalogPageBinding,
        val adapter: VodWorkAdapter,
        val baseTopPx: Int,
        val baseBottomPx: Int,
        var activeGeneration: Long = 0L,
        var loadJob: Job? = null,
        var snapshotJob: Job? = null,
        var pullDistance: Int = 0,
        var lastViewState: VodCatalogViewState = VodCatalogViewState.FIRST_LOADING,
    )

    private val posterLoader = VodPosterLoader()
    private val siteKey: String = DISCOVERY_SITE_KEY
    val categories: List<VodCategory> = DEFAULT_CATEGORIES
    private var currentIndex: Int =
        categories.indexOfFirst { it.categoryId == initialCategoryId }.coerceAtLeast(0)
    private val currentCategory: VodCategory
        get() = categories[currentIndex]

    private val pageHolders = HashMap<String, CategoryPageHolder>()
    private val scrollStates = HashMap<String, Parcelable?>()
    private var lastFocusedWorkId: String? = null
    private var attached: Boolean = false
    private var inlineCategoryBarVisible: Boolean = true
    private var lastTopInsetPx: Int = 0
    private var lastSafeBottomPx: Int = 0

    private val generationOps = object : VodCatalogGenerationPolicy.GenerationOps {
        override fun nextCatalogGeneration(siteKey: String, categoryId: String): Long =
            VodHostWiring.catalogCoordinator.nextCatalogGeneration(siteKey, categoryId)
    }

    val selectedCategoryId: String
        get() = currentCategory.categoryId

    val selectedCategoryIndex: Int
        get() = currentIndex

    fun attachAndLoad() {
        if (attached) return
        attached = true
        binding.vodPaneTopScrim.visibility = if (showTopScrim) View.VISIBLE else View.GONE
        binding.vodCategoryScroll.visibility = if (inlineCategoryBarVisible) View.VISIBLE else View.GONE

        hostActivity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                if (attached) {
                    renderPage(currentCategory.categoryId)
                    restoreFocusIfNeeded()
                }
            }
        })

        setupCategoryPager()
        buildCategoryTabs()
        binding.vodCategoryPager.setCurrentItem(currentIndex, false)
        activateCategory(currentIndex)
    }

    fun setInlineCategoryBarVisible(visible: Boolean) {
        inlineCategoryBarVisible = visible
        binding.vodCategoryScroll.visibility = if (visible) View.VISIBLE else View.GONE
        binding.vodCategoryBottomScrim.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            binding.vodPaneContent.translationY = 0f
        }
        updateRecyclerTopPaddings()
    }

    /** 竖屏顶栏收起/浮现时，同步平移内容区使分类栏吸顶在状态栏安全区正下方。 */
    fun setHeaderCollapsed(collapsed: Boolean, collapseOffsetPx: Int, animate: Boolean) {
        if (!inlineCategoryBarVisible) {
            binding.vodPaneContent.translationY = 0f
            return
        }
        val targetY = if (collapsed) -collapseOffsetPx.coerceAtLeast(0).toFloat() else 0f
        if (animate) {
            com.livetv.android.ui.shared.SpringMotionHelper.springTranslationY(
                binding.vodPaneContent,
                targetY,
            )
        } else {
            binding.vodPaneContent.translationY = targetY
        }
    }

    fun selectCategoryAt(index: Int, smoothScroll: Boolean = true) {
        if (index !in categories.indices) return
        if (!attached) {
            currentIndex = index
            return
        }
        if (binding.vodCategoryPager.currentItem != index) {
            binding.vodCategoryPager.setCurrentItem(index, smoothScroll)
        } else {
            activateCategory(index)
        }
    }

    fun applyInsets(
        safeLeftPx: Int,
        safeTopPx: Int,
        safeRightPx: Int,
        safeBottomPx: Int,
        headerTotalHeightPx: Int,
    ) {
        lastSafeBottomPx = safeBottomPx
        val topPadding = if (headerTotalHeightPx > 0) headerTotalHeightPx else safeTopPx
        lastTopInsetPx = topPadding
        binding.vodPaneContent.setPadding(safeLeftPx, 0, safeRightPx, 0)
        binding.vodCategoryScroll.setPadding(
            binding.vodCategoryScroll.paddingLeft,
            topPadding,
            binding.vodCategoryScroll.paddingRight,
            binding.vodCategoryScroll.paddingBottom,
        )
        pageHolders.values.forEach { holder ->
            holder.binding.vodWorkRecycler.setPadding(
                holder.binding.vodWorkRecycler.paddingLeft,
                recyclerTopPadding(holder.baseTopPx),
                holder.binding.vodWorkRecycler.paddingRight,
                holder.baseBottomPx + safeBottomPx,
            )
        }
    }

    private fun recyclerTopPadding(baseTopPx: Int): Int =
        if (inlineCategoryBarVisible) baseTopPx else baseTopPx + lastTopInsetPx

    private fun updateRecyclerTopPaddings() {
        pageHolders.values.forEach { holder ->
            holder.binding.vodWorkRecycler.setPadding(
                holder.binding.vodWorkRecycler.paddingLeft,
                recyclerTopPadding(holder.baseTopPx),
                holder.binding.vodWorkRecycler.paddingRight,
                holder.binding.vodWorkRecycler.paddingBottom,
            )
        }
    }

    fun refreshCurrentCategory(userInitiated: Boolean = true) {
        if (!attached) {
            attachAndLoad()
            return
        }
        val category = currentCategory
        val holder = getOrCreateHolder(category)
        holder.activeGeneration = VodCatalogGenerationPolicy.beginReload(
            generationOps, siteKey, category.categoryId,
        )
        if (userInitiated) {
            Toast.makeText(
                hostActivity,
                "正在刷新${category.name}",
                Toast.LENGTH_SHORT,
            ).show()
        }
        cancelJobs(holder)
        VodHostWiring.catalogCoordinator.endPageLoad(siteKey, category.categoryId, 1)
        loadPage(holder, 1, forceRefresh = true)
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
        pageHolders[currentCategory.categoryId]?.binding?.vodWorkRecycler?.smoothScrollToPosition(0)
    }

    fun isCurrentCategoryHeaderLocked(): Boolean {
        val holder = pageHolders[currentCategory.categoryId] ?: return true
        return isHolderHeaderLocked(holder)
    }

    fun canCurrentCategoryScrollVertically(): Boolean {
        val recycler = pageHolders[currentCategory.categoryId]?.binding?.vodWorkRecycler ?: return false
        return recycler.canScrollVertically(1) || recycler.canScrollVertically(-1)
    }

    fun release() {
        pageHolders.values.forEach { cancelJobs(it) }
        pageHolders.clear()
        posterLoader.shutdown()
    }

    private fun setupCategoryPager() {
        binding.vodCategoryPager.offscreenPageLimit = 1
        binding.vodCategoryPager.adapter = object : RecyclerView.Adapter<CategoryPageViewHolder>() {
            override fun getItemCount(): Int = categories.size

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CategoryPageViewHolder {
                val container = FrameLayout(parent.context)
                container.layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                return CategoryPageViewHolder(container)
            }

            override fun onBindViewHolder(holder: CategoryPageViewHolder, position: Int) {
                val pageHolder = getOrCreateHolder(categories[position])
                val root = pageHolder.binding.root
                if (root.parent !== holder.container) {
                    (root.parent as? ViewGroup)?.removeView(root)
                    holder.container.addView(
                        root,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                }
            }

            override fun onViewRecycled(holder: CategoryPageViewHolder) {
                holder.container.removeAllViews()
            }
        }
        binding.vodCategoryPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                if (position in categories.indices) {
                    activateCategory(position)
                }
            }
        })
    }

    private class CategoryPageViewHolder(val container: FrameLayout) : RecyclerView.ViewHolder(container)

    private fun getOrCreateHolder(category: VodCategory): CategoryPageHolder {
        pageHolders[category.categoryId]?.let { return it }
        val pageBinding = ItemVodCatalogPageBinding.inflate(LayoutInflater.from(hostActivity))
        val spanCount = resolveSpanCount()
        val adapter = VodWorkAdapter(posterLoader) { work, poster ->
            lastFocusedWorkId = work.workId
            openDetail(work, poster)
        }.apply {
            posterTargetWidthPx = hostActivity.resources.displayMetrics.widthPixels / spanCount
            postersEnabled = category.categoryId == currentCategory.categoryId
        }
        val baseTopPx = pageBinding.vodWorkRecycler.paddingTop
        val baseBottomPx = pageBinding.vodWorkRecycler.paddingBottom
        val holder = CategoryPageHolder(
            category = category,
            binding = pageBinding,
            adapter = adapter,
            baseTopPx = baseTopPx,
            baseBottomPx = baseBottomPx,
        )
        pageBinding.vodWorkRecycler.layoutManager = GridLayoutManager(hostActivity, spanCount)
        pageBinding.vodWorkRecycler.adapter = adapter
        pageBinding.vodWorkRecycler.setPadding(
            pageBinding.vodWorkRecycler.paddingLeft,
            recyclerTopPadding(baseTopPx),
            pageBinding.vodWorkRecycler.paddingRight,
            baseBottomPx + lastSafeBottomPx,
        )
        pageBinding.vodWorkRecycler.addItemDecoration(
            VodGridSpacingDecoration(
                spanCount = spanCount,
                horizontalSpacingPx = dpToPx(GRID_H_SPACING_DP),
                verticalSpacingPx = dpToPx(GRID_V_SPACING_DP),
            ),
        )
        pageBinding.vodWorkRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (category.categoryId == currentCategory.categoryId) {
                    val canScroll = recyclerView.canScrollVertically(1) || recyclerView.canScrollVertically(-1)
                    onVerticalScroll?.invoke(dy, canScroll, isHolderHeaderLocked(holder))
                }
                if (dy > 0 && !recyclerView.canScrollVertically(1)) maybeLoadMore(holder)
                if (dy < 0 && !recyclerView.canScrollVertically(-1)) {
                    holder.pullDistance += -dy
                    if (holder.pullDistance >= PULL_REFRESH_THRESHOLD_PX) {
                        holder.pullDistance = 0
                        if (category.categoryId == currentCategory.categoryId) {
                            refreshCurrentCategory(userInitiated = false)
                        }
                    }
                } else if (dy > 0) {
                    holder.pullDistance = 0
                }
            }
        })
        pageHolders[category.categoryId] = holder
        return holder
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
        categories.forEachIndexed { idx, category ->
            val selected = idx == currentIndex
            val chipBinding = ItemVodChipBinding.inflate(inflater, binding.vodCategoryTabs, false)
            chipBinding.vodChipText.text = category.name
            chipBinding.vodChipRoot.isSelected = selected
            chipBinding.vodChipRoot.setOnClickListener { selectCategoryAt(idx) }
            binding.vodCategoryTabs.addView(chipBinding.root)
        }
    }

    private fun activateCategory(index: Int) {
        pageHolders[currentCategory.categoryId]?.binding?.vodWorkRecycler?.layoutManager
            ?.onSaveInstanceState()
            ?.let { saved -> scrollStates[currentCategory.categoryId] = saved }

        currentIndex = index
        val category = currentCategory
        val holder = getOrCreateHolder(category)
        updatePosterLoadingForHolders(category.categoryId)
        buildCategoryTabs()
        notifyCategoryState(holder)

        val memoryFresh = VodCatalogCachePolicy.isMemoryFresh(
            VodHostWiring.catalogCoordinator.snapshotOf(siteKey, category.categoryId)?.loadedPages,
        )
        when (VodCatalogCachePolicy.entryPlan(memoryFresh, forceRefresh = false)) {
            VodCatalogCachePolicy.EntryPlan.USE_MEMORY -> {
                cancelJobs(holder)
                holder.activeGeneration = VodHostWiring.catalogCoordinator
                    .currentCatalogGeneration(siteKey, category.categoryId)
                renderPage(category.categoryId)
                restoreScrollState(holder)
            }
            else -> loadFromSnapshotThenRefresh(holder)
        }
    }

    private fun restoreScrollState(holder: CategoryPageHolder) {
        val saved = scrollStates[holder.category.categoryId] ?: return
        holder.binding.vodWorkRecycler.post {
            holder.binding.vodWorkRecycler.layoutManager?.onRestoreInstanceState(saved)
        }
    }

    private fun updatePosterLoadingForHolders(activeCategoryId: String) {
        pageHolders.forEach { (categoryId, holder) ->
            val shouldLoad = categoryId == activeCategoryId
            if (holder.adapter.postersEnabled == shouldLoad) return@forEach
            holder.adapter.postersEnabled = shouldLoad
            holder.adapter.notifyItemRangeChanged(0, holder.adapter.itemCount)
        }
    }

    private fun restoreFocusIfNeeded() {
        val targetId = lastFocusedWorkId ?: return
        val holder = pageHolders[currentCategory.categoryId] ?: return
        val index = holder.adapter.currentList.indexOfFirst { it.workId == targetId }
        if (index < 0) return
        holder.binding.vodWorkRecycler.post {
            holder.binding.vodWorkRecycler.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
        }
    }

    private fun cancelJobs(holder: CategoryPageHolder) {
        holder.loadJob?.cancel()
        holder.loadJob = null
        holder.snapshotJob?.cancel()
        holder.snapshotJob = null
    }

    private fun loadFromSnapshotThenRefresh(holder: CategoryPageHolder) {
        cancelJobs(holder)
        val categoryId = holder.category.categoryId
        val snapshotGeneration = VodCatalogGenerationPolicy.beginReload(generationOps, siteKey, categoryId)
        holder.activeGeneration = snapshotGeneration
        VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, 1)
        if (!VodHostWiring.catalogCoordinator.beginPageLoad(siteKey, categoryId, 1)) return
        renderPage(categoryId)
        holder.snapshotJob = hostActivity.lifecycleScope.launch {
            val snap = try {
                withContext(Dispatchers.IO) {
                    runCatching { VodHostWiring.snapshotStore(hostActivity).load(siteKey, categoryId) }.getOrNull()
                }
            } finally {
                if (snapshotGeneration == VodHostWiring.catalogCoordinator.currentCatalogGeneration(siteKey, categoryId)) {
                    VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, 1)
                }
            }
            if (snapshotGeneration != holder.activeGeneration) return@launch
            if (snap != null) {
                VodHostWiring.catalogCoordinator.applyPageResult(
                    siteKey, categoryId,
                    VodPageResult.Success(snap.page, snap.works, snap.hasMore),
                    snapshotGeneration,
                )
                holder.activeGeneration = VodCatalogGenerationPolicy.beginReload(generationOps, siteKey, categoryId)
            }
            loadPage(holder, 1)
        }
    }

    private fun loadPage(holder: CategoryPageHolder, page: Int, forceRefresh: Boolean = false) {
        val categoryId = holder.category.categoryId
        if (!VodHostWiring.catalogCoordinator.beginPageLoad(siteKey, categoryId, page)) return
        val generation = holder.activeGeneration
        renderPage(categoryId)
        holder.loadJob?.cancel()
        holder.loadJob = hostActivity.lifecycleScope.launch {
            try {
                val discovery = withContext(Dispatchers.IO) {
                    VodHostWiring.discoveryProvider(hostActivity).discover(
                        mediaType = categoryId,
                        page = page,
                        forceRefresh = forceRefresh,
                        onBackgroundRefresh = { bgResult ->
                            hostActivity.runOnUiThread {
                                if (generation != holder.activeGeneration) return@runOnUiThread
                                if (bgResult is VodDiscoveryResult.Success) {
                                    if (!bgResult.refreshFailed) {
                                        val refreshed = toPageResult(categoryId, page, bgResult)
                                        VodHostWiring.catalogCoordinator.applyPageResult(
                                            siteKey, categoryId, refreshed, generation,
                                        )
                                        renderPage(categoryId)
                                    } else {
                                        showHint(holder, "刷新失败，显示上次内容")
                                    }
                                }
                            }
                        },
                    )
                }
                if (generation != holder.activeGeneration) return@launch
                val result = toPageResult(categoryId, page, discovery)
                val applied = VodHostWiring.catalogCoordinator.applyPageResult(siteKey, categoryId, result, generation)
                if (generation == VodHostWiring.catalogCoordinator.currentCatalogGeneration(siteKey, categoryId)) {
                    VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, page)
                }
                renderPage(categoryId)
                if (discovery is VodDiscoveryResult.Success && discovery.refreshFailed) {
                    showHint(holder, "刷新失败，显示上次内容")
                }
                if (page == 1) restoreScrollState(holder)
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

    private fun maybeLoadMore(holder: CategoryPageHolder) {
        val categoryId = holder.category.categoryId
        val state = currentState(categoryId) ?: return
        if (state.view != VodCatalogViewState.LIST || !state.hasMore) return
        val snapshot = VodHostWiring.catalogCoordinator.snapshotOf(siteKey, categoryId)
            ?: return
        val nextPage = (snapshot.loadedPages.maxOrNull() ?: 0) + 1
        if (nextPage in snapshot.loadedPages || nextPage in snapshot.failedPages) return
        if (VodHostWiring.catalogCoordinator.hasInFlightPage(siteKey, categoryId, nextPage)) return
        loadPage(holder, nextPage)
    }

    private fun currentState(categoryId: String): VodCatalogUiState? {
        val snapshot = VodHostWiring.catalogCoordinator.snapshotOf(siteKey, categoryId)
            ?: return null
        val inFlight = (1..(snapshot.loadedPages.maxOrNull() ?: 1)).filter {
            VodHostWiring.catalogCoordinator.hasInFlightPage(siteKey, categoryId, it)
        }.toSet()
        return VodCatalogUiReducer.reduce(VodCatalogUiInput(snapshot, inFlight))
    }

    private fun renderPage(categoryId: String) {
        val holder = pageHolders[categoryId] ?: return
        val state = currentState(categoryId) ?: VodCatalogUiReducer.reduce(
            VodCatalogUiInput(
                snapshot = null,
                inFlightPages = if (
                    VodHostWiring.catalogCoordinator.hasInFlightPage(siteKey, categoryId, 1)
                ) setOf(1) else emptySet(),
            ),
        )
        holder.lastViewState = state.view
        holder.adapter.submitList(state.works)
        when (state.view) {
            VodCatalogViewState.FIRST_LOADING -> showHint(holder, null, loading = true)
            VodCatalogViewState.FIRST_PAGE_ERROR ->
                showHint(holder, loadErrorText(state.loadError), retry = { loadPage(holder, 1) })
            VodCatalogViewState.EMPTY -> showHint(holder, "当前栏目暂无内容")
            VodCatalogViewState.LIST ->
                showHint(holder, if (state.refreshFailed) "刷新失败，显示上次内容" else null)
            VodCatalogViewState.PARTIAL_RETRY -> {
                val page = state.retryPages.minOrNull() ?: 1
                showHint(holder, "部分内容加载失败", retry = { loadPage(holder, page) })
            }
        }
        if (categoryId == currentCategory.categoryId) {
            holder.binding.vodWorkRecycler.post { notifyCategoryState(holder) }
        }
    }

    private fun isHolderHeaderLocked(holder: CategoryPageHolder): Boolean =
        holder.lastViewState == VodCatalogViewState.FIRST_LOADING ||
            holder.lastViewState == VodCatalogViewState.FIRST_PAGE_ERROR ||
            holder.lastViewState == VodCatalogViewState.EMPTY

    private fun notifyCategoryState(holder: CategoryPageHolder) {
        val recycler = holder.binding.vodWorkRecycler
        val canScroll = recycler.canScrollVertically(1) || recycler.canScrollVertically(-1)
        onCategoryStateChanged?.invoke(categories, currentIndex, isHolderHeaderLocked(holder), canScroll)
    }

    private fun showHint(
        holder: CategoryPageHolder,
        text: String?,
        loading: Boolean = false,
        retry: (() -> Unit)? = null,
    ) {
        holder.binding.vodCatalogLoading.visibility = if (loading) View.VISIBLE else View.GONE
        holder.binding.vodCatalogHintContainer.visibility = if (text == null) View.GONE else View.VISIBLE
        holder.binding.vodCatalogHint.text = text.orEmpty()
        holder.binding.vodCatalogRetry.visibility = if (retry != null) View.VISIBLE else View.GONE
        holder.binding.vodCatalogRetry.setOnClickListener { retry?.invoke() }
    }

    private fun loadErrorText(error: VodLoadError?): String = when (error) {
        VodLoadError.NETWORK -> "网络异常，请检查连接后重试"
        VodLoadError.TIMEOUT -> "请求超时，请稍后重试"
        VodLoadError.PARSE -> "内容解析失败，请稍后重试"
        VodLoadError.UPSTREAM -> "元数据服务异常，请稍后重试"
        null -> "加载失败，请稍后重试"
    }

    private fun openDetail(work: VodWorkSummary, poster: View) {
        val intent = VodDetailActivity.createIntent(hostActivity, work)
        if (!SpringMotionHelper.animationsEnabled(hostActivity) || !poster.isAttachedToWindow) {
            hostActivity.startActivity(intent)
            return
        }
        val posterName = "vod_poster_${work.siteKey}_${work.workId}"
        poster.transitionName = posterName
        intent.putExtra(VodDetailActivity.EXTRA_SHARED_POSTER_NAME, posterName)
        val options = ActivityOptionsCompat.makeSceneTransitionAnimation(
            hostActivity,
            poster,
            posterName,
        ).toBundle()
        hostActivity.startActivity(intent, options)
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
        )
    }
}
