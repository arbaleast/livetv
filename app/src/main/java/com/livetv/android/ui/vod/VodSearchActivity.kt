package com.livetv.android.ui.vod

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R
import com.livetv.android.data.vod.VodDiscoveryResult
import com.livetv.android.data.vod.VodSearchHistoryStore
import com.livetv.android.databinding.ActivityVodSearchBinding
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodSearchBackAction
import com.livetv.android.domain.vod.ui.VodSearchBackPolicy
import com.livetv.android.domain.vod.ui.VodSearchEvent
import com.livetv.android.domain.vod.ui.VodSearchHistoryPolicy
import com.livetv.android.domain.vod.ui.VodSearchHistoryUiPolicy
import com.livetv.android.domain.vod.ui.VodSearchHistoryUiState
import com.livetv.android.domain.vod.ui.VodSearchHotDiscoveryPolicy
import com.livetv.android.domain.vod.ui.VodSearchHotItem
import com.livetv.android.domain.vod.ui.VodSearchHotTab
import com.livetv.android.domain.vod.ui.VodSearchInitialQueryPolicy
import com.livetv.android.domain.vod.ui.VodSearchLocalSuggestPolicy
import com.livetv.android.domain.vod.ui.VodSearchSuggestEntry
import com.livetv.android.domain.vod.ui.VodSearchSuggestItem
import com.livetv.android.domain.vod.ui.VodSearchTextEditPolicy
import com.livetv.android.domain.vod.ui.VodSearchUiReducer
import com.livetv.android.domain.vod.ui.VodSearchUiState
import com.livetv.android.domain.vod.ui.VodSearchViewState
import com.livetv.android.ui.mobile.MobileAppDialogs
import com.livetv.android.util.DeviceUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * L1.5 VOD 独立站内搜索页（Cinematic Broadcast 视觉规格）。
 *
 * - 复用 L1 响应式 3 列 / 宽屏 5 列 2:3 竖版圆角海报网格（[VodWorkAdapter]）；
 * - 历史记录独立持久化于 [VodSearchHistoryStore]，与直播偏好完全隔离；
 * - 搜索分页与世代隔离交由纯 Kotlin 归约器 [VodSearchUiReducer] 管理；
 * - 历史区的管理态 / 展开态 / 溢出态由 [VodSearchHistoryUiPolicy] 推导，
 *   四级返回决策由 [VodSearchBackPolicy] 决定。
 */
class VodSearchActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodSearchBinding
    private lateinit var historyStore: VodSearchHistoryStore
    private val posterLoader = VodPosterLoader()
    private val workAdapter: VodWorkAdapter by lazy {
        VodWorkAdapter(posterLoader) { work, _ -> openDetail(work) }.also {
            it.posterTargetWidthPx = resources.displayMetrics.widthPixels /
                if (resources.configuration.screenWidthDp >= 600) 5 else 3
        }
    }
    private val hotAdapter: VodSearchHotAdapter by lazy {
        VodSearchHotAdapter { item -> submitSearch(item.title) }
    }
    private val suggestAdapter: VodSearchSuggestAdapter by lazy {
        VodSearchSuggestAdapter { item -> submitSearch(item.title) }
    }

    private var state: VodSearchUiState = VodSearchUiReducer.initial()
    private var history: List<String> = emptyList()
    private var historyUi: VodSearchHistoryUiState = VodSearchHistoryUiPolicy.initial()
    private var activeGeneration: Long = 0L
    private var searchJob: Job? = null
    private var suppressTextWatcher: Boolean = false
    private var hotTab: VodSearchHotTab = VodSearchHotTab.ZH_HOT
    private var hotBatch: Int = 0
    private var hotLoading: Boolean = false
    private var hotGeneration: Long = 0L
    private var hotDiscoveryJob: Job? = null
    private val hotLoadedTabs = HashMap<VodSearchHotTab, List<VodSearchHotItem>>()
    private var suggestions: List<VodSearchSuggestItem> = emptyList()
    private var favoriteEntries: List<VodSearchSuggestEntry> = emptyList()
    private var watchHistoryEntries: List<VodSearchSuggestEntry> = emptyList()
    private var catalogEntries: List<VodSearchSuggestEntry> = emptyList()

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            handleBack()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVodSearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        historyStore = VodSearchHistoryStore(this)
        history = historyStore.load()
        historyUi = VodSearchHistoryUiPolicy.initial(history.isNotEmpty())

        applyImmersiveSystemBars()
        applyEdgeToEdgeInsets()
        setupRecycler()
        setupIdleLists()
        setupIdleScroll()
        setupControls()
        onBackPressedDispatcher.addCallback(this, backCallback)
        backCallback.isEnabled = true
        loadLocalSuggestionBankAsync()

        val initial = VodSearchInitialQueryPolicy.decide(
            restored = savedInstanceState != null,
            restoredQuery = savedInstanceState?.getString(STATE_QUERY),
            explicitQuery = intent.getStringExtra(EXTRA_INITIAL_QUERY),
            recentHistory = history,
        )
        if (initial.shouldSubmit) {
            setSearchInputSilently(initial.query)
            submitSearch(initial.query, recordHistory = initial.shouldRecordHistory)
        } else {
            render()
            binding.vodSearchInput.requestFocus()
            onEnteredIdleState()
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveSystemBars()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_QUERY, state.query)
    }

    private fun applyImmersiveSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }

    private fun applyEdgeToEdgeInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val baseRecyclerBottom = binding.vodSearchRecycler.paddingBottom
        val baseHistoryBottom = binding.vodSearchHistorySection.paddingBottom
        val topBreathingPx = resources.getDimensionPixelSize(R.dimen.mobile_home_top_header_breathing)
        ViewCompat.setOnApplyWindowInsetsListener(binding.vodSearchRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            binding.vodSearchContent.setPadding(bars.left, bars.top + topBreathingPx, bars.right, 0)
            binding.vodSearchRecycler.setPadding(
                binding.vodSearchRecycler.paddingLeft,
                binding.vodSearchRecycler.paddingTop,
                binding.vodSearchRecycler.paddingRight,
                baseRecyclerBottom + bars.bottom,
            )
            binding.vodSearchHistorySection.setPadding(
                binding.vodSearchHistorySection.paddingLeft,
                binding.vodSearchHistorySection.paddingTop,
                binding.vodSearchHistorySection.paddingRight,
                baseHistoryBottom + bars.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.vodSearchRoot)
    }

    private fun setupRecycler() {
        val spanCount = resolveSpanCount()
        binding.vodSearchRecycler.layoutManager = GridLayoutManager(this, spanCount)
        binding.vodSearchRecycler.adapter = workAdapter
        binding.vodSearchRecycler.addItemDecoration(
            VodGridSpacingDecoration(
                spanCount = spanCount,
                horizontalSpacingPx = dpToPx(GRID_H_SPACING_DP),
                verticalSpacingPx = dpToPx(GRID_V_SPACING_DP),
            ),
        )
        binding.vodSearchRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) hideKeyboard()
            }

            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && !recyclerView.canScrollVertically(1)) {
                    maybeLoadNextPage()
                }
            }
        })
    }

    /** 热门排行与本地联想列表均嵌在 IDLE 垂直滚动容器内，拖动时收起键盘。 */
    private fun setupIdleLists() {
        binding.vodSearchHotList.layoutManager = LinearLayoutManager(this)
        binding.vodSearchHotList.adapter = hotAdapter
        bindHideKeyboardOnDrag(binding.vodSearchHotList)
        binding.vodSearchSuggestList.layoutManager = LinearLayoutManager(this)
        binding.vodSearchSuggestList.adapter = suggestAdapter
        bindHideKeyboardOnDrag(binding.vodSearchSuggestList)
    }

    private fun bindHideKeyboardOnDrag(recycler: RecyclerView) {
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) hideKeyboard()
            }
        })
    }

    /** IDLE 发现 / 历史滚动区：开始垂直拖动时收起键盘。 */
    private fun setupIdleScroll() {
        binding.vodSearchIdleScroll.setOnScrollChangeListener(
            NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
                if (scrollY != oldScrollY) hideKeyboard()
            },
        )
    }

    private fun setupControls() {
        binding.vodSearchBack.setOnClickListener { finish() }
        binding.vodSearchClear.setOnClickListener { clearInputAndReset() }
        binding.vodSearchSubmit.setOnClickListener {
            submitSearch(binding.vodSearchInput.text?.toString().orEmpty())
        }
        binding.vodSearchHistoryManage.setOnClickListener { enterHistoryEditing() }
        binding.vodSearchHistoryDone.setOnClickListener { exitHistoryEditing() }
        binding.vodSearchHistoryClearAll.setOnClickListener { confirmClearHistory() }
        binding.vodSearchHistoryExpand.setOnClickListener { toggleHistoryExpanded() }
        hotTabView(VodSearchHotTab.ZH_HOT).setOnClickListener { selectHotTab(VodSearchHotTab.ZH_HOT) }
        hotTabView(VodSearchHotTab.TRENDING).setOnClickListener { selectHotTab(VodSearchHotTab.TRENDING) }
        hotTabView(VodSearchHotTab.MOVIE).setOnClickListener { selectHotTab(VodSearchHotTab.MOVIE) }
        hotTabView(VodSearchHotTab.ANIME).setOnClickListener { selectHotTab(VodSearchHotTab.ANIME) }
        binding.vodSearchHotChange.setOnClickListener { changeHotBatch() }
        setupHistoryFlow()
        setupDpadListEntry()

        binding.vodSearchRetry.setOnClickListener {
            if (state.query.isNotEmpty()) submitSearch(state.query)
        }
        binding.vodSearchTailRetryBtn.setOnClickListener {
            val page = state.retryPage ?: return@setOnClickListener
            fetchPage(state.query, page, state.generation)
        }
        binding.vodSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString().orEmpty()
                if (VodSearchTextEditPolicy.shouldResetToIdle(
                        suppressed = suppressTextWatcher,
                        view = state.view,
                        hasActiveSearch = searchJob?.isActive == true,
                    )
                ) {
                    resetSearchStateToIdle()
                    render()
                    onEnteredIdleState()
                    return
                }
                if (suppressTextWatcher) return
                refreshSuggestions(text)
                updateHeaderButtons()
                if (state.view == VodSearchViewState.IDLE) {
                    applyIdleContent()
                    applyHistoryUi()
                }
            }
        })
        binding.vodSearchInput.setOnEditorActionListener { _, actionId, event ->
            val enterPressed = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || enterPressed) {
                submitSearch(binding.vodSearchInput.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }
    }

    private fun setupHistoryFlow() {
        binding.vodSearchHistoryChips.apply {
            collapseLineCount = VodSearchHistoryUiPolicy.COLLAPSED_MAX_LINES
            horizontalSpacing = dpToPx(HISTORY_CHIP_GAP_DP)
            verticalSpacing = dpToPx(HISTORY_CHIP_GAP_DP)
            onOverflowChanged = { hasOverflow ->
                if (hasOverflow != historyUi.hasOverflow) {
                    historyUi = VodSearchHistoryUiPolicy.onOverflowChanged(historyUi, hasOverflow)
                    applyHistoryUi()
                }
            }
        }
    }

    /** 输入框、顶栏按钮与热门触发控件按向下键时，直接进入对应列表首项。 */
    private fun setupDpadListEntry() {
        bindDpadDownToList(binding.vodSearchInput, binding.vodSearchSuggestList)
        bindDpadDownToList(binding.vodSearchClear, binding.vodSearchSuggestList)
        bindDpadDownToList(binding.vodSearchSubmit, binding.vodSearchSuggestList)
        hotTabPairs().forEach { (_, view) ->
            bindDpadDownToList(view, binding.vodSearchHotList)
        }
        bindDpadDownToList(binding.vodSearchHotChange, binding.vodSearchHotList)
    }

    private fun bindDpadDownToList(view: View, recyclerView: RecyclerView) {
        view.setOnKeyListener { _, keyCode, event ->
            if (keyCode != KeyEvent.KEYCODE_DPAD_DOWN || event?.action != KeyEvent.ACTION_DOWN) {
                return@setOnKeyListener false
            }
            focusFirstListItem(recyclerView)
        }
    }

    /** 列表外框不可聚焦时，绕过 nextFocusDownId 直接请求首项焦点；不可见或为空返回 false。 */
    private fun focusFirstListItem(recyclerView: RecyclerView): Boolean {
        if (recyclerView.visibility != View.VISIBLE || !recyclerView.isShown) return false
        val child = recyclerView.layoutManager?.findViewByPosition(0)
            ?: recyclerView.getChildAt(0)
            ?: return false
        if (child.visibility != View.VISIBLE || !child.isShown || !child.isFocusable) return false
        return child.requestFocus()
    }

    private fun clearInputAndReset() {
        if (state.view != VodSearchViewState.IDLE || searchJob?.isActive == true) {
            resetSearchStateToIdle()
        }
        binding.vodSearchInput.setText("")
        render()
        onEnteredIdleState()
        binding.vodSearchInput.requestFocus()
        showKeyboard()
    }

    private fun handleBack() {
        val inputText = binding.vodSearchInput.text?.toString().orEmpty()
        when (VodSearchBackPolicy.decide(historyUi.editing, state.view, inputText)) {
            VodSearchBackAction.EXIT_HISTORY_EDIT -> exitHistoryEditing()
            VodSearchBackAction.RESET_RESULTS_TO_IDLE -> resetResultsToIdle()
            VodSearchBackAction.CLEAR_IDLE_INPUT -> {
                binding.vodSearchInput.setText("")
                binding.vodSearchInput.requestFocus()
            }
            VodSearchBackAction.FINISH_ACTIVITY -> {
                backCallback.isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    /** L2：取消在途搜索、递增世代、清空输入并重置回 IDLE 历史区。 */
    private fun resetResultsToIdle() {
        resetSearchStateToIdle()
        binding.vodSearchInput.setText("")
        render()
        onEnteredIdleState()
        binding.vodSearchInput.requestFocus()
        hideKeyboard()
    }

    /** 取消在途搜索、推进世代并把搜索归约器与历史 UI 收敛回 IDLE；不改输入框文本。 */
    private fun resetSearchStateToIdle() {
        searchJob?.cancel()
        searchJob = null
        activeGeneration++
        state = VodSearchUiReducer.reduce(state, VodSearchEvent.Clear)
            .copy(generation = activeGeneration)
        historyUi = VodSearchHistoryUiPolicy.onSearchSubmitted(historyUi)
    }

    /** 进入 IDLE 后统一按需补拉当前热门 Tab，避免回退路径各自散落恢复逻辑。 */
    private fun onEnteredIdleState() {
        if (state.view != VodSearchViewState.IDLE) return
        ensureHotTabLoaded()
    }

    private fun submitSearch(rawQuery: String, recordHistory: Boolean = true) {
        val normalized = VodSearchHistoryPolicy.normalize(rawQuery)
        if (normalized.isEmpty()) return
        hideKeyboard()
        cancelHotDiscovery()
        if (binding.vodSearchInput.text?.toString() != normalized) {
            setSearchInputSilently(normalized)
        }
        if (recordHistory) {
            history = historyStore.record(normalized)
        }
        historyUi = VodSearchHistoryUiPolicy.onSearchSubmitted(historyUi)
        activeGeneration++
        state = VodSearchUiReducer.reduce(state, VodSearchEvent.Submit(normalized, activeGeneration))
        render()
        if (DeviceUtils.isTvDevice(this)) binding.vodSearchInput.requestFocus()
        fetchPage(normalized, page = 1, generation = activeGeneration)
    }

    /** 静默写入输入框并把光标放到末尾，不触发 TextWatcher 的联想刷新或状态重置。 */
    private fun setSearchInputSilently(value: String) {
        suppressTextWatcher = true
        try {
            binding.vodSearchInput.setText(value)
            binding.vodSearchInput.setSelection(value.length)
        } finally {
            suppressTextWatcher = false
        }
    }

    private fun maybeLoadNextPage() {
        val nextPage = VodSearchUiReducer.nextPageToLoad(state) ?: return
        state = VodSearchUiReducer.reduce(state, VodSearchEvent.LoadNextStarted(state.generation, nextPage))
        fetchPage(state.query, nextPage, state.generation)
    }

    private fun fetchPage(query: String, page: Int, generation: Long) {
        searchJob?.cancel()
        searchJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { collectCrossSitePage(query, page) }
            if (generation != activeGeneration) return@launch
            state = VodSearchUiReducer.reduce(state, VodSearchEvent.PageLoaded(generation, result))
            render()
        }
    }

    /** 由统一元数据发现层执行搜索，不在 L1.5 界面层直连或探测底层播放站。 */
    private fun collectCrossSitePage(query: String, page: Int): VodSearchPageResult =
        when (val result = VodHostWiring.discoveryProvider(this).search(query, page)) {
            is VodDiscoveryResult.Success -> {
                val works = result.data.map { item ->
                    val year = item.metadata.releaseDate?.take(4)?.toIntOrNull()
                    val id = item.tmdbId?.takeIf { it.isNotBlank() } ?: item.canonicalId
                    VodWorkSummary(
                        siteKey = "tmdb",
                        workId = id,
                        categoryId = item.mediaType.ifBlank { "movie" },
                        title = item.metadata.titleZh.ifBlank { item.metadata.originalTitle.orEmpty() },
                        posterUrl = item.metadata.posterUrl.orEmpty(),
                        detailPageUrl = "",
                        subtitle = year?.toString().orEmpty(),
                        year = year,
                        area = item.metadata.region,
                        tmdbRating = item.metadata.tmdbRating,
                        doubanRating = item.metadata.doubanRating,
                        titleLogoUrl = item.metadata.titleLogoUrl,
                        backdropUrl = item.metadata.backdropUrl,
                    )
                }
                VodSearchPageResult.Success(
                    page = page,
                    works = works,
                    hasMore = works.isNotEmpty(),
                    totalCount = works.size,
                )
            }

            is VodDiscoveryResult.Failure -> VodSearchPageResult.PageError(
                page = page,
                error = when (result.error) {
                    VodSiteError.NetworkUnavailable -> VodLoadError.NETWORK
                    is VodSiteError.Timeout -> VodLoadError.TIMEOUT
                    is VodSiteError.ContractMismatch -> VodLoadError.PARSE
                    else -> VodLoadError.UPSTREAM
                },
            )
        }

    /** 进入页面时一次性在 IO 读入收藏 / 观看历史与本地目录快照，供输入联想纯内存过滤。 */
    private fun loadLocalSuggestionBankAsync() {
        lifecycleScope.launch {
            val bank = withContext(Dispatchers.IO) { loadLocalSuggestionBank() }
            favoriteEntries = bank.favorites
            watchHistoryEntries = bank.watchHistory
            catalogEntries = bank.catalog
            if (state.view == VodSearchViewState.IDLE) {
                refreshSuggestions(binding.vodSearchInput.text?.toString().orEmpty())
                applyIdleContent()
                applyHistoryUi()
            }
        }
    }

    private fun loadLocalSuggestionBank(): SuggestionBank {
        val snapshotStore = VodHostWiring.snapshotStore(this)
        val catalog = ArrayList<VodSearchSuggestEntry>()
        val entryByWorkId = HashMap<String, VodSearchSuggestEntry>()
        for (category in listOf("movie", "tv", "anime")) {
            val page = runCatching { snapshotStore.load("tmdb", category) }.getOrNull()
                ?: continue
            for (work in page.works) {
                val title = work.title.trim()
                if (title.isEmpty()) continue
                val entry = VodSearchSuggestEntry(title = title, mediaType = category)
                catalog += entry
                if (work.workId.isNotBlank() && !entryByWorkId.containsKey(work.workId)) {
                    entryByWorkId[work.workId] = entry
                }
            }
        }
        val library = VodHostWiring.localLibraryStore(this)
        val favorites = library.loadFavorites().mapNotNull { entryByWorkId[it.workId] }
        val watchHistory = library.loadWatchHistory().mapNotNull { entryByWorkId[it.workId] }
        return SuggestionBank(favorites, watchHistory, catalog)
    }

    private data class SuggestionBank(
        val favorites: List<VodSearchSuggestEntry>,
        val watchHistory: List<VodSearchSuggestEntry>,
        val catalog: List<VodSearchSuggestEntry>,
    )

    private fun ensureHotTabLoaded() {
        if (state.view != VodSearchViewState.IDLE) return
        if (hotLoadedTabs.containsKey(hotTab)) {
            hotLoading = false
            applyIdleContent()
            applyHistoryUi()
            return
        }
        if (hotDiscoveryJob?.isActive == true) return
        startHotLoad(hotTab)
    }

    private fun startHotLoad(tab: VodSearchHotTab) {
        hotDiscoveryJob?.cancel()
        val generation = ++hotGeneration
        hotLoading = true
        applyIdleContent()
        applyHistoryUi()
        hotDiscoveryJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { loadHotTab(tab) }
            if (generation != hotGeneration || tab != hotTab ||
                state.view != VodSearchViewState.IDLE
            ) {
                return@launch
            }
            hotLoading = false
            hotLoadedTabs[tab] = result
            hotBatch = 0
            applyIdleContent()
            applyHistoryUi()
        }
    }

    private fun loadHotTab(tab: VodSearchHotTab): List<VodSearchHotItem> {
        val provider = VodHostWiring.discoveryProvider(this)
        if (provider.isConfigured()) {
            val result = when (tab) {
                VodSearchHotTab.ZH_HOT -> provider.discoverZhHotTv()
                VodSearchHotTab.TRENDING -> provider.discoverTrending()
                VodSearchHotTab.MOVIE -> provider.discover("movie", page = 1)
                VodSearchHotTab.ANIME -> provider.discover("anime", page = 1)
            }
            val items = when (result) {
                is VodDiscoveryResult.Success -> VodSearchHotDiscoveryPolicy.fromDiscovery(
                    tab,
                    result.data.map { item ->
                        VodSearchHotItem(
                            title = item.metadata.titleZh.ifBlank {
                                item.metadata.originalTitle.orEmpty()
                            },
                            year = item.metadata.releaseDate?.take(4)?.toIntOrNull(),
                            mediaType = when (tab) {
                                VodSearchHotTab.ANIME -> "anime"
                                VodSearchHotTab.ZH_HOT -> "tv"
                                else -> item.mediaType
                            },
                        )
                    },
                )
                is VodDiscoveryResult.Failure -> emptyList()
            }
            if (items.isNotEmpty()) return items
        }
        return loadHotSnapshots(tab)
    }

    private fun loadHotSnapshots(tab: VodSearchHotTab): List<VodSearchHotItem> {
        val snapshotStore = VodHostWiring.snapshotStore(this)
        val snapshots = LinkedHashMap<String, List<VodSearchHotItem>>()
        tab.snapshotCategories.forEach { category ->
            val page = runCatching { snapshotStore.load("tmdb", category) }.getOrNull()
            snapshots[category] = page?.works.orEmpty().map { work ->
                VodSearchHotItem(
                    title = work.title,
                    year = work.year,
                    mediaType = if (category == "anime") "anime" else work.categoryId.ifBlank { category },
                )
            }
        }
        return VodSearchHotDiscoveryPolicy.fromSnapshots(tab, snapshots)
    }

    private fun selectHotTab(tab: VodSearchHotTab) {
        if (hotTab == tab) return
        hotTab = tab
        hotBatch = 0
        hotDiscoveryJob?.cancel()
        hotDiscoveryJob = null
        hotGeneration++
        hotLoading = false
        if (hotLoadedTabs.containsKey(tab)) {
            applyIdleContent()
            applyHistoryUi()
        } else {
            startHotLoad(tab)
        }
        if (DeviceUtils.isTvDevice(this)) hotTabView(tab).requestFocus()
    }

    private fun changeHotBatch() {
        val items = currentHotItems()
        if (!VodSearchHotDiscoveryPolicy.showsChange(items.size)) return
        hotBatch = VodSearchHotDiscoveryPolicy.nextBatch(hotBatch, items.size)
        applyHotUi()
        applyHistoryUi()
        if (DeviceUtils.isTvDevice(this)) binding.vodSearchHotChange.requestFocus()
    }

    private fun cancelHotDiscovery() {
        hotGeneration++
        hotDiscoveryJob?.cancel()
        hotDiscoveryJob = null
        hotLoading = false
    }

    private fun isDescendant(view: View?, parent: View): Boolean {
        var current = view
        while (current != null) {
            if (current === parent) return true
            current = current.parent as? View
        }
        return false
    }

    /** 热门区隐藏时回收焦点，避免 TV 端焦点悬空。 */
    private fun recoverHiddenHotFocus() {
        if (state.view != VodSearchViewState.IDLE) {
            if (DeviceUtils.isTvDevice(this)) binding.vodSearchInput.requestFocus()
            return
        }
        val target: View = when {
            binding.vodSearchHistorySection.visibility == View.VISIBLE && historyUi.editing ->
                binding.vodSearchHistoryDone
            binding.vodSearchHistorySection.visibility == View.VISIBLE ->
                binding.vodSearchHistoryManage
            else -> binding.vodSearchInput
        }
        target.requestFocus()
    }

    private fun render() {
        historyUi = VodSearchHistoryUiPolicy.onHistoryChanged(historyUi, history.isNotEmpty())
        val idle = state.view == VodSearchViewState.IDLE
        if (idle && history.isNotEmpty()) renderHistoryChips()
        refreshSuggestions(binding.vodSearchInput.text?.toString().orEmpty())
        applyIdleContent()

        workAdapter.submitList(state.works)
        val showCount = (state.view == VodSearchViewState.RESULTS || state.view == VodSearchViewState.PARTIAL_RETRY) &&
            state.totalCount != null
        binding.vodSearchCount.visibility = if (showCount) View.VISIBLE else View.GONE
        if (showCount) {
            binding.vodSearchCount.text = "找到 ${state.totalCount} 部影视"
        }

        binding.vodSearchLoading.visibility =
            if (state.view == VodSearchViewState.FIRST_LOADING) View.VISIBLE else View.GONE
        binding.vodSearchTailRetryBar.visibility =
            if (state.view == VodSearchViewState.PARTIAL_RETRY) View.VISIBLE else View.GONE

        when (state.view) {
            VodSearchViewState.EMPTY -> showCenterHint("未找到“${state.query}”相关影视", showRetry = false)
            VodSearchViewState.FIRST_PAGE_ERROR -> showCenterHint(errorText(state.loadError), showRetry = true)
            VodSearchViewState.IDLE -> Unit
            else -> binding.vodSearchHintContainer.visibility = View.GONE
        }

        updateHeaderButtons()
        applyHistoryUi()
    }

    /** IDLE 内容区：历史、本地联想、热门发现三者按可见性分派，结果区在无内容时承载提示。 */
    private fun applyIdleContent() {
        val idle = state.view == VodSearchViewState.IDLE
        val suggestVisible = idle && suggestions.isNotEmpty()
        val historyVisible = idle && !suggestVisible && history.isNotEmpty()
        val hotItems = currentHotItems()
        val hotVisible = idle && !suggestVisible && !historyUi.editing &&
            (hotLoading || hotItems.isNotEmpty())
        val hasIdleContent = historyVisible || suggestVisible || hotVisible

        val hotHadFocus = binding.vodSearchHotSection.visibility == View.VISIBLE &&
            isDescendant(binding.root.findFocus(), binding.vodSearchHotSection)
        val historyHadFocus = binding.vodSearchHistorySection.visibility == View.VISIBLE &&
            isDescendant(binding.root.findFocus(), binding.vodSearchHistorySection)
        binding.vodSearchIdleScroll.visibility = if (idle && hasIdleContent) View.VISIBLE else View.GONE
        binding.vodSearchResultsPane.visibility = if (!idle || !hasIdleContent) View.VISIBLE else View.GONE
        binding.vodSearchHistorySection.visibility = if (historyVisible) View.VISIBLE else View.GONE
        binding.vodSearchSuggestSection.visibility = if (suggestVisible) View.VISIBLE else View.GONE
        binding.vodSearchHotSection.visibility = if (hotVisible) View.VISIBLE else View.GONE

        if (idle) {
            applyHotUi()
            if (hasIdleContent) {
                binding.vodSearchHintContainer.visibility = View.GONE
            } else {
                showCenterHint("输入片名关键词开始搜索", showRetry = false)
            }
        }
        if ((hotHadFocus && !hotVisible) || (historyHadFocus && !historyVisible)) {
            binding.root.post {
                if (!isFinishing && !isDestroyed &&
                    (binding.vodSearchHotSection.visibility != View.VISIBLE ||
                        binding.vodSearchHistorySection.visibility != View.VISIBLE)
                ) {
                    recoverHiddenHotFocus()
                }
            }
        }
    }

    /** 热门 Tab 内容、批次切片与换一换显隐。 */
    private fun applyHotUi() {
        val items = currentHotItems()
        val loading = hotLoading
        binding.vodSearchHotStatus.visibility = if (loading) View.VISIBLE else View.GONE
        val showChange = !loading && VodSearchHotDiscoveryPolicy.showsChange(items.size)
        binding.vodSearchHotChange.visibility = if (showChange) View.VISIBLE else View.GONE
        val entries = if (loading) emptyList() else VodSearchHotDiscoveryPolicy.batch(items, hotBatch)
        binding.vodSearchHotList.visibility =
            if (!loading && entries.isNotEmpty()) View.VISIBLE else View.GONE
        val upTarget = if (showChange) R.id.vodSearchHotChange else hotTabViewId(hotTab)
        hotAdapter.submit(entries, upTarget)
        binding.vodSearchHotChange.nextFocusDownId = View.NO_ID
        updateHotTabStyles()
    }

    private fun refreshSuggestions(text: String) {
        val next = if (VodSearchLocalSuggestPolicy.shouldSuggest(state.view, historyUi.editing, text)) {
            VodSearchLocalSuggestPolicy.suggest(
                query = text,
                history = history,
                favorites = favoriteEntries,
                watchHistory = watchHistoryEntries,
                catalog = catalogEntries,
            )
        } else {
            emptyList()
        }
        suggestions = next
        suggestAdapter.submit(next)
    }

    private fun updateHotTabStyles() {
        hotTabPairs().forEach { (tab, view) ->
            val selected = tab == hotTab
            view.isSelected = selected
            view.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.cb_on_dark_text else R.color.cb_drawer_text_secondary,
                ),
            )
            view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            view.setBackgroundResource(
                if (selected) R.drawable.bg_vod_history_chip else R.drawable.bg_vod_search_action,
            )
        }
    }

    private fun hotTabPairs(): List<Pair<VodSearchHotTab, TextView>> = listOf(
        VodSearchHotTab.ZH_HOT to binding.vodSearchHotTabZh,
        VodSearchHotTab.TRENDING to binding.vodSearchHotTabTrending,
        VodSearchHotTab.MOVIE to binding.vodSearchHotTabMovie,
        VodSearchHotTab.ANIME to binding.vodSearchHotTabAnime,
    )

    private fun hotTabView(tab: VodSearchHotTab): TextView = when (tab) {
        VodSearchHotTab.ZH_HOT -> binding.vodSearchHotTabZh
        VodSearchHotTab.TRENDING -> binding.vodSearchHotTabTrending
        VodSearchHotTab.MOVIE -> binding.vodSearchHotTabMovie
        VodSearchHotTab.ANIME -> binding.vodSearchHotTabAnime
    }

    private fun hotTabViewId(tab: VodSearchHotTab): Int = when (tab) {
        VodSearchHotTab.ZH_HOT -> R.id.vodSearchHotTabZh
        VodSearchHotTab.TRENDING -> R.id.vodSearchHotTabTrending
        VodSearchHotTab.MOVIE -> R.id.vodSearchHotTabMovie
        VodSearchHotTab.ANIME -> R.id.vodSearchHotTabAnime
    }

    private fun currentHotItems(): List<VodSearchHotItem> = hotLoadedTabs[hotTab].orEmpty()

    /** 历史区头部操作、流式行数、热门 / 联想焦点链与 D-Pad 下行落点的统一刷新。 */
    private fun applyHistoryUi() {
        binding.vodSearchHistoryManage.visibility =
            if (VodSearchHistoryUiPolicy.showsManageAction(historyUi)) View.VISIBLE else View.GONE
        binding.vodSearchHistoryClearAll.visibility =
            if (VodSearchHistoryUiPolicy.showsClearAction(historyUi)) View.VISIBLE else View.GONE
        binding.vodSearchHistoryDone.visibility =
            if (VodSearchHistoryUiPolicy.showsDoneAction(historyUi)) View.VISIBLE else View.GONE

        val flow = binding.vodSearchHistoryChips
        flow.maxLines = VodSearchHistoryUiPolicy.maxLines(historyUi)

        val expand = binding.vodSearchHistoryExpand
        val showExpand = VodSearchHistoryUiPolicy.showsExpandToggle(historyUi)
        expand.visibility = if (showExpand) View.VISIBLE else View.GONE
        if (showExpand) expand.text = VodSearchHistoryUiPolicy.expandToggleLabel(historyUi)

        val historyVisible = binding.vodSearchHistorySection.visibility == View.VISIBLE
        val suggestVisible = binding.vodSearchSuggestSection.visibility == View.VISIBLE
        val hotVisible = binding.vodSearchHotSection.visibility == View.VISIBLE
        val hotTabId = hotTabViewId(hotTab)
        val belowHistoryTarget = when {
            hotVisible -> hotTabId
            else -> R.id.vodSearchInput
        }
        val topDownTarget = when {
            state.view == VodSearchViewState.FIRST_PAGE_ERROR -> R.id.vodSearchRetry
            state.view == VodSearchViewState.PARTIAL_RETRY -> R.id.vodSearchTailRetryBtn
            state.view != VodSearchViewState.IDLE -> R.id.vodSearchRecycler
            suggestVisible -> View.NO_ID
            historyVisible -> if (historyUi.editing) R.id.vodSearchHistoryDone else R.id.vodSearchHistoryManage
            hotVisible -> hotTabId
            else -> R.id.vodSearchInput
        }
        listOf(
            binding.vodSearchBack,
            binding.vodSearchInput,
            binding.vodSearchClear,
            binding.vodSearchSubmit,
        ).forEach { it.nextFocusDownId = topDownTarget }

        val flowUpTarget = if (historyUi.editing) R.id.vodSearchHistoryDone else R.id.vodSearchHistoryManage
        for (i in 0 until flow.childCount) {
            flow.getChildAt(i).apply {
                nextFocusUpId = flowUpTarget
                nextFocusDownId = belowHistoryTarget
            }
        }
        binding.vodSearchHistoryManage.nextFocusDownId = belowHistoryTarget
        binding.vodSearchHistoryClearAll.nextFocusDownId = belowHistoryTarget
        binding.vodSearchHistoryDone.nextFocusDownId = belowHistoryTarget
        expand.nextFocusDownId = belowHistoryTarget
        binding.vodSearchHistoryClearAll.nextFocusRightId = R.id.vodSearchHistoryDone
        binding.vodSearchHistoryDone.nextFocusLeftId = R.id.vodSearchHistoryClearAll

        val hotUpTarget = when {
            !historyVisible -> R.id.vodSearchInput
            expand.visibility == View.VISIBLE -> R.id.vodSearchHistoryExpand
            historyUi.editing -> R.id.vodSearchHistoryDone
            else -> R.id.vodSearchHistoryManage
        }
        val showChange = binding.vodSearchHotChange.visibility == View.VISIBLE
        hotTabPairs().forEach { (tab, view) ->
            view.nextFocusUpId = hotUpTarget
            view.nextFocusDownId =
                if (showChange) R.id.vodSearchHotChange else View.NO_ID
            if (tab == hotTab) binding.vodSearchHotChange.nextFocusUpId = hotTabId
        }
    }

    /** 顶栏输入闭环：非空才显示胶囊内清除与胶囊外搜索，并维护横向焦点链。 */
    private fun updateHeaderButtons() {
        val hasInput = binding.vodSearchInput.text?.isNotBlank() == true
        binding.vodSearchClear.visibility = if (hasInput) View.VISIBLE else View.GONE
        binding.vodSearchSubmit.visibility = if (hasInput) View.VISIBLE else View.GONE
        binding.vodSearchBack.nextFocusRightId = R.id.vodSearchInput
        binding.vodSearchInput.nextFocusLeftId = R.id.vodSearchBack
        if (hasInput) {
            binding.vodSearchInput.nextFocusRightId = R.id.vodSearchClear
            binding.vodSearchClear.nextFocusLeftId = R.id.vodSearchInput
            binding.vodSearchClear.nextFocusRightId = R.id.vodSearchSubmit
            binding.vodSearchSubmit.nextFocusLeftId = R.id.vodSearchClear
        } else {
            binding.vodSearchInput.nextFocusRightId = View.NO_ID
            binding.vodSearchClear.nextFocusLeftId = View.NO_ID
            binding.vodSearchClear.nextFocusRightId = View.NO_ID
            binding.vodSearchSubmit.nextFocusLeftId = View.NO_ID
        }
    }

    private fun renderHistoryChips() {
        val container = binding.vodSearchHistoryChips
        container.removeAllViews()
        val padH = dpToPx(HISTORY_CHIP_PAD_H_DP)
        val padV = dpToPx(HISTORY_CHIP_PAD_V_DP)
        val textSizePx = resources.getDimension(R.dimen.stage_text_body)
        val textColor = ContextCompat.getColor(this, R.color.cb_on_dark_text)
        val closeColor = ContextCompat.getColor(this, R.color.cb_drawer_text_tertiary)
        val editing = historyUi.editing
        val upTarget = if (editing) R.id.vodSearchHistoryDone else R.id.vodSearchHistoryManage

        history.forEach { keyword ->
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_vod_history_chip)
                setPadding(padH, padV, if (editing) dpToPx(4) else padH, padV)
                minimumHeight = dpToPx(HISTORY_CHIP_MIN_HEIGHT_DP)
                isClickable = true
                isFocusable = true
                nextFocusUpId = upTarget
                setOnClickListener {
                    if (historyUi.editing) removeHistory(keyword) else submitSearch(keyword)
                }
            }
            val label = TextView(this).apply {
                text = keyword
                setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
                setTextColor(textColor)
                maxLines = 1
                maxEms = HISTORY_CHIP_MAX_EMS
                ellipsize = TextUtils.TruncateAt.END
            }
            chip.addView(label)
            if (editing) {
                val removeBtn = TextView(this).apply {
                    text = "×"
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
                    setTextColor(closeColor)
                    gravity = Gravity.CENTER
                    minWidth = dpToPx(HISTORY_REMOVE_MIN_WIDTH_DP)
                    minHeight = dpToPx(HISTORY_REMOVE_MIN_WIDTH_DP)
                    setPadding(dpToPx(6), 0, dpToPx(2), 0)
                    setBackgroundResource(R.drawable.bg_vod_search_action)
                    isClickable = true
                    isFocusable = true
                    contentDescription = "删除历史 $keyword"
                    nextFocusUpId = upTarget
                    setOnClickListener { removeHistory(keyword) }
                }
                chip.addView(removeBtn)
            }
            container.addView(chip)
        }
    }

    private fun enterHistoryEditing() {
        if (!historyUi.hasHistory) return
        val next = VodSearchHistoryUiPolicy.enterEdit(historyUi)
        if (next == historyUi) return
        historyUi = next
        render()
        if (DeviceUtils.isTvDevice(this)) {
            afterFlowLayout {
                (binding.vodSearchHistoryChips.getChildAt(0) ?: binding.vodSearchInput).requestFocus()
            }
        }
    }

    private fun exitHistoryEditing() {
        if (!historyUi.editing) return
        historyUi = VodSearchHistoryUiPolicy.exitEdit(historyUi)
        render()
        val target = binding.vodSearchHistoryManage.takeIf { it.visibility == View.VISIBLE }
            ?: binding.vodSearchInput
        target.requestFocus()
    }

    private fun removeHistory(keyword: String) {
        val removedIndex = history.indexOf(keyword)
        history = historyStore.remove(keyword)
        historyUi = VodSearchHistoryUiPolicy.onHistoryChanged(historyUi, history.isNotEmpty())
        render()
        if (!historyUi.editing) {
            binding.vodSearchInput.requestFocus()
            return
        }
        afterFlowLayout {
            val flow = binding.vodSearchHistoryChips
            val visible = flow.visibleChildCount()
            val target: View? = when {
                visible <= 0 -> null
                removedIndex >= visible && binding.vodSearchHistoryExpand.visibility == View.VISIBLE ->
                    binding.vodSearchHistoryExpand
                else -> flow.getChildAt(removedIndex.coerceIn(0, visible - 1))
            }
            (target ?: binding.vodSearchInput).requestFocus()
        }
    }

    private fun toggleHistoryExpanded() {
        val next = VodSearchHistoryUiPolicy.toggleExpanded(historyUi)
        if (next == historyUi) return
        historyUi = next
        applyHistoryUi()
        if (!historyUi.expanded) {
            afterFlowLayout { recoverHiddenHistoryFocus() }
        }
    }

    /** 收起后若焦点落在被折叠隐藏的胶囊上，主动移出防止 Focus Trap。 */
    private fun recoverHiddenHistoryFocus() {
        val flow = binding.vodSearchHistoryChips
        val focused = binding.root.findFocus() ?: return
        var directChild: View? = null
        var current: View? = focused
        while (current != null && current !== flow) {
            val parent = current.parent
            if (parent === flow) {
                directChild = current
                break
            }
            current = parent as? View
        }
        val child = directChild ?: return
        val index = flow.indexOfChild(child)
        if (index < 0 || index < flow.visibleChildCount()) return
        val target: View = binding.vodSearchHistoryExpand
            .takeIf { it.visibility == View.VISIBLE }
            ?: flow.getChildAt(0)
            ?: binding.vodSearchInput
        target.requestFocus()
    }

    private fun afterFlowLayout(action: () -> Unit) {
        val flow = binding.vodSearchHistoryChips
        flow.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int,
            ) {
                v.removeOnLayoutChangeListener(this)
                action()
            }
        })
        flow.requestLayout()
    }

    private fun confirmClearHistory() {
        if (history.isEmpty()) return
        if (DeviceUtils.isTvDevice(this)) {
            showTvClearHistoryConfirm()
        } else {
            MobileAppDialogs.showConfirm(
                context = this,
                title = "清空搜索历史",
                message = "确定清空全部最近搜索记录吗？",
                positiveLabel = "清空",
                negativeLabel = "取消",
                destructive = true,
            ) { clearHistoryConfirmed() }
        }
    }

    /** TV 端标准确认弹窗：按钮可经 D-Pad 左右焦点直达，默认焦点落在「取消」。 */
    private fun showTvClearHistoryConfirm() {
        var confirmed = false
        val dialog = AlertDialog.Builder(this)
            .setTitle("清空搜索历史")
            .setMessage("确定清空全部最近搜索记录吗？")
            .setPositiveButton("清空", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                confirmed = true
                dialog.dismiss()
                clearHistoryConfirmed()
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.setOnDismissListener {
            if (!confirmed && !isFinishing && !isDestroyed) {
                binding.root.post {
                    if (!isFinishing && !isDestroyed) {
                        val target = if (historyUi.editing) {
                            binding.vodSearchHistoryClearAll.takeIf { it.visibility == View.VISIBLE }
                                ?: binding.vodSearchHistoryDone.takeIf { it.visibility == View.VISIBLE }
                                ?: binding.vodSearchInput
                        } else {
                            binding.vodSearchInput
                        }
                        target.requestFocus()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun clearHistoryConfirmed() {
        history = historyStore.clear()
        historyUi = VodSearchHistoryUiPolicy.onHistoryChanged(historyUi, false)
        render()
        binding.vodSearchInput.requestFocus()
    }

    private fun showCenterHint(message: String, showRetry: Boolean) {
        binding.vodSearchHintContainer.visibility = View.VISIBLE
        binding.vodSearchHint.text = message
        binding.vodSearchRetry.visibility = if (showRetry) View.VISIBLE else View.GONE
    }

    private fun errorText(error: VodLoadError?): String = when (error) {
        VodLoadError.NETWORK -> "网络异常，请检查连接后重试"
        VodLoadError.TIMEOUT -> "请求超时，请稍后重试"
        VodLoadError.PARSE -> "搜索结果解析失败，请稍后重试"
        VodLoadError.UPSTREAM -> "上游服务异常，请稍后重试"
        null -> "搜索失败，请稍后重试"
    }

    private fun openDetail(work: VodWorkSummary) {
        startActivity(VodDetailActivity.createIntent(this, work))
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(binding.vodSearchInput.windowToken, 0)
    }

    private fun showKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(binding.vodSearchInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun resolveSpanCount(): Int =
        if (resources.configuration.screenWidthDp >= WIDE_BREAKPOINT_DP) SPAN_WIDE else SPAN_COMPACT

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).roundToInt()

    override fun onStart() {
        super.onStart()
        resumeVisiblePosterLoads()
    }

    override fun onStop() {
        posterLoader.cancelScope(keepUrl = null)
        super.onStop()
    }

    /** 只重新绑定当前可见搜索结果的海报；已展示项命中内存缓存不闪烁，被取消项重新入队。 */
    private fun resumeVisiblePosterLoads() {
        if (!::binding.isInitialized) return
        val recycler = binding.vodSearchRecycler
        val layoutManager = recycler.layoutManager as? GridLayoutManager ?: return
        val first = layoutManager.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return
        val itemCount = workAdapter.itemCount
        if (itemCount <= 0) return
        val last = layoutManager.findLastVisibleItemPosition().coerceAtMost(itemCount - 1)
        if (last < first) return
        workAdapter.notifyItemRangeChanged(
            first,
            last - first + 1,
            VodWorkAdapter.PAYLOAD_REFRESH_POSTER,
        )
    }

    override fun onDestroy() {
        searchJob?.cancel()
        hotDiscoveryJob?.cancel()
        posterLoader.shutdown()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_INITIAL_QUERY = "com.livetv.android.ui.vod.INITIAL_QUERY"
        private const val STATE_QUERY = "state_query"
        private const val WIDE_BREAKPOINT_DP = 600
        private const val SPAN_COMPACT = 3
        private const val SPAN_WIDE = 5
        private const val GRID_H_SPACING_DP = 10
        private const val GRID_V_SPACING_DP = 14
        private const val HISTORY_CHIP_GAP_DP = 8
        private const val HISTORY_CHIP_PAD_H_DP = 12
        private const val HISTORY_CHIP_PAD_V_DP = 7
        private const val HISTORY_CHIP_MIN_HEIGHT_DP = 36
        private const val HISTORY_CHIP_MAX_EMS = 12
        private const val HISTORY_REMOVE_MIN_WIDTH_DP = 28

        fun createIntent(context: Context, initialQuery: String? = null): Intent =
            Intent(context, VodSearchActivity::class.java).apply {
                if (!initialQuery.isNullOrBlank()) putExtra(EXTRA_INITIAL_QUERY, initialQuery)
            }
    }
}
