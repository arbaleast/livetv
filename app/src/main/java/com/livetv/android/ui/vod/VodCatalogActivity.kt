package com.livetv.android.ui.vod

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.data.vod.XingfanSiteProfile
import com.livetv.android.databinding.ActivityVodCatalogBinding
import com.livetv.android.domain.vod.VodCategory
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.ui.VodCatalogUiInput
import com.livetv.android.domain.vod.ui.VodCatalogUiReducer
import com.livetv.android.domain.vod.ui.VodCatalogGenerationPolicy
import com.livetv.android.domain.vod.ui.VodCatalogUiState
import com.livetv.android.domain.vod.ui.VodCatalogViewState
import com.livetv.android.domain.vod.ui.VodEntryVisibility
import com.livetv.android.domain.vod.ui.VodEntryVisibilityPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * L1 分类浏览页（ui/vod，方案 B 独立领域，P5-2A-2）。
 *
 * 只做绑定、渲染与手势采集：分类切换、上滑翻页、下拉刷新、单页重试这些可测业务判断
 * 交给 [VodCatalogUiReducer] 与 [VodHostWiring] 的协调器，Activity 不维护第二份目录状态。
 * 入口可见性在 onCreate 判定，生产默认隐藏，主导航零改动。
 */
class VodCatalogActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodCatalogBinding
    private val posterLoader = VodPosterLoader()
    private val workAdapter: VodWorkAdapter by lazy {
        VodWorkAdapter(posterLoader) { openDetail(it) }
    }

    private val siteKey: String get() = XingfanSiteProfile.SITE_KEY
    private var currentCategory: VodCategory = XingfanSiteProfile.CATEGORIES.first()
    private var activeGeneration: Long = 0L
    private var loadJob: Job? = null
    private var pullDistance: Int = 0

    private val generationOps = object : VodCatalogGenerationPolicy.GenerationOps {
        override fun nextCatalogGeneration(siteKey: String, categoryId: String): Long =
            VodHostWiring.catalogCoordinator.nextCatalogGeneration(siteKey, categoryId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val optIn = intent.getBooleanExtra(EXTRA_VOD_OPT_IN, false)
        if (VodEntryVisibilityPolicy.resolve(VodHostWiring.hasValidatedProfile(), optIn)
            == VodEntryVisibility.HIDDEN
        ) {
            finish()
            return
        }
        binding = ActivityVodCatalogBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.vodWorkRecycler.layoutManager = GridLayoutManager(this, 2)
        binding.vodWorkRecycler.adapter = workAdapter
        binding.vodWorkRecycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && !recyclerView.canScrollVertically(1)) maybeLoadMore()
                if (dy < 0 && !recyclerView.canScrollVertically(-1)) {
                    pullDistance += -dy
                    if (pullDistance >= PULL_REFRESH_THRESHOLD_PX) {
                        pullDistance = 0
                        refreshCurrentCategory()
                    }
                } else if (dy > 0) {
                    pullDistance = 0
                }
            }
        })
        binding.vodCatalogBack.setOnClickListener { finish() }

        buildCategoryTabs()
        selectCategory(currentCategory)
    }

    private fun buildCategoryTabs() {
        binding.vodCategoryTabs.removeAllViews()
        XingfanSiteProfile.CATEGORIES.forEach { category ->
            val selected = category.categoryId == currentCategory.categoryId
            val tab = TextView(this).apply {
                text = category.name
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(28, 20, 28, 20)
                setTextColor(
                    ContextCompat.getColor(
                        this@VodCatalogActivity,
                        if (selected) android.R.color.white
                        else com.livetv.android.R.color.stage_text_secondary,
                    ),
                )
                setBackgroundColor(
                    if (selected) {
                        ContextCompat.getColor(
                            this@VodCatalogActivity,
                            com.livetv.android.R.color.stage_action_normal,
                        )
                    } else {
                        Color.TRANSPARENT
                    },
                )
                setOnClickListener { selectCategory(category) }
            }
            binding.vodCategoryTabs.addView(tab)
        }
    }

    private fun selectCategory(category: VodCategory) {
        currentCategory = category
        buildCategoryTabs()
        // 切分类只推进站点级单调世代，不清整站缓存：其他分类的已加载页与在途分页保留，
        // 目标分类由 applyPageResult 的 generationChanged 分支在首个成功页从空页重建。
        // 单调游标保证 A→B→A 时第二次 A 的世代大于第一次，迟到回包因世代不匹配被丢弃。
        activeGeneration = VodCatalogGenerationPolicy.beginReload(
            generationOps, siteKey, category.categoryId,
        )
        loadPage(1)
    }

    private fun refreshCurrentCategory() {
        // 刷新同样只推进单调世代；applyPageResult 的 generationChanged 分支会在首个成功页
        // 从空页重建，且单调递增保证刷新前的迟到回包世代不匹配被丢弃。
        activeGeneration = VodCatalogGenerationPolicy.beginReload(
            generationOps, siteKey, currentCategory.categoryId,
        )
        loadPage(1)
    }

    private fun loadPage(page: Int) {
        val categoryId = currentCategory.categoryId
        if (!VodHostWiring.catalogCoordinator.beginPageLoad(siteKey, categoryId, page)) return
        val generation = activeGeneration
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                VodHostWiring.catalogLoader.loadPage(categoryId, page)
            }
            if (generation != activeGeneration) {
                VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, page)
                return@launch
            }
            VodHostWiring.catalogCoordinator.applyPageResult(siteKey, categoryId, result, generation)
            VodHostWiring.catalogCoordinator.endPageLoad(siteKey, categoryId, page)
            render()
        }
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
        val state = currentState() ?: VodCatalogUiReducer.reduce(VodCatalogUiInput(null))
        workAdapter.submitList(state.works)
        when (state.view) {
            VodCatalogViewState.FIRST_LOADING -> showHint(null, loading = true)
            VodCatalogViewState.FIRST_PAGE_ERROR ->
                showHint(loadErrorText(state.loadError), retry = { loadPage(1) })
            VodCatalogViewState.EMPTY -> showHint("暂无内容")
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
        binding.vodCatalogHint.visibility = if (text == null) View.GONE else View.VISIBLE
        binding.vodCatalogHint.text = text.orEmpty()
        binding.vodCatalogHint.setOnClickListener { if (retry != null) retry() }
    }

    private fun loadErrorText(error: VodLoadError?): String = when (error) {
        VodLoadError.NETWORK -> "网络异常，点击重试"
        VodLoadError.TIMEOUT -> "请求超时，点击重试"
        VodLoadError.PARSE -> "内容解析失败，点击重试"
        VodLoadError.UPSTREAM -> "上游服务异常，点击重试"
        null -> "加载失败，点击重试"
    }

    private fun openDetail(work: com.livetv.android.domain.vod.VodWorkSummary) {
        startActivity(VodDetailActivity.createIntent(this, work))
    }

    override fun onDestroy() {
        loadJob?.cancel()
        posterLoader.shutdown()
        super.onDestroy()
    }

    companion object {
        /** 受控显式开关：默认关闭，真机实播验收时由调试启动器显式打开。 */
        const val EXTRA_VOD_OPT_IN = "com.livetv.android.ui.vod.OPT_IN"
        private const val PULL_REFRESH_THRESHOLD_PX = 240

        fun createIntent(context: Context, optIn: Boolean): Intent =
            Intent(context, VodCatalogActivity::class.java).putExtra(EXTRA_VOD_OPT_IN, optIn)
    }
}
