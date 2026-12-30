package com.livetv.android.ui.vod

import android.content.Intent
import android.graphics.Typeface
import android.os.Parcelable
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityOptionsCompat
import androidx.core.view.ViewCompat
import androidx.core.view.doOnNextLayout
import androidx.coordinatorlayout.widget.CoordinatorLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.carousel.CarouselLayoutManager
import com.google.android.material.carousel.CarouselSnapHelper
import com.google.android.material.carousel.HeroCarouselStrategy
import com.livetv.android.R
import com.livetv.android.data.vod.VodDiscoveryItem
import com.livetv.android.data.vod.VodDiscoveryResult
import com.livetv.android.data.vod.VodWatchHistoryRepository
import com.livetv.android.databinding.ItemMobileVodTabBinding
import com.livetv.android.databinding.ItemVodCatalogPageBinding
import com.livetv.android.databinding.ItemVodChipBinding
import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.VodContinueWatchingItem
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodWatchHistoryEntry
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import com.livetv.android.domain.vod.VodWatchHistoryState
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodCatalogCachePolicy
import com.livetv.android.domain.vod.ui.VodCatalogActivationPolicy
import com.livetv.android.domain.vod.ui.VodCatalogGenerationPolicy
import com.livetv.android.domain.vod.ui.VodCatalogPaginationMath
import com.livetv.android.domain.vod.ui.VodCatalogPaginationState
import com.livetv.android.domain.vod.ui.VodCatalogPageRequestState
import com.livetv.android.domain.vod.ui.VodCatalogPosterLoadPolicy
import com.livetv.android.domain.vod.ui.VodCatalogRenderPolicy
import com.livetv.android.domain.vod.ui.VodCatalogScrollPhase
import com.livetv.android.domain.vod.ui.VodCatalogScrollLockPolicy
import com.livetv.android.domain.vod.ui.VodCatalogUiInput
import com.livetv.android.domain.vod.ui.VodCatalogUiReducer
import com.livetv.android.domain.vod.ui.VodCatalogUiState
import com.livetv.android.domain.vod.ui.VodCatalogViewState
import com.livetv.android.ui.mobile.MobileAppDialogs
import com.livetv.android.ui.shared.SpringMotionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

/**
 * L1 影视发现分页控制器（ui/vod，Cinematic Broadcast 视觉规格）。
 *
 * 目录与分类（电影/电视剧/动漫）由 `VodHostWiring.discoveryProvider`（SWR 持久化缓存）驱动，
 * 内层采用 3 分类横向可滑动 `ViewPager2`（每分类独立列表与滚动状态），支持横屏单行合并顶栏与滚动收起联动。
 */
