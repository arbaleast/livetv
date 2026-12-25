package com.livetv.android.ui.vod

import android.os.Parcelable
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityOptionsCompat
import androidx.core.view.doOnNextLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.livetv.android.R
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
import com.livetv.android.domain.vod.ui.VodCatalogActivationPolicy
import com.livetv.android.domain.vod.ui.VodCatalogGenerationPolicy
import com.livetv.android.domain.vod.ui.VodCatalogPaginationMath
import com.livetv.android.domain.vod.ui.VodCatalogPaginationState
import com.livetv.android.domain.vod.ui.VodCatalogPageRequestState
import com.livetv.android.domain.vod.ui.VodCatalogPosterLoadPolicy
import com.livetv.android.domain.vod.ui.VodCatalogScrollPhase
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
        val footerAdapter: VodCatalogFooterAdapter,
        val pagination: VodCatalogPaginationState,
        val baseTopPx: Int,
        val baseBottomPx: Int,
        val spanCount: Int,
        var activeGeneration: Long = 0L,
        var loadJob: Job? = null,
        var snapshotJob: Job? = null,
        val requestState: VodCatalogPageRequestState = VodCatalogPageRequestState(),
        var pullDistance: Int = 0,
        var posterScrollPhase: VodCatalogScrollPhase = VodCatalogScrollPhase.IDLE,
        var lastViewState: VodCatalogViewState = VodCatalogViewState.FIRST_LOADING,
    )

    /** 顶部挖孔在窗口坐标系中的水平占用范围，用于分类栏上提到屏幕顶端时横向避让。 */
    data class TopCutoutSpan(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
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
    private val categoryChipViews = mutableListOf<View>()
    private var categoryCutoutSpacer: View? = null
    private var categoryCutoutSpacerAnchorIndex: Int = -1
    private var categoryCutoutSpacerWidthPx: Int = 0
    private var topCutoutSpans: List<TopCutoutSpan> = emptyList()
    private var headerCollapsed: Boolean = false
    private val categoryCutoutAvoidanceRunnable = Runnable { applyCategoryCutoutAvoidance() }

    private val generationOps = object : VodCatalogGenerationPolicy.GenerationOps {
        override fun nextCatalogGeneration(siteKey: String, categoryId: String): Long =
            VodHostWiring.catalogCoordinator.nextCatalogGeneration(siteKey, categoryId)
    }

    init {
        binding.vodCategoryScroll.setOnScrollChangeListener { _, scrollX, _, oldScrollX, _ ->
            if (scrollX != oldScrollX && headerCollapsed && inlineCategoryBarVisible) {
                binding.vodCategoryScroll.removeCallbacks(categoryCutoutAvoidanceRunnable)
                binding.vodCategoryScroll.postDelayed(
                    categoryCutoutAvoidanceRunnable,
                    CATEGORY_CUTOUT_SCROLL_SETTLE_DELAY_MS,
                )
            }
        }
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
        binding.vodCategoryScroll.background?.alpha = 0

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
            binding.vodCategoryScroll.background?.alpha = 0
            binding.vodPaneContent.translationY = 0f
        }
        applyCategoryCutoutAvoidance()
        updateRecyclerTopPaddings()
    }

    /** 竖屏顶栏收起/浮现时，同步平移内容区使分类栏吸顶在状态栏安全区正下方。 */
    fun setHeaderCollapsed(collapsed: Boolean, collapseOffsetPx: Int, animate: Boolean) {
        headerCollapsed = collapsed
        if (!inlineCategoryBarVisible) {
            binding.vodCategoryScroll.background?.alpha = 0
            binding.vodPaneContent.translationY = 0f
            return
        }
        // 收起态分类栏容器向上承接 statusBarTop 区域：用页面同源渐变替代孤立纯黑状态栏遮罩。
        binding.vodCategoryScroll.background?.alpha = if (collapsed) 255 else 0
        binding.vodPaneTopScrim.visibility =
            if (!showTopScrim || collapsed) View.GONE else View.VISIBLE
        val targetY = if (collapsed) -collapseOffsetPx.coerceAtLeast(0).toFloat() else 0f
        if (animate) {
            com.livetv.android.ui.shared.SpringMotionHelper.springTranslationY(
                binding.vodPaneContent,
                targetY,
            )
        } else {
            binding.vodPaneContent.translationY = targetY
        }
        applyCategoryCutoutAvoidance()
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
        topCutoutSpans: List<TopCutoutSpan> = emptyList(),
    ) {
        lastSafeBottomPx = safeBottomPx
        this.topCutoutSpans = topCutoutSpans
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
            holder.adapter.posterTargetWidthPx =
                resolvePosterTargetWidthPx(holder.spanCount, holder.binding.vodWorkRecycler)
        }
        binding.vodCategoryTabs.post { applyCategoryCutoutAvoidance() }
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
        holder.pagination.beginReload()
        renderFooter(holder)
        // 世代推进后以新请求身份接管在途槽位；旧请求结束时不会释放新请求的占用。
        loadPage(holder, 1, forceRefresh = true, supersedeInFlight = true)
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
        binding.vodCategoryScroll.removeCallbacks(categoryCutoutAvoidanceRunnable)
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
            posterTargetWidthPx = resolvePosterTargetWidthPx(spanCount, pageBinding.vodWorkRecycler)
            postersEnabled = category.categoryId == currentCategory.categoryId
        }
        val footerAdapter = VodCatalogFooterAdapter { page ->
            retryFailedPageForCategory(category.categoryId, page)
        }
        val concatAdapter = ConcatAdapter(adapter, footerAdapter)
        val layoutManager = GridLayoutManager(hostActivity, spanCount).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int = VodCatalogPaginationMath.spanSize(
                    position = position,
                    totalItemCount = concatAdapter.itemCount,
                    footerItemCount = footerAdapter.itemCount,
                    spanCount = spanCount,
                )
            }
        }
        val baseTopPx = pageBinding.vodWorkRecycler.paddingTop
        val baseBottomPx = pageBinding.vodWorkRecycler.paddingBottom
        val holder = CategoryPageHolder(
            category = category,
            binding = pageBinding,
            adapter = adapter,
            footerAdapter = footerAdapter,
            pagination = VodCatalogPaginationState(),
            baseTopPx = baseTopPx,
            baseBottomPx = baseBottomPx,
            spanCount = spanCount,
        )
        pageBinding.vodWorkRecycler.layoutManager = layoutManager
        pageBinding.vodWorkRecycler.adapter = concatAdapter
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
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (category.categoryId != currentCategory.categoryId) return
                val previousPhase = holder.posterScrollPhase
                val phase = when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> VodCatalogScrollPhase.DRAGGING
                    RecyclerView.SCROLL_STATE_SETTLING -> VodCatalogScrollPhase.SETTLING
                    else -> VodCatalogScrollPhase.IDLE
                }
                holder.posterScrollPhase = phase
                holder.adapter.memoryOnlyPosterLoads = !VodCatalogPosterLoadPolicy.allowsUncachedPosterLoad(phase)
                if (VodCatalogPosterLoadPolicy.shouldRefillVisible(phase, previousPhase)) {
                    refreshVisiblePosters(holder, reason = "idle_after_settling")
                }
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (category.categoryId == currentCategory.categoryId) {
                    val canScroll = recyclerView.canScrollVertically(1) || recyclerView.canScrollVertically(-1)
                    onVerticalScroll?.invoke(dy, canScroll, isHolderHeaderLocked(holder))
                }
                if (dy > 0) maybeLoadMore(holder)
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

    private fun resolvePosterTargetWidthPx(spanCount: Int, recycler: RecyclerView): Int =
        VodCatalogPosterLoadPolicy.posterColumnWidthPx(
            viewportWidthPx = hostActivity.resources.displayMetrics.widthPixels,
            contentHorizontalPaddingPx = binding.vodPaneContent.paddingLeft + binding.vodPaneContent.paddingRight,
            listHorizontalPaddingPx = recycler.paddingLeft + recycler.paddingRight,
            horizontalSpacingPx = dpToPx(GRID_H_SPACING_DP),
            spanCount = spanCount,
        )

    private fun dpToPx(dp: Int): Int =
        (dp * hostActivity.resources.displayMetrics.density).roundToInt()

    private fun buildCategoryTabs() {
        categoryCutoutSpacer?.let { spacer ->
            (spacer.parent as? ViewGroup)?.removeView(spacer)
        }
        categoryCutoutSpacer = null
        categoryCutoutSpacerAnchorIndex = -1
        categoryCutoutSpacerWidthPx = 0
        categoryChipViews.clear()
        binding.vodCategoryTabs.removeAllViews()
        val inflater = LayoutInflater.from(hostActivity)
        categories.forEachIndexed { idx, category ->
            val selected = idx == currentIndex
            val chipBinding = ItemVodChipBinding.inflate(inflater, binding.vodCategoryTabs, false)
            chipBinding.vodChipText.text = category.name
            chipBinding.vodChipRoot.isSelected = selected
            chipBinding.vodChipRoot.setOnClickListener { selectCategoryAt(idx) }
            binding.vodCategoryTabs.addView(chipBinding.root)
            categoryChipViews.add(chipBinding.root)
        }
        binding.vodCategoryTabs.post { applyCategoryCutoutAvoidance() }
    }

    /**
     * 分类栏上提到屏幕顶端时，若某个分类胶囊落入挖孔水平范围，在它前面插入透明占位，
     * 让胶囊绕开挖孔继续横向排列；顶栏展开后移除占位恢复原有间距。
     */
    private fun applyCategoryCutoutAvoidance() {
        val parent = binding.vodCategoryTabs
        val chips = categoryChipViews.filter { it.parent === parent }
        val placement = computeCategoryCutoutPlacement(parent, chips)
        val currentSpacer = categoryCutoutSpacer
        val currentValid = currentSpacer?.parent === parent
        val currentAnchor = if (currentValid) categoryCutoutSpacerAnchorIndex else -1
        val currentWidth = if (currentValid) categoryCutoutSpacerWidthPx else 0
        if (placement != null && placement.anchorIndex == currentAnchor && placement.widthPx == currentWidth) {
            return
        }
        currentSpacer?.let { (it.parent as? ViewGroup)?.removeView(it) }
        categoryCutoutSpacer = null
        categoryCutoutSpacerAnchorIndex = -1
        categoryCutoutSpacerWidthPx = 0
        if (placement == null || placement.widthPx <= 0) return
        val anchor = chips.getOrNull(placement.anchorIndex) ?: return
        val params = LinearLayout.LayoutParams(placement.widthPx, 1)
        val spacer = Space(hostActivity).apply { layoutParams = params }
        parent.addView(spacer, parent.indexOfChild(anchor), params)
        categoryCutoutSpacer = spacer
        categoryCutoutSpacerAnchorIndex = placement.anchorIndex
        categoryCutoutSpacerWidthPx = placement.widthPx
    }

    private fun computeCategoryCutoutPlacement(
        parent: LinearLayout,
        chips: List<View>,
    ): VodCategoryCutoutGeometry.SpacerPlacement? {
        if (!headerCollapsed || !inlineCategoryBarVisible || chips.isEmpty() ||
            parent.height <= 0 || chips.any { it.width <= 0 } || topCutoutSpans.isEmpty()
        ) {
            return null
        }
        val clearance = hostActivity.resources.getDimensionPixelSize(
            R.dimen.mobile_home_category_cutout_clearance,
        )
        val scrollLocation = IntArray(2)
        binding.vodCategoryScroll.getLocationInWindow(scrollLocation)
        val tabsOriginXInWindowPx = scrollLocation[0] + parent.left
        val chipTopInWindowPx = scrollLocation[1] + parent.top
        val chipMetrics = chips.map { chip ->
            val lp = chip.layoutParams as? ViewGroup.MarginLayoutParams
            VodCategoryCutoutGeometry.ChipMetrics(
                widthPx = chip.width,
                marginStartPx = lp?.marginStart ?: lp?.leftMargin ?: 0,
                marginEndPx = lp?.marginEnd ?: lp?.rightMargin ?: 0,
            )
        }
        val bands = topCutoutSpans.map { span ->
            VodCategoryCutoutGeometry.CutoutBand(
                left = span.left,
                top = span.top,
                right = span.right,
                bottom = span.bottom,
            )
        }
        return VodCategoryCutoutGeometry.requiredSpacer(
            chips = chipMetrics,
            tabsOriginXInWindowPx = tabsOriginXInWindowPx,
            scrollXPx = binding.vodCategoryScroll.scrollX,
            chipTopInWindowPx = chipTopInWindowPx,
            chipBottomInWindowPx = chipTopInWindowPx + parent.height,
            bands = bands,
            clearancePx = clearance,
        )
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
        when (VodCatalogActivationPolicy.decide(holder.requestState.inFlight, memoryFresh)) {
            VodCatalogActivationPolicy.Action.NO_OP_IN_FLIGHT -> {
                // 当前分类已有在途请求：幂等返回，不释放占用也不启动重复请求。
                renderPage(category.categoryId)
            }
            VodCatalogActivationPolicy.Action.USE_MEMORY -> {
                cancelJobs(holder)
                holder.activeGeneration = VodHostWiring.catalogCoordinator
                    .currentCatalogGeneration(siteKey, category.categoryId)
                renderPage(category.categoryId)
                restoreScrollState(holder)
            }
            VodCatalogActivationPolicy.Action.LOAD -> {
                holder.pagination.beginReload()
                renderFooter(holder)
                loadFromSnapshotThenRefresh(holder)
            }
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
            if (shouldLoad) {
                holder.adapter.memoryOnlyPosterLoads = false
                refreshVisiblePosters(holder, reason = "category_active")
            } else {
                cancelBoundPosterLoads(holder)
            }
        }
    }

    /** 离屏分类页关闭海报后，取消当前已绑定卡片的在途订阅，避免旧页继续占用取图队列。 */
    private fun cancelBoundPosterLoads(holder: CategoryPageHolder) {
        val recycler = holder.binding.vodWorkRecycler
        for (index in 0 until recycler.childCount) {
            val poster = recycler.getChildAt(index).findViewById<ImageView>(R.id.vodWorkPoster) ?: continue
            posterLoader.cancel(poster)
        }
    }

    /** 只对可见区间执行局部刷新，由适配器按当前滚动策略决定是否发起磁盘/网络加载。 */
    private fun refreshVisiblePosters(holder: CategoryPageHolder, reason: String) {
        val recycler = holder.binding.vodWorkRecycler
        val layoutManager = recycler.layoutManager as? GridLayoutManager ?: return
        val range = VodCatalogPosterLoadPolicy.visibleRange(
            firstVisible = layoutManager.findFirstVisibleItemPosition(),
            lastVisible = layoutManager.findLastVisibleItemPosition(),
            itemCount = holder.adapter.itemCount,
        ) ?: return
        val refreshedCount = range.last - range.first + 1
        holder.adapter.notifyItemRangeChanged(range.first, refreshedCount)
        Log.i("VodNavPerf", "poster_visible_refill reason=$reason refreshed=$refreshedCount")
        recycler.doOnNextLayout {
            val stats = posterLoader.queueStats()
            Log.i(
                "VodNavPerf",
                "poster_queue reason=$reason queued=${stats.queued} inFlight=${stats.inFlight} refreshed=$refreshedCount",
            )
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
        val categoryId = holder.category.categoryId
        val requestToken = holder.requestState.tryStart() ?: return
        cancelJobs(holder)
        val snapshotGeneration = VodCatalogGenerationPolicy.beginReload(generationOps, siteKey, categoryId)
        holder.activeGeneration = snapshotGeneration
        if (!VodHostWiring.catalogCoordinator.beginPageLoad(
                siteKey, categoryId, 1, requestToken, snapshotGeneration,
            )
        ) {
            holder.requestState.finish(requestToken)
            return
        }
        renderPage(categoryId)
        holder.snapshotJob = hostActivity.lifecycleScope.launch {
            try {
                val snap = withContext(Dispatchers.IO) {
                    runCatching { VodHostWiring.snapshotStore(hostActivity).load(siteKey, categoryId) }.getOrNull()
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
                runNetworkLoad(
                    holder = holder,
                    page = 1,
                    generation = holder.activeGeneration,
                    forceRefresh = false,
                )
            } finally {
                releaseRequest(holder, 1, requestToken)
            }
        }
    }

    private fun loadPage(
        holder: CategoryPageHolder,
        page: Int,
        forceRefresh: Boolean = false,
        supersedeInFlight: Boolean = false,
    ) {
        val categoryId = holder.category.categoryId
        val requestToken = if (supersedeInFlight) {
            holder.requestState.beginNew()
        } else {
            holder.requestState.tryStart() ?: return
        }
        val generation = holder.activeGeneration
        if (!VodHostWiring.catalogCoordinator.beginPageLoad(
                siteKey, categoryId, page, requestToken, generation,
            )
        ) {
            holder.requestState.finish(requestToken)
            return
        }
        holder.pagination.markLoading(page, requestToken)
        renderPage(categoryId)
        holder.loadJob?.cancel()
        holder.loadJob = hostActivity.lifecycleScope.launch {
            try {
                runNetworkLoad(holder, page, generation, forceRefresh)
            } finally {
                releaseRequest(holder, page, requestToken)
            }
        }
    }

    private suspend fun runNetworkLoad(
        holder: CategoryPageHolder,
        page: Int,
        generation: Long,
        forceRefresh: Boolean,
    ) {
        val categoryId = holder.category.categoryId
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
        if (generation != holder.activeGeneration) return
        val result = toPageResult(categoryId, page, discovery)
        val applied = VodHostWiring.catalogCoordinator.applyPageResult(siteKey, categoryId, result, generation)
        if (generation == VodHostWiring.catalogCoordinator.currentCatalogGeneration(siteKey, categoryId)) {
            renderPage(categoryId)
        }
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
    }

    /** 只有请求所有者能在 finally 中释放，且释放前校验请求身份；旧请求不会误删新占用。 */
    private fun releaseRequest(holder: CategoryPageHolder, page: Int, requestToken: Long) {
        val categoryId = holder.category.categoryId
        holder.requestState.finish(requestToken)
        holder.pagination.finishLoading(page, requestToken)
        VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, page, requestToken)
        renderFooter(holder)
        // 请求释放后再按当前布局状态触发一次 auto-fill 检查。
        // 不可用 submitList(currentList) 重提交：AsyncListDiffer 每次 submitList 都会递增 generation，
        // 若上一条列表 diff 尚未落地就会被判过期丢弃，列表会一直停留在空态。
        onWorksCommitted(holder, categoryId)
    }

    private fun toPageResult(
        categoryId: String,
        page: Int,
        result: VodDiscoveryResult<List<VodDiscoveryItem>>,
    ): VodPageResult = when (result) {
        is VodDiscoveryResult.Success -> {
            val works = result.data.map { item -> item.toWorkSummary(categoryId) }
            VodPageResult.Success(
                page = page,
                works = works,
                hasMore = VodCatalogPaginationMath.hasMore(works.size),
            )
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
        val recycler = holder.binding.vodWorkRecycler
        val layoutManager = recycler.layoutManager as? GridLayoutManager ?: return
        if (!VodCatalogPaginationMath.shouldPreload(
                workCount = holder.adapter.itemCount,
                lastVisibleAdapterPosition = layoutManager.findLastVisibleItemPosition(),
                spanCount = layoutManager.spanCount,
            )
        ) {
            return
        }
        val snapshot = VodHostWiring.catalogCoordinator.snapshotOf(siteKey, categoryId)
            ?: return
        val nextPage = (snapshot.loadedPages.maxOrNull() ?: 0) + 1
        if (nextPage in snapshot.loadedPages || nextPage in snapshot.failedPages) return
        if (VodHostWiring.catalogCoordinator.hasInFlightPage(siteKey, categoryId, nextPage)) return
        loadPage(holder, nextPage)
    }

    /**
     * 显式重试入口：只接受 Footer ERROR 记录的精确失败页，移除失败标记后按原页码重新发起。
     */
    fun retryFailedPage(page: Int) {
        if (!attached) return
        val holder = pageHolders[currentCategory.categoryId] ?: getOrCreateHolder(currentCategory)
        retryFailedPage(holder, page)
    }

    private fun retryFailedPageForCategory(categoryId: String, page: Int) {
        val holder = pageHolders[categoryId] ?: return
        retryFailedPage(holder, page)
    }

    private fun retryFailedPage(holder: CategoryPageHolder, page: Int) {
        val categoryId = holder.category.categoryId
        val retryPage = holder.pagination.retryFailedPage(page) ?: return
        if (holder.requestState.inFlight) return
        if (VodHostWiring.catalogCoordinator.hasInFlightPage(siteKey, categoryId, retryPage)) return
        val snapshot = VodHostWiring.catalogCoordinator.snapshotOf(siteKey, categoryId) ?: return
        if (retryPage !in snapshot.failedPages) return
        if (!VodHostWiring.catalogCoordinator.clearFailedPage(siteKey, categoryId, retryPage)) return
        loadPage(holder, retryPage)
    }

    /**
     * 首屏数据不足以填满视口时的有限自动补充：每分类最多 2 页，
     * 无更多页、存在失败页或视口已填满时立即停止。
     */
    private fun maybeAutoFill(holder: CategoryPageHolder) {
        val categoryId = holder.category.categoryId
        if (!attached || categoryId != currentCategory.categoryId) return
        if (holder.requestState.inFlight) return
        val recycler = holder.binding.vodWorkRecycler
        if (!recycler.isLaidOut || recycler.height <= 0) return
        if (recycler.computeVerticalScrollRange() >= recycler.height) return
        val layoutManager = recycler.layoutManager as? GridLayoutManager ?: return
        if (layoutManager.findFirstVisibleItemPosition() == RecyclerView.NO_POSITION) return
        val state = currentState(categoryId) ?: return
        if (!holder.pagination.canAutoFill(state.view, state.hasMore)) return
        val snapshot = VodHostWiring.catalogCoordinator.snapshotOf(siteKey, categoryId) ?: return
        if (snapshot.failedPages.isNotEmpty()) return
        val nextPage = (snapshot.loadedPages.maxOrNull() ?: 0) + 1
        if (nextPage in snapshot.loadedPages) return
        if (VodHostWiring.catalogCoordinator.hasInFlightPage(siteKey, categoryId, nextPage)) return
        holder.pagination.recordAutoFill()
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
        holder.pagination.updateFromUi(state.view, state.hasMore, state.retryPages)
        renderFooter(holder)
        holder.adapter.submitList(state.works) { onWorksCommitted(holder, categoryId) }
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
    }

    /** 列表 diff 提交并完成布局后，再读取视口高度触发 auto-fill。 */
    private fun onWorksCommitted(holder: CategoryPageHolder, categoryId: String) {
        if (!attached || categoryId != currentCategory.categoryId) return
        val recycler = holder.binding.vodWorkRecycler
        val action = {
            if (attached && categoryId == currentCategory.categoryId) {
                notifyCategoryState(holder)
                maybeAutoFill(holder)
            }
        }
        if (recycler.isLayoutRequested) {
            recycler.doOnNextLayout { action() }
        } else {
            recycler.post { action() }
        }
    }

    private fun renderFooter(holder: CategoryPageHolder) {
        holder.footerAdapter.state = holder.pagination.footerState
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

    /** 暂停当前 L1 列表的海报在途/排队请求；[keepUrl] 非空时保活目标图供 L2 合并。 */
    fun pausePosterLoads(keepUrl: String? = null): VodPosterCancelStats {
        val stats = posterLoader.cancelScope(keepUrl)
        Log.i(
            "VodNavPerf",
            "poster_pause cancelled_in_flight_count=${stats.cancelledInFlightCount} " +
                "cancelled_queued_count=${stats.cancelledQueuedCount}",
        )
        return stats
    }

    /** 恢复当前可见栏目的可见卡片未命中海报，保留缓存与滚动位置。 */
    fun resumeVisiblePosterLoads() {
        val holder = pageHolders[currentCategory.categoryId] ?: return
        holder.adapter.memoryOnlyPosterLoads = false
        refreshVisiblePosters(holder, reason = "resume_visible")
    }

    private fun openDetail(work: VodWorkSummary, poster: View) {
        val clickAtMs = android.os.SystemClock.elapsedRealtime()
        val stats = pausePosterLoads(keepUrl = work.posterUrl)
        android.util.Log.i(
            "VodNavPerf",
            "openDetail clickAtMs=$clickAtMs pre_cancelled_count=${stats.totalCancelled}",
        )
        val intent = VodDetailActivity.createIntent(hostActivity, work)
            .putExtra(VodDetailActivity.EXTRA_CLICK_AT_MS, clickAtMs)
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
        private const val CATEGORY_CUTOUT_SCROLL_SETTLE_DELAY_MS = 80L

        private val DEFAULT_CATEGORIES: List<VodCategory> = listOf(
            VodCategory(DISCOVERY_SITE_KEY, "movie", "电影"),
            VodCategory(DISCOVERY_SITE_KEY, "tv", "电视剧"),
            VodCategory(DISCOVERY_SITE_KEY, "anime", "动漫"),
        )
    }
}
