package com.livetv.android.ui.vod

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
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

    private var state: VodSearchUiState = VodSearchUiReducer.initial()
    private var history: List<String> = emptyList()
    private var historyUi: VodSearchHistoryUiState = VodSearchHistoryUiPolicy.initial()
    private var activeGeneration: Long = 0L
    private var searchJob: Job? = null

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
        setupIdleScroll()
        setupControls()
        onBackPressedDispatcher.addCallback(this, backCallback)
        backCallback.isEnabled = true

        val initialQuery = savedInstanceState?.getString(STATE_QUERY)
            ?: intent.getStringExtra(EXTRA_INITIAL_QUERY).orEmpty()
        if (initialQuery.isNotBlank()) {
            binding.vodSearchInput.setText(initialQuery)
            binding.vodSearchInput.setSelection(initialQuery.length)
            submitSearch(initialQuery)
        } else {
            render()
            binding.vodSearchInput.requestFocus()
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
        setupHistoryFlow()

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
                updateHeaderButtons()
                val empty = s.isNullOrEmpty()
                if (empty && state.view != VodSearchViewState.IDLE) {
                    searchJob?.cancel()
                    state = VodSearchUiReducer.reduce(state, VodSearchEvent.Clear)
                    activeGeneration = state.generation
                    historyUi = VodSearchHistoryUiPolicy.onSearchSubmitted(historyUi)
                    render()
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

    private fun clearInputAndReset() {
        if (state.view != VodSearchViewState.IDLE) {
            searchJob?.cancel()
            searchJob = null
            activeGeneration++
            state = VodSearchUiReducer.reduce(state, VodSearchEvent.Clear)
                .copy(generation = activeGeneration)
            historyUi = VodSearchHistoryUiPolicy.onSearchSubmitted(historyUi)
        }
        binding.vodSearchInput.setText("")
        render()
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
        searchJob?.cancel()
        searchJob = null
        activeGeneration++
        state = VodSearchUiReducer.reduce(state, VodSearchEvent.Clear)
            .copy(generation = activeGeneration)
        historyUi = VodSearchHistoryUiPolicy.onSearchSubmitted(historyUi)
        binding.vodSearchInput.setText("")
        render()
        binding.vodSearchInput.requestFocus()
        hideKeyboard()
    }

    private fun submitSearch(rawQuery: String) {
        val normalized = VodSearchHistoryPolicy.normalize(rawQuery)
        if (normalized.isEmpty()) return
        hideKeyboard()
        if (binding.vodSearchInput.text?.toString() != normalized) {
            binding.vodSearchInput.setText(normalized)
            binding.vodSearchInput.setSelection(normalized.length)
        }
        history = historyStore.record(normalized)
        historyUi = VodSearchHistoryUiPolicy.onSearchSubmitted(historyUi)
        activeGeneration++
        state = VodSearchUiReducer.reduce(state, VodSearchEvent.Submit(normalized, activeGeneration))
        render()
        if (DeviceUtils.isTvDevice(this)) binding.vodSearchInput.requestFocus()
        fetchPage(normalized, page = 1, generation = activeGeneration)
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

    private fun render() {
        historyUi = VodSearchHistoryUiPolicy.onHistoryChanged(historyUi, history.isNotEmpty())
        val idle = state.view == VodSearchViewState.IDLE
        val idleWithHistory = idle && history.isNotEmpty()
        binding.vodSearchIdleScroll.visibility = if (idleWithHistory) View.VISIBLE else View.GONE
        binding.vodSearchResultsPane.visibility = if (!idle || history.isEmpty()) View.VISIBLE else View.GONE
        binding.vodSearchHistorySection.visibility = if (idleWithHistory) View.VISIBLE else View.GONE
        if (idleWithHistory) renderHistoryChips()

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
            VodSearchViewState.IDLE -> {
                if (history.isEmpty()) {
                    showCenterHint("输入片名关键词开始搜索", showRetry = false)
                } else {
                    binding.vodSearchHintContainer.visibility = View.GONE
                }
            }
            else -> binding.vodSearchHintContainer.visibility = View.GONE
        }

        updateHeaderButtons()
        applyHistoryUi()
    }

    /** 历史区头部操作、流式行数与 D-Pad 下行落点的统一刷新。 */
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
        val historyDownTarget = when {
            !historyVisible && state.view == VodSearchViewState.FIRST_PAGE_ERROR -> R.id.vodSearchRetry
            !historyVisible && state.view == VodSearchViewState.PARTIAL_RETRY -> R.id.vodSearchTailRetryBtn
            !historyVisible -> R.id.vodSearchRecycler
            historyUi.editing -> R.id.vodSearchHistoryDone
            else -> R.id.vodSearchHistoryManage
        }
        listOf(
            binding.vodSearchBack,
            binding.vodSearchInput,
            binding.vodSearchClear,
            binding.vodSearchSubmit,
        ).forEach { it.nextFocusDownId = historyDownTarget }

        val flowUpTarget = if (historyUi.editing) R.id.vodSearchHistoryDone else R.id.vodSearchHistoryManage
        for (i in 0 until flow.childCount) {
            flow.getChildAt(i).nextFocusUpId = flowUpTarget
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

    override fun onDestroy() {
        searchJob?.cancel()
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
