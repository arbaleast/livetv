package com.livetv.android.ui.vod

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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
import com.livetv.android.domain.vod.ui.VodSearchEvent
import com.livetv.android.domain.vod.ui.VodSearchHistoryPolicy
import com.livetv.android.domain.vod.ui.VodSearchUiReducer
import com.livetv.android.domain.vod.ui.VodSearchUiState
import com.livetv.android.domain.vod.ui.VodSearchViewState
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
 * - 搜索分页与世代隔离交由纯 Kotlin 归约器 [VodSearchUiReducer] 管理。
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
    private var activeGeneration: Long = 0L
    private var searchJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVodSearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        historyStore = VodSearchHistoryStore(this)
        history = historyStore.load()

        applyImmersiveSystemBars()
        applyEdgeToEdgeInsets()
        setupRecycler()
        setupControls()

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

    private fun setupControls() {
        binding.vodSearchBack.setOnClickListener { finish() }
        binding.vodSearchClear.setOnClickListener {
            binding.vodSearchInput.setText("")
            searchJob?.cancel()
            state = VodSearchUiReducer.reduce(state, VodSearchEvent.Clear)
            activeGeneration = state.generation
            render()
            binding.vodSearchInput.requestFocus()
            showKeyboard()
        }
        binding.vodSearchHistoryClearAll.setOnClickListener {
            history = historyStore.clear()
            renderHistoryChips()
            render()
        }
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
                val empty = s.isNullOrEmpty()
                binding.vodSearchClear.visibility = if (empty) View.GONE else View.VISIBLE
                if (empty && state.view != VodSearchViewState.IDLE) {
                    searchJob?.cancel()
                    state = VodSearchUiReducer.reduce(state, VodSearchEvent.Clear)
                    activeGeneration = state.generation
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

    private fun submitSearch(rawQuery: String) {
        val normalized = VodSearchHistoryPolicy.normalize(rawQuery)
        if (normalized.isEmpty()) return
        hideKeyboard()
        if (binding.vodSearchInput.text?.toString() != normalized) {
            binding.vodSearchInput.setText(normalized)
            binding.vodSearchInput.setSelection(normalized.length)
        }
        binding.vodSearchClear.visibility = View.VISIBLE
        history = historyStore.record(normalized)
        activeGeneration++
        state = VodSearchUiReducer.reduce(state, VodSearchEvent.Submit(normalized, activeGeneration))
        render()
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
        val showHistory = state.view == VodSearchViewState.IDLE && history.isNotEmpty()
        binding.vodSearchHistorySection.visibility = if (showHistory) View.VISIBLE else View.GONE
        if (showHistory) renderHistoryChips()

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
    }

    private fun renderHistoryChips() {
        val container = binding.vodSearchHistoryChips
        container.removeAllViews()
        val gapPx = dpToPx(HISTORY_CHIP_GAP_DP)
        val padH = dpToPx(12)
        val padV = dpToPx(7)
        val textSizePx = resources.getDimension(R.dimen.stage_text_body)
        val textColor = ContextCompat.getColor(this, R.color.cb_on_dark_text)
        val closeColor = ContextCompat.getColor(this, R.color.cb_drawer_text_tertiary)

        history.forEachIndexed { index, keyword ->
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_vod_history_chip)
                setPadding(padH, padV, dpToPx(8), padV)
                isClickable = true
                isFocusable = true
                setOnClickListener { submitSearch(keyword) }
            }
            val label = TextView(this).apply {
                text = keyword
                setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
                setTextColor(textColor)
                maxLines = 1
            }
            val removeBtn = TextView(this).apply {
                text = "×"
                setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
                setTextColor(closeColor)
                setPadding(dpToPx(6), 0, dpToPx(2), 0)
                contentDescription = "删除历史 $keyword"
                setOnClickListener {
                    history = historyStore.remove(keyword)
                    render()
                }
            }
            chip.addView(label)
            chip.addView(removeBtn)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (index > 0) marginStart = gapPx
            }
            container.addView(chip, lp)
        }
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

        fun createIntent(context: Context, initialQuery: String? = null): Intent =
            Intent(context, VodSearchActivity::class.java).apply {
                if (!initialQuery.isNullOrBlank()) putExtra(EXTRA_INITIAL_QUERY, initialQuery)
            }
    }
}