class VodCatalogPaneController(
    private val hostActivity: AppCompatActivity,
    private val binding: VodCatalogPaneViews,
    initialCategoryId: String? = null,
    private val showTopScrim: Boolean = true,
    private val onVerticalScroll: ((dy: Int, canScrollVertically: Boolean, isLockedState: Boolean) -> Unit)? = null,
    private val onCategoryStateChanged: ((categories: List<VodCategory>, selectedIndex: Int, isLockedState: Boolean, canScrollVertically: Boolean) -> Unit)? = null,
    private val enableContinueWatching: Boolean = false,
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
        var focusRestorePending: Boolean = false,
        var userScrolledSinceReload: Boolean = false,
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
    private var hostActive: Boolean = true
    private var inlineCategoryBarVisible: Boolean = true
    private var lastTopInsetPx: Int = 0
    private var lastSafeTopPx: Int = 0
    private var lastSafeBottomPx: Int = 0
    private val categoryChipViews = mutableListOf<View>()
    private var builtCategorySignature: List<String>? = null
    private var categoryCutoutSpacer: View? = null
    private var categoryCutoutSpacerAnchorIndex: Int = -1
    private var categoryCutoutSpacerWidthPx: Int = 0
    private var topCutoutSpans: List<TopCutoutSpan> = emptyList()
    private var headerCollapsed: Boolean = false
    private val categoryCutoutAvoidanceRunnable = Runnable { applyCategoryCutoutAvoidance() }
    private var watchHistoryRepository: VodWatchHistoryRepository? = null
    private var continueAdapter: VodContinueHeroAdapter? = null
    private var continueHistoryJob: Job? = null
    private var continueHistoryVisible: Boolean = false
    private var historyResolveJob: Job? = null
    private var historyResolvingKey: String? = null
    private var lastAppBarOffset: Int = 0
    private var appBarCollapsePx: Int = 0
    private var continueRelayRecycler: RecyclerView? = null
    private val historyTargetResolver by lazy { VodWatchHistoryTargetResolver(hostActivity.applicationContext) }

    private val generationOps = object : VodCatalogGenerationPolicy.GenerationOps {
        override fun nextCatalogGeneration(siteKey: String, categoryId: String): Long =
            VodHostWiring.catalogCoordinator.nextCatalogGeneration(siteKey, categoryId)
    }

    init {
        binding.vodCategoryScroll.setOnScrollChangeListener { _, scrollX, _, oldScrollX, _ ->
            if (scrollX != oldScrollX && inlineCategoryBarVisible &&
                (headerCollapsed || binding.usesAppBarLayout)
            ) {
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
        if (binding.usesAppBarLayout) setupAppBarDragLock()
        updateTopScrimVisibility()
        binding.vodCategoryScroll.visibility = if (inlineCategoryBarVisible) View.VISIBLE else View.GONE
        binding.setCategoryBarBackgroundAlpha(0)
        if (enableContinueWatching) setupContinueWatching()

        hostActivity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onResume(owner: LifecycleOwner) {
                resumeVisibleCategoryIfNeeded()
            }
        })

        setupCategoryPager()
        buildCategoryTabs()
        binding.vodCategoryPager.setCurrentItem(currentIndex, false)
        activateCategory(currentIndex, animateIndicator = false)
    }

    /**
     * 宿主切换影视面板可见性：移动端切到「直播」时置 false，切回「影视」时置 true；
     * TV 独立页无切换入口，保持默认 true。仅在由不可见恢复为可见且宿主处于 RESUMED 时
     * 按新鲜度策略决定是否加载，避免停留直播 Tab 时后台触发无意义影视加载。
     */
    fun setHostActive(active: Boolean) {
        if (hostActive == active) return
        hostActive = active
        if (active && attached &&
            hostActivity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            resumeVisibleCategoryIfNeeded()
        }
    }

    private fun resumeVisibleCategoryIfNeeded() {
        if (!attached) return
        val category = currentCategory
        val holder = pageHolders[category.categoryId] ?: return
        val memoryFresh = VodCatalogCachePolicy.isMemoryFresh(
            VodHostWiring.catalogCoordinator.snapshotOf(siteKey, category.categoryId)?.loadedPages,
        )
        when (
            VodCatalogActivationPolicy.decideResume(
                panelActive = hostActive,
                inFlight = holder.requestState.inFlight,
                memoryFresh = memoryFresh,
            )
        ) {
            VodCatalogActivationPolicy.Action.NO_OP_IN_FLIGHT,
            VodCatalogActivationPolicy.Action.USE_MEMORY -> {
                renderPage(category.categoryId)
                restoreFocusIfNeeded()
                refreshVisibleCategoryLocalOverlay()
            }
            VodCatalogActivationPolicy.Action.LOAD -> {
                startPreservingReload(holder, deferFocusRestore = true)
            }
            VodCatalogActivationPolicy.Action.NO_OP_INACTIVE -> Unit
        }
    }

    private fun startPreservingReload(holder: CategoryPageHolder, deferFocusRestore: Boolean) {
        saveScrollState(holder)
        if (deferFocusRestore && lastFocusedWorkId != null) {
            holder.focusRestorePending = true
        }
        holder.pagination.beginReload()
        renderFooter(holder)
        loadFromSnapshotThenRefresh(holder)
    }

    /**
     * 从 L2 返回或面板重新可见时，仅用本地豆瓣缓存对当前已展示列表做一次原地只读叠加。
     * 不发起网络请求；叠加结果无变化时不提交新列表，避免闪烁与焦点丢失。
     */
    private fun refreshVisibleCategoryLocalOverlay() {
        val categoryId = currentCategory.categoryId
        val snapshot = VodHostWiring.catalogCoordinator.snapshotOf(siteKey, categoryId) ?: return
        if (snapshot.orderedWorks.isEmpty()) return
        val generation = snapshot.loadGeneration
        hostActivity.lifecycleScope.launch {
            val overlaid = withContext(Dispatchers.IO) {
                VodHostWiring.catalogDoubanCacheOverlay(hostActivity)
                    .overlay(categoryId, snapshot.orderedWorks)
            }
            if (overlaid == snapshot.orderedWorks) return@launch
            VodHostWiring.catalogCoordinator.applyLocalWorkOverlay(
                siteKey = siteKey,
                categoryId = categoryId,
                generation = generation,
                overlaid = overlaid,
            ) ?: return@launch
            if (currentCategory.categoryId == categoryId) {
                renderPage(categoryId)
                restoreFocusIfNeeded()
            }
        }
    }

    fun setInlineCategoryBarVisible(visible: Boolean) {
        inlineCategoryBarVisible = visible
        binding.vodCategoryScroll.visibility = if (visible) View.VISIBLE else View.GONE
        binding.vodCategoryBottomScrim.visibility =
            if (visible && !binding.usesAppBarLayout) View.VISIBLE else View.GONE
        if (!visible) {
            binding.setCategoryBarBackgroundAlpha(0)
            binding.vodPaneContent.translationY = 0f
            appBarCollapsePx = 0
        }
        refreshContinueVisibility()
        if (binding.usesAppBarLayout) {
            updateTopScrimVisibility()
            updateCategoryIndicator(false)
        }
        applyCategoryCutoutAvoidance()
        updateRecyclerTopPaddings()
    }

    /** 竖屏顶栏收起/浮现时，同步平移内容区使分类栏吸顶在状态栏安全区正下方。 */
    fun setHeaderCollapsed(collapsed: Boolean, collapseOffsetPx: Int, animate: Boolean) {
        headerCollapsed = collapsed
        if (!inlineCategoryBarVisible) {
            binding.setCategoryBarBackgroundAlpha(0)
            binding.vodPaneContent.translationY = 0f
            return
        }
        if (binding.usesAppBarLayout) {
            // 手机端极简顶栏悬浮在列表之上：渐隐遮罩不随外层顶栏收起而消失，
            // 仅在外层顶栏（横屏 / 平板竖屏）隐藏时让整页上提，使 Tab 栏紧贴状态栏下方。
            updateTopScrimVisibility()
            val targetY = if (collapsed) {
                VodMinimalTopBarMetrics.collapsedTranslationForOuterHeader(
                    barTopOffsetPx = lastTopInsetPx,
                    safeTopPx = lastSafeTopPx,
                    barTopGapPx = topBarTopOffsetGapPx(),
                    inlineBarVisible = true,
                )
            } else {
                0f
            }
            if (animate) {
                SpringMotionHelper.springTranslationY(binding.vodPaneContent, targetY)
            } else {
                binding.vodPaneContent.translationY = targetY
            }
            applyCategoryCutoutAvoidance()
            return
        }
        // 收起态分类栏容器向上承接 statusBarTop 区域：用页面同源渐变替代孤立纯黑状态栏遮罩。
        binding.setCategoryBarBackgroundAlpha(if (collapsed) 255 else 0)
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
        lastSafeTopPx = safeTopPx
        this.topCutoutSpans = topCutoutSpans
        val topPadding = if (headerTotalHeightPx > 0) headerTotalHeightPx else safeTopPx
        lastTopInsetPx = topPadding
        binding.vodPaneContent.setPadding(safeLeftPx, 0, safeRightPx, 0)
        binding.vodCategoryScroll.setPadding(
            binding.vodCategoryScroll.paddingLeft,
            if (binding.usesAppBarLayout) 0 else topPadding,
            binding.vodCategoryScroll.paddingRight,
            binding.vodCategoryScroll.paddingBottom,
        )
        if (binding.usesAppBarLayout) {
            binding.appBarLayout?.setPadding(0, topPadding, 0, 0)
            binding.vodStatusBarMask?.let { mask ->
                val params = mask.layoutParams
                if (params.height != safeTopPx) {
                    params.height = safeTopPx
                    mask.layoutParams = params
                }
            }
            updateTopScrimGeometry()
        }
        pageHolders.values.forEach { holder ->
            applyRecyclerTopPadding(
                holder = holder,
                bottomPx = holder.baseBottomPx + safeBottomPx,
                compensateScrollIfAtTop = true,
            )
            holder.adapter.posterTargetWidthPx =
                resolvePosterTargetWidthPx(holder.spanCount, holder.binding.vodWorkRecycler)
        }
        if (binding.usesAppBarLayout) {
            updateCategoryIndicator(false)
        }
        binding.vodCategoryTabs.post { applyCategoryCutoutAvoidance() }
    }

    private fun recyclerTopPadding(baseTopPx: Int): Int =
        if (binding.usesAppBarLayout) {
            mobileRecyclerTopPadding(baseTopPx)
        } else if (inlineCategoryBarVisible) baseTopPx else baseTopPx + lastTopInsetPx

    /**
     * 手机端海报列表顶部内边距：静止态把第一排海报完整让到顶栏（与继续观看区）下方；
     * AppBar 收起量 [appBarCollapsePx] 直接从继续观看预留中扣除，使内容随折叠上移而不露出底部空白。
     */
    private fun mobileRecyclerTopPadding(baseTopPx: Int): Int {
        if (!inlineCategoryBarVisible) return lastTopInsetPx + baseTopPx
        val continueHeightPx = if (isContinueSectionShown()) {
            (continueSectionHeightPx() - appBarCollapsePx).coerceAtLeast(0)
        } else {
            0
        }
        return VodMinimalTopBarMetrics.listTopPaddingPx(
            barTopOffsetPx = lastTopInsetPx,
            barHeightPx = tabTouchHeightPx(),
            continueHeightPx = continueHeightPx,
            topGapPx = listTopGapPx(),
        )
    }

    private fun tabTouchHeightPx(): Int =
        hostActivity.resources.getDimensionPixelSize(R.dimen.mobile_vod_top_tab_touch_height)

    private fun continueSectionHeightPx(): Int =
        hostActivity.resources.getDimensionPixelSize(R.dimen.vod_continue_section_height)

    private fun listTopGapPx(): Int =
        hostActivity.resources.getDimensionPixelSize(R.dimen.mobile_vod_top_tab_list_gap)

    private fun topBarTopOffsetGapPx(): Int =
        hostActivity.resources.getDimensionPixelSize(R.dimen.mobile_vod_top_tab_top_offset)

    private fun topScrimBottomExtensionPx(): Int =
        hostActivity.resources.getDimensionPixelSize(R.dimen.mobile_vod_top_scrim_bottom_extension)

    private fun updateTopScrimVisibility() {
        if (!binding.usesAppBarLayout) {
            binding.vodPaneTopScrim.visibility = if (showTopScrim) View.VISIBLE else View.GONE
            return
        }
        binding.vodPaneTopScrim.visibility =
            if (showTopScrim && inlineCategoryBarVisible) View.VISIBLE else View.GONE
        updateTopScrimGeometry()
    }

    /** 顶部渐隐遮罩自屏幕最顶端延伸至顶栏下方约 22dp，高度随安全区与继续观看区显隐联动。 */
    private fun updateTopScrimGeometry() {
        if (!binding.usesAppBarLayout) return
        val height = VodMinimalTopBarMetrics.scrimHeightPx(
            barTopOffsetPx = lastTopInsetPx,
            barHeightPx = tabTouchHeightPx(),
            continueHeightPx = if (isContinueSectionShown()) continueSectionHeightPx() else 0,
            bottomExtensionPx = topScrimBottomExtensionPx(),
        )
        val scrim = binding.vodPaneTopScrim
        val params = scrim.layoutParams
        if (params.height != height) {
            params.height = height
            scrim.layoutParams = params
        }
    }

    /** 短圆角指示条居中于选中 Tab 下方；切换时 200ms 平滑位移，不可见或关闭动画时直接落位。 */
    private fun updateCategoryIndicator(animate: Boolean) {
        val indicator = binding.vodCategoryIndicator ?: return
        if (!inlineCategoryBarVisible) {
            indicator.animate().cancel()
            indicator.visibility = View.INVISIBLE
            return
        }
        val selected = categoryChipViews.getOrNull(currentIndex)
        val laidOut = selected != null && selected.parent === binding.vodCategoryTabs
        if (!laidOut || selected!!.width <= 0 || indicator.width <= 0) {
            indicator.visibility = View.INVISIBLE
            if (laidOut && (binding.vodCategoryTabs.isLayoutRequested ||
                    !binding.vodCategoryTabs.isLaidOut)
            ) {
                binding.vodCategoryTabs.post { updateCategoryIndicator(false) }
            }
            return
        }
        val targetX = VodMinimalTopBarMetrics.indicatorTranslationX(
            tabLeftPx = selected!!.left,
            tabWidthPx = selected.width,
            indicatorWidthPx = indicator.width,
        )
        val wasVisible = indicator.visibility == View.VISIBLE && indicator.isShown
        indicator.visibility = View.VISIBLE
        indicator.animate().cancel()
        val shouldAnimate = animate && wasVisible &&
            SpringMotionHelper.animationsEnabled(hostActivity)
        if (shouldAnimate) {
            indicator.animate()
                .translationX(targetX)
                .setDuration(VodMinimalTopBarMetrics.INDICATOR_ANIMATION_MS)
                .setInterpolator(PathInterpolator(0.4f, 0f, 0.2f, 1f))
                .start()
        } else {
            indicator.translationX = targetX
        }
    }

    private fun updateRecyclerTopPaddings(compensateScrollIfAtTop: Boolean = true) {
        pageHolders.values.forEach { holder ->
            applyRecyclerTopPadding(
                holder = holder,
                compensateScrollIfAtTop = compensateScrollIfAtTop,
            )
        }
    }

    private fun applyRecyclerTopPadding(
        holder: CategoryPageHolder,
        bottomPx: Int = holder.binding.vodWorkRecycler.paddingBottom,
        compensateScrollIfAtTop: Boolean,
    ) {
        val recycler = holder.binding.vodWorkRecycler
        val oldTop = recycler.paddingTop
        val newTop = recyclerTopPadding(holder.baseTopPx)
        val wasAtTop = !recycler.canScrollVertically(-1)
        if (oldTop != newTop || recycler.paddingBottom != bottomPx) {
            recycler.setPadding(
                recycler.paddingLeft,
                newTop,
                recycler.paddingRight,
                bottomPx,
            )
        }
        if (compensateScrollIfAtTop && wasAtTop && newTop != oldTop) {
            (recycler.layoutManager as? GridLayoutManager)?.scrollToPositionWithOffset(0, 0)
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
        continueHistoryJob?.cancel()
        continueHistoryJob = null
        cancelHistoryResolve()
        endContinueVerticalDrag()
        continueAdapter?.release()
        continueAdapter = null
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
                if (categories[position].categoryId != currentCategory.categoryId) {
                    pageHolder.adapter.postersEnabled = false
                }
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
                renderPage(categories[position].categoryId, allowAutoFill = false)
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
        // 海报局部刷新只更新图片内容，关闭 change animation 避免切 Tab / 返回时卡片亮度跳变。
        (pageBinding.vodWorkRecycler.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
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
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    holder.userScrolledSinceReload = true
                }
                if (category.categoryId != currentCategory.categoryId) return
                val previousPhase = holder.posterScrollPhase
                val phase = resolveScrollPhase(newState, holder.posterScrollPhase)
                holder.posterScrollPhase = phase
                holder.adapter.memoryOnlyPosterLoads = resolvePosterMemoryOnly(phase)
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

    private fun buildCategoryTabs(animateIndicator: Boolean = false) {
        categoryCutoutSpacer?.let { spacer ->
            (spacer.parent as? ViewGroup)?.removeView(spacer)
        }
        categoryCutoutSpacer = null
        categoryCutoutSpacerAnchorIndex = -1
        categoryCutoutSpacerWidthPx = 0
        categoryChipViews.clear()
        binding.vodCategoryTabs.removeAllViews()
        builtCategorySignature = categories.map { it.siteKey + "|" + it.categoryId + "|" + it.name }
        val inflater = LayoutInflater.from(hostActivity)
        categories.forEachIndexed { idx, category ->
            val selected = idx == currentIndex
            if (binding.usesAppBarLayout) {
                val tabBinding = ItemMobileVodTabBinding.inflate(
                    inflater,
                    binding.vodCategoryTabs,
                    false,
                )
                val tab = tabBinding.root
                tab.text = category.name
                tab.isSelected = selected
                tab.typeface = Typeface.create(
                    tab.typeface,
                    if (selected) {
                        VodMinimalTopBarMetrics.TAB_TEXT_WEIGHT_SELECTED
                    } else {
                        VodMinimalTopBarMetrics.TAB_TEXT_WEIGHT_UNSELECTED
                    },
                    false,
                )
                tab.setOnClickListener { selectCategoryAt(idx) }
                binding.vodCategoryTabs.addView(tab)
                categoryChipViews.add(tab)
            } else {
                val chipBinding = ItemVodChipBinding.inflate(inflater, binding.vodCategoryTabs, false)
                chipBinding.vodChipText.text = category.name
                chipBinding.vodChipRoot.isSelected = selected
                chipBinding.vodChipRoot.setOnClickListener { selectCategoryAt(idx) }
                binding.vodCategoryTabs.addView(chipBinding.root)
                categoryChipViews.add(chipBinding.root)
            }
        }
        binding.vodCategoryTabs.doOnNextLayout {
            updateCategoryIndicator(animateIndicator)
            applyCategoryCutoutAvoidance()
        }
        binding.vodCategoryTabs.post { binding.vodCategoryTabs.requestLayout() }
    }

    /**
     * 分类集合未变化时只更新选中态与指示条，避免每次切换都 removeAllViews/addView。
     * 重建后的子 Tab 若未再经历一次 measure/layout 会停留在 0×0，导致文字不可见。
     */
    private fun updateCategoryTabs(animateIndicator: Boolean) {
        val signature = categories.map { it.siteKey + "|" + it.categoryId + "|" + it.name }
        if (builtCategorySignature != signature || categoryChipViews.size != categories.size) {
            buildCategoryTabs(animateIndicator)
            return
        }
        categoryChipViews.forEachIndexed { idx, tab ->
            val selected = idx == currentIndex
            tab.isSelected = selected
            if (binding.usesAppBarLayout) {
                val textView = tab as? TextView ?: return@forEachIndexed
                textView.typeface = Typeface.create(
                    textView.typeface,
                    if (selected) {
                        VodMinimalTopBarMetrics.TAB_TEXT_WEIGHT_SELECTED
                    } else {
                        VodMinimalTopBarMetrics.TAB_TEXT_WEIGHT_UNSELECTED
                    },
                    false,
                )
            }
        }
        binding.vodCategoryTabs.doOnNextLayout {
            updateCategoryIndicator(animateIndicator)
            applyCategoryCutoutAvoidance()
        }
        binding.vodCategoryTabs.requestLayout()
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
        if (placement != null && placement.widthPx > 0) {
            val anchor = chips.getOrNull(placement.anchorIndex)
            if (anchor != null) {
                val params = LinearLayout.LayoutParams(placement.widthPx, 1)
                val spacer = Space(hostActivity).apply { layoutParams = params }
                parent.addView(spacer, parent.indexOfChild(anchor), params)
                categoryCutoutSpacer = spacer
                categoryCutoutSpacerAnchorIndex = placement.anchorIndex
                categoryCutoutSpacerWidthPx = placement.widthPx
            }
        }
        binding.vodCategoryTabs.doOnNextLayout { updateCategoryIndicator(false) }
    }

    private fun computeCategoryCutoutPlacement(
        parent: LinearLayout,
        chips: List<View>,
    ): VodCategoryCutoutGeometry.SpacerPlacement? {
        if (!inlineCategoryBarVisible || chips.isEmpty() ||
            parent.height <= 0 || chips.any { it.width <= 0 } || topCutoutSpans.isEmpty() ||
            (!binding.usesAppBarLayout && !headerCollapsed)
        ) {
            return null
        }
        val clearance = hostActivity.resources.getDimensionPixelSize(
            R.dimen.mobile_home_category_cutout_clearance,
        )
        val tabsLocation = IntArray(2)
        parent.getLocationInWindow(tabsLocation)
        val tabsOriginXInWindowPx = tabsLocation[0] + binding.vodCategoryScroll.scrollX
        val chipTopInWindowPx = tabsLocation[1]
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

    private fun activateCategory(index: Int, animateIndicator: Boolean = true) {
        cancelHistoryResolve()
        pageHolders[currentCategory.categoryId]?.let { previousHolder ->
            saveScrollState(previousHolder)
            previousHolder.focusRestorePending = false
        }

        currentIndex = index
        val category = currentCategory
        val holder = getOrCreateHolder(category)
        updatePosterLoadingForHolders(category.categoryId)
        updateCategoryTabs(animateIndicator)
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
                holder.focusRestorePending = false
                startPreservingReload(holder, deferFocusRestore = false)
            }
            VodCatalogActivationPolicy.Action.NO_OP_INACTIVE -> {
                // 分类激活入口本身即代表面板可见，保留分支以满足穷举。
            }
        }
    }

    private fun saveScrollState(holder: CategoryPageHolder) {
        holder.binding.vodWorkRecycler.layoutManager
            ?.onSaveInstanceState()
            ?.let { saved -> scrollStates[holder.category.categoryId] = saved }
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
                val phase = resolveScrollPhase(
                    holder.binding.vodWorkRecycler.takeIf { it.isAttachedToWindow }?.scrollState,
                    holder.posterScrollPhase,
                )
                holder.posterScrollPhase = phase
                holder.adapter.memoryOnlyPosterLoads = resolvePosterMemoryOnly(phase)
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
        holder.adapter.notifyItemRangeChanged(range.first, refreshedCount, VodWorkAdapter.PAYLOAD_REFRESH_POSTER)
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
        if (index < 0) {
            // 列表尚未提交时保持待恢复，提交完成后由 onWorksCommitted 再试。
            if (holder.adapter.currentList.isEmpty()) holder.focusRestorePending = true
            return
        }
        holder.binding.vodWorkRecycler.post {
            focusWorkAt(holder, index, allowScrollRetry = true)
        }
    }

    private fun focusWorkAt(holder: CategoryPageHolder, index: Int, allowScrollRetry: Boolean) {
        val recycler = holder.binding.vodWorkRecycler
        val target = recycler.findViewHolderForAdapterPosition(index)?.itemView
        if (target != null) {
            target.requestFocus()
            return
        }
        if (!allowScrollRetry || index !in 0 until holder.adapter.itemCount) return
        recycler.scrollToPosition(index)
        recycler.post { focusWorkAt(holder, index, allowScrollRetry = false) }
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
        holder.userScrolledSinceReload = false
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
                    runCatching {
                        VodHostWiring.snapshotStore(hostActivity)
                            .load(siteKey, categoryId)
                            ?.let { page ->
                                page.copy(
                                    works = VodHostWiring.catalogDoubanCacheOverlay(hostActivity)
                                        .overlay(categoryId, page.works),
                                )
                            }
                    }.getOrNull()
                }
                if (snapshotGeneration != holder.activeGeneration) return@launch
                var snapshotRendered = false
                if (snap != null) {
                    val applied = VodHostWiring.catalogCoordinator.applyPageResult(
                        siteKey, categoryId,
                        VodPageResult.Success(snap.page, snap.works, snap.hasMore),
                        snapshotGeneration,
                    )
                    if (!shouldRenderAppliedSnapshot(
                            applied = applied != null,
                            currentCatalogGeneration = VodHostWiring.catalogCoordinator
                                .currentCatalogGeneration(siteKey, categoryId),
                            snapshotGeneration = snapshotGeneration,
                            activeGeneration = holder.activeGeneration,
                        )
                    ) {
                        // 快照世代已过期：让更新的请求继续持有该页，不渲染也不启动网络。
                        return@launch
                    }
                    renderPage(categoryId)
                    if (!holder.userScrolledSinceReload) {
                        restoreScrollState(holder)
                        if (holder.focusRestorePending) {
                            holder.focusRestorePending = false
                            restoreFocusIfNeeded()
                        }
                    } else {
                        holder.focusRestorePending = false
                    }
                    snapshotRendered = true
                    holder.activeGeneration = VodCatalogGenerationPolicy.beginReload(generationOps, siteKey, categoryId)
                }
                runNetworkLoad(
                    holder = holder,
                    page = 1,
                    generation = holder.activeGeneration,
                    forceRefresh = false,
                    restoreScrollOnPageOne = !snapshotRendered,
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
        restoreScrollOnPageOne: Boolean = true,
    ) {
        val categoryId = holder.category.categoryId
        val (discovery, baseWorks, result) = withContext(Dispatchers.IO) {
            val loaded = VodHostWiring.discoveryProvider(hostActivity).discover(
                mediaType = categoryId,
                page = page,
                forceRefresh = forceRefresh,
                onBackgroundRefresh = { bgResult ->
                    if (bgResult is VodDiscoveryResult.Success && !bgResult.refreshFailed) {
                        hostActivity.lifecycleScope.launch {
                            val refreshedBase = withContext(Dispatchers.IO) {
                                mapBaseWorks(categoryId, bgResult)
                            }
                            val refreshed = withContext(Dispatchers.IO) {
                                toPageResult(categoryId, page, bgResult, refreshedBase)
                            }
                            if (generation != holder.activeGeneration) return@launch
                            VodHostWiring.catalogCoordinator.applyPageResult(
                                siteKey, categoryId, refreshed, generation,
                            )
                            renderPage(categoryId)
                        }
                    } else if (bgResult is VodDiscoveryResult.Success) {
                        hostActivity.lifecycleScope.launch {
                            if (generation != holder.activeGeneration) return@launch
                            showHint(holder, "刷新失败，显示上次内容")
                        }
                    }
                },
            )
            val base = mapBaseWorks(categoryId, loaded)
            Triple(loaded, base, toPageResult(categoryId, page, loaded, base))
        }
        if (generation != holder.activeGeneration) return
        val applied = VodHostWiring.catalogCoordinator.applyPageResult(siteKey, categoryId, result, generation)
        if (generation == VodHostWiring.catalogCoordinator.currentCatalogGeneration(siteKey, categoryId)) {
            renderPage(categoryId)
        }
        if (discovery is VodDiscoveryResult.Success && discovery.refreshFailed) {
            showHint(holder, "刷新失败，显示上次内容")
        }
        if (page == 1 && restoreScrollOnPageOne) restoreScrollState(holder)
        if (applied != null && page == 1 && result is VodPageResult.Success) {
            withContext(Dispatchers.IO) {
                runCatching {
                    VodHostWiring.snapshotStore(hostActivity)
                        .save(siteKey, categoryId, 1, baseWorks ?: result.works, result.hasMore)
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

    private fun mapBaseWorks(
        categoryId: String,
        result: VodDiscoveryResult<List<VodDiscoveryItem>>,
    ): List<VodWorkSummary>? = when (result) {
        is VodDiscoveryResult.Success -> result.data.map { item -> item.toWorkSummary(categoryId) }
        is VodDiscoveryResult.Failure -> null
    }

    private fun toPageResult(
        categoryId: String,
        page: Int,
        result: VodDiscoveryResult<List<VodDiscoveryItem>>,
        baseWorks: List<VodWorkSummary>? = null,
    ): VodPageResult = when (result) {
        is VodDiscoveryResult.Success -> {
            val works = baseWorks ?: result.data.map { item -> item.toWorkSummary(categoryId) }
            val overlaid = VodHostWiring.catalogDoubanCacheOverlay(hostActivity)
                .overlay(categoryId, works)
            VodPageResult.Success(
                page = page,
                works = overlaid,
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
            titleLogoUrl = metadata.titleLogoUrl,
            backdropUrl = metadata.backdropUrl,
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

    private fun renderPage(categoryId: String, allowAutoFill: Boolean = true) {
        val holder = pageHolders[categoryId] ?: return
        val snapshot = currentState(categoryId)
        if (!allowAutoFill && snapshot == null) {
            // 离屏预渲染没有内存快照时保持占位/空，不抢活跃页的 loading 态与网络请求。
            return
        }
        val state = snapshot ?: VodCatalogUiReducer.reduce(
            VodCatalogUiInput(
                snapshot = null,
                inFlightPages = if (
                    VodHostWiring.catalogCoordinator.hasInFlightPage(siteKey, categoryId, 1)
                ) setOf(1) else emptySet(),
            ),
        )
        if (VodCatalogRenderPolicy.shouldPreserveRenderedWorks(state.view, holder.adapter.itemCount)) {
            // 快照 TTL 过期后的恢复/刷新不得用空列表覆盖已展示列表，保持当前列表与滚动位置，
            // 待磁盘快照或网络结果返回后再原地 diff 回填。
            holder.pagination.updateFromUi(state.view, state.hasMore, state.retryPages)
            renderFooter(holder)
            showHint(holder, null)
            return
        }
        holder.lastViewState = state.view
        holder.pagination.updateFromUi(state.view, state.hasMore, state.retryPages)
        renderFooter(holder)
        if (allowAutoFill) {
            holder.adapter.submitList(state.works) { onWorksCommitted(holder, categoryId) }
        } else {
            holder.adapter.submitList(state.works)
        }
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
                if (holder.focusRestorePending) {
                    holder.focusRestorePending = false
                    restoreFocusIfNeeded()
                }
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
        cancelHistoryResolve()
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
        val phase = resolveScrollPhase(
            holder.binding.vodWorkRecycler.takeIf { it.isAttachedToWindow }?.scrollState,
            holder.posterScrollPhase,
        )
        holder.posterScrollPhase = phase
        holder.adapter.memoryOnlyPosterLoads = resolvePosterMemoryOnly(phase)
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

    private fun setupContinueWatching() {
        if (!enableContinueWatching || continueAdapter != null) return
        val continueRecycler = binding.vodContinueRecycler ?: return
        val continueAll = binding.vodContinueAll ?: return
        val repository = VodHostWiring.watchHistoryRepository(hostActivity)
        watchHistoryRepository = repository
        val adapter = VodContinueHeroAdapter(
            onClick = ::resumeFromHistory,
            onExpand = { position ->
                binding.vodContinueRecycler?.smoothScrollToPosition(position)
            },
            onLongClick = ::showContinueActions,
        )
        continueAdapter = adapter
        val carouselStrategy = HeroCarouselStrategy().apply {
            setSmallItemSizeMin(
                hostActivity.resources.getDimensionPixelSize(
                    R.dimen.vod_continue_hero_small_width_min,
                ).toFloat(),
            )
            setSmallItemSizeMax(
                hostActivity.resources.getDimensionPixelSize(
                    R.dimen.vod_continue_hero_small_width_max,
                ).toFloat(),
            )
        }
        continueRecycler.layoutManager = CarouselLayoutManager(
            carouselStrategy,
            CarouselLayoutManager.ALIGNMENT_START,
        )
        continueRecycler.adapter = adapter
        (continueRecycler.itemAnimator as? SimpleItemAnimator)
            ?.supportsChangeAnimations = false
        if (continueRecycler.onFlingListener == null) {
            CarouselSnapHelper().attachToRecyclerView(continueRecycler)
        }
        continueAll.setOnClickListener { openWatchHistoryPage() }
        setupContinueVerticalDragRelay(continueRecycler)
        setupAppBarHeaderSync()
        continueHistoryJob = hostActivity.lifecycleScope.launch {
            hostActivity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.state.collect { renderContinueWatching(it) }
            }
        }
    }

    /**
     * AppBarLayout 的默认 Behavior 会直接拦截其区域内的触摸并独立改变偏移，
     * 在全屏海报墙垫底的结构下会造成横幅与分类栏覆盖海报。彻底关闭该直接拖拽，
     * 所有纵向位移只允许经海报 RecyclerView 的嵌套滚动驱动。
     */
    private fun setupAppBarDragLock() {
        val appBar = binding.appBarLayout ?: return
        val params = appBar.layoutParams as? CoordinatorLayout.LayoutParams
        val behavior = (params?.behavior as? AppBarLayout.Behavior)
            ?: (appBar.behavior as? AppBarLayout.Behavior)
            ?: return
        if (params != null && params.behavior !== behavior) {
            params.behavior = behavior
        }
        behavior.setDragCallback(
            object : AppBarLayout.Behavior.DragCallback() {
                override fun canDrag(appBarLayout: AppBarLayout): Boolean =
                    VodCatalogScrollLockPolicy.APP_BAR_DIRECT_DRAG_ALLOWED
            },
        )
    }

    /**
     * 横滑条内横向拖动交给 RecyclerView 自己处理；竖向拖动则由这里转发给当前分类网格，
     * 避免父级 AppBarLayout / ViewPager2 抢手势，同时保证与折叠滚动联动。
     */
    private fun setupContinueVerticalDragRelay(recycler: RecyclerView) {
        if (recycler is ContinueWatchingRecyclerView) {
            recycler.onVerticalDragStart = ::beginContinueVerticalDrag
            recycler.onVerticalDrag = ::scrollCurrentPageBy
            recycler.onVerticalDragEnd = ::endContinueVerticalDrag
        }
    }

    private fun beginContinueVerticalDrag() {
        endContinueVerticalDrag()
        val recycler = currentPosterRecycler() ?: return
        continueRelayRecycler = recycler
        recycler.startNestedScroll(ViewCompat.SCROLL_AXIS_VERTICAL, ViewCompat.TYPE_TOUCH)
    }

    private fun endContinueVerticalDrag() {
        continueRelayRecycler?.stopNestedScroll(ViewCompat.TYPE_TOUCH)
        continueRelayRecycler = null
    }

    private fun currentPosterRecycler(): RecyclerView? =
        pageHolders[currentCategory.categoryId]?.binding?.vodWorkRecycler

    /** AppBar 展开（继续观看区重新滑出）时，网格自身未滚动，需要把展开量反馈给宿主顶栏。 */
    private fun setupAppBarHeaderSync() {
        val appBar = binding.appBarLayout ?: return
        appBar.addOnOffsetChangedListener(
            object : AppBarLayout.OnOffsetChangedListener {
                override fun onOffsetChanged(appBarLayout: AppBarLayout, verticalOffset: Int) {
                    if (binding.usesAppBarLayout) {
                        val collapsedPx = (-verticalOffset).coerceAtLeast(0)
                        if (collapsedPx != appBarCollapsePx) {
                            appBarCollapsePx = collapsedPx
                            updateRecyclerTopPaddings(compensateScrollIfAtTop = false)
                        }
                    }
                    val delta = verticalOffset - lastAppBarOffset
                    lastAppBarOffset = verticalOffset
                    if (delta <= 0 || !attached) return
                    val holder = pageHolders[currentCategory.categoryId] ?: return
                    val recycler = holder.binding.vodWorkRecycler
                    val canScroll = recycler.canScrollVertically(1) || recycler.canScrollVertically(-1)
                    onVerticalScroll?.invoke(-delta, canScroll, isHolderHeaderLocked(holder))
                }
            },
        )
    }

    private fun scrollCurrentPageBy(dy: Int) {
        if (dy == 0) return
        val recycler = currentPosterRecycler() ?: return
        if (continueRelayRecycler !== recycler) {
            beginContinueVerticalDrag()
            if (continueRelayRecycler !== recycler) {
                recycler.scrollBy(0, dy)
                return
            }
        }
        var remaining = dy
        if (VodCatalogScrollLockPolicy.preScrollAppBarFirst(dy)) {
            val consumed = IntArray(2)
            val offset = IntArray(2)
            recycler.dispatchNestedPreScroll(
                0,
                remaining,
                consumed,
                offset,
                ViewCompat.TYPE_TOUCH,
            )
            remaining -= consumed[1]
        }
        if (remaining != 0) {
            // scrollBy 内部在列表滚动后派发嵌套滚动，未消费的向下位移才展开 AppBar。
            recycler.scrollBy(0, remaining)
        }
    }

    private fun renderContinueWatching(state: VodWatchHistoryState) {
        watchHistoryRepository?.requestMetadataBackfill()
        val items = VodWatchHistoryPolicy.continueWatchingItems(state.entries)
        continueAdapter?.submitList(items)
        val visible = items.isNotEmpty()
        if (visible != continueHistoryVisible) {
            continueHistoryVisible = visible
            refreshContinueVisibility()
            updateRecyclerTopPaddings()
        }
    }

    private fun isContinueSectionShown(): Boolean =
        enableContinueWatching && inlineCategoryBarVisible && continueHistoryVisible

    private fun refreshContinueVisibility() {
        if (!enableContinueWatching) return
        val shown = isContinueSectionShown()
        binding.vodContinueContainer?.visibility = if (shown) View.VISIBLE else View.GONE
        updateTopScrimGeometry()
        if (!shown) {
            binding.appBarLayout?.setExpanded(true, false)
        }
    }

    private fun openWatchHistoryPage() {
        cancelHistoryResolve()
        hostActivity.startActivity(Intent(hostActivity, VodWatchHistoryActivity::class.java))
    }

    private fun resumeFromHistory(item: VodContinueWatchingItem) {
        val entry = VodWatchHistoryPolicy.displayEntry(item)
        if (historyResolvingKey == entry.workKey && historyResolveJob?.isActive == true) return
        cancelHistoryResolve()
        historyResolvingKey = entry.workKey
        Toast.makeText(hostActivity, R.string.vod_history_resolving, Toast.LENGTH_SHORT).show()
        historyResolveJob = hostActivity.lifecycleScope.launch {
            val currentJob = coroutineContext[Job]
            try {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { historyTargetResolver.resolve(entry) }.getOrNull()
                }
                if (!isActive || !attached || hostActivity.isFinishing || hostActivity.isDestroyed) {
                    return@launch
                }
                when (outcome) {
                    is VodHistoryResumeOutcome.Play -> {
                        if (outcome.switchedSource) {
                            Toast.makeText(
                                hostActivity,
                                R.string.vod_history_source_switched_generic,
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        val token = VodNavigationHolder.storePlayer(
                            work = outcome.work,
                            ordered = outcome.ordered,
                            selectedRef = outcome.selectedRef,
                            seasonNumber = outcome.seasonNumber,
                            clickAtMs = 0L,
                            titleLogoUrl = outcome.work.titleLogoUrl,
                            seasonAirYear = outcome.seasonAirYear,
                            verifiedAliases = outcome.verifiedAliases,
                            startPositionMs = outcome.startPositionMs,
                            seasonTitle = outcome.seasonTitle,
                        )
                        hostActivity.startActivity(VodPlayerActivity.createIntent(hostActivity, token))
                    }
                    is VodHistoryResumeOutcome.OpenDetail -> {
                        Toast.makeText(hostActivity, outcome.notice, Toast.LENGTH_SHORT).show()
                        hostActivity.startActivity(
                            VodDetailActivity.createIntent(hostActivity, outcome.work),
                        )
                    }
                    null -> {
                        Toast.makeText(
                            hostActivity,
                            R.string.vod_history_detail_fallback,
                            Toast.LENGTH_SHORT,
                        ).show()
                        openHistoryDetail(entry)
                    }
                }
            } finally {
                if (historyResolveJob === currentJob) {
                    historyResolveJob = null
                    historyResolvingKey = null
                }
            }
        }
    }

    private fun cancelHistoryResolve() {
        historyResolveJob?.cancel()
        historyResolveJob = null
        historyResolvingKey = null
    }

    private fun showContinueActions(item: VodContinueWatchingItem) {
        MobileAppDialogs.showSingleChoiceSheet(
            context = hostActivity,
            title = VodWatchHistoryPolicy.displayTitle(item.entry),
            items = listOf(
                hostActivity.getString(R.string.vod_history_action_detail),
                hostActivity.getString(R.string.vod_history_action_delete),
            ),
            selectedIndex = -1,
            onSelected = { index ->
                when (index) {
                    0 -> openHistoryDetail(item.entry)
                    1 -> deleteHistory(item.entry)
                }
            },
        )
    }

    private fun openHistoryDetail(entry: VodWatchHistoryEntry) {
        hostActivity.startActivity(
            VodDetailActivity.createIntent(hostActivity, entry.toDetailWorkSummary()),
        )
    }

    private fun deleteHistory(entry: VodWatchHistoryEntry) {
        val ok = watchHistoryRepository?.delete(entry.workKey) ?: false
        Toast.makeText(
            hostActivity,
            if (ok) R.string.vod_history_deleted else R.string.vod_history_delete_failed,
            Toast.LENGTH_SHORT,
        ).show()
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

/**
 * 快照应用后的渲染门禁：只有快照确实落入协调器、且目录世代与持有页世代均未被更新请求超越时，
 * 才允许先渲染快照并继续后续网络刷新，避免旧快照覆盖更新的网络结果。
 */
internal fun shouldRenderAppliedSnapshot(
    applied: Boolean,
    currentCatalogGeneration: Long,
    snapshotGeneration: Long,
    activeGeneration: Long,
): Boolean = applied &&
    currentCatalogGeneration == snapshotGeneration &&
    activeGeneration == snapshotGeneration

/**
 * 将 RecyclerView 的滚动状态映射为 L1 海报滚动阶段；滚动状态不可用（null）或未知时回退到
 * holder 记录的阶段。纯 Kotlin 实现，便于 JVM 单测直接校验恢复/激活策略。
 *
 * 常量值与 RecyclerView.SCROLL_STATE_{IDLE,DRAGGING,SETTLING} 的稳定取值保持一致。
 */
internal fun resolveScrollPhase(
    scrollState: Int?,
    fallbackPhase: VodCatalogScrollPhase,
): VodCatalogScrollPhase = when (scrollState) {
    0 -> VodCatalogScrollPhase.IDLE
    1 -> VodCatalogScrollPhase.DRAGGING
    2 -> VodCatalogScrollPhase.SETTLING
    else -> fallbackPhase
}

/** 按当前海报滚动阶段计算适配器是否只能命中内存缓存。 */
internal fun resolvePosterMemoryOnly(phase: VodCatalogScrollPhase): Boolean =
    !VodCatalogPosterLoadPolicy.allowsUncachedPosterLoad(phase)
