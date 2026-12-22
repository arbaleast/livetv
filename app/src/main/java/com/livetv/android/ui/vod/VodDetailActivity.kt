package com.livetv.android.ui.vod

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.livetv.android.databinding.ActivityVodDetailBinding
import com.livetv.android.databinding.ItemVodChipBinding
import com.livetv.android.databinding.ItemVodMetaChipBinding
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodMatchCandidate
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodDetailEvent
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.ui.VodDetailUiReducer
import com.livetv.android.domain.vod.ui.VodDetailUiState
import com.livetv.android.domain.vod.ui.VodDetailViewState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * L2 作品详情与选集页（ui/vod，Cinematic Broadcast 视觉规格）。
 *
 * 作品身份、世代丢弃、多来源切换与剧集可见性全部由 [VodDetailUiReducer] 归约；
 * 详情返回后立即以规范 `title`/`posterUrl`/`metaTags` 回写覆盖 L1 摘要占位，
 * 单源时自动隐藏「播放源」区块并在选集标题旁轻量呈现「源名 · 共 N 集」。
 */
class VodDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodDetailBinding
    private lateinit var work: VodWorkSummary

    private val posterLoader = VodPosterLoader()
    private val episodeAdapter: VodEpisodeAdapter by lazy {
        VodEpisodeAdapter { openPlayer(it) }
    }
    private var state: VodDetailUiState = VodDetailUiReducer.initial()
    private var loadJob: Job? = null
    private var renderedPosterUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val requestedSiteKey = intent.getStringExtra(EXTRA_SITE_KEY)
        if (requestedSiteKey != null && VodHostWiring.catalogLoader(requestedSiteKey) == null) {
            Toast.makeText(this, "该来源已下线", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        work = VodNavigationHolder.takeDetail(
            intent.getLongExtra(EXTRA_NAV_TOKEN, -1L),
        ) ?: run {
            finish()
            return
        }
        binding = ActivityVodDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets()

        val spanCount = resolveEpisodeSpanCount()
        binding.vodEpisodeRecycler.layoutManager = GridLayoutManager(this, spanCount)
        binding.vodEpisodeRecycler.adapter = episodeAdapter
        binding.vodEpisodeRecycler.addItemDecoration(
            VodGridSpacingDecoration(
                spanCount = spanCount,
                horizontalSpacingPx = dpToPx(EPISODE_SPACING_DP),
                verticalSpacingPx = dpToPx(EPISODE_SPACING_DP),
            ),
        )
        binding.vodDetailBack.setOnClickListener { finish() }

        val generation = VodHostWiring.catalogCoordinator.nextDetailGeneration(work.siteKey, work.workId)
        state = VodDetailUiReducer.reduce(state, VodDetailEvent.SwitchWork(work.workId, generation))
        binding.vodDetailTitle.text = work.title
        bindPoster(work.siteKey, work.posterUrl)
        render()
        loadDetail(generation)
    }

    private fun applyEdgeToEdgeInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val baseLeft = binding.vodDetailContent.paddingLeft
        val baseRight = binding.vodDetailContent.paddingRight
        val baseBottom = binding.vodDetailContent.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.vodDetailRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            binding.vodDetailContent.setPadding(
                baseLeft + bars.left,
                bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.vodDetailRoot)
    }

    private fun resolveEpisodeSpanCount(): Int =
        if (resources.configuration.screenWidthDp >= WIDE_BREAKPOINT_DP) EPISODE_SPAN_WIDE else EPISODE_SPAN_COMPACT

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).roundToInt()

    private fun loadDetail(generation: Long) {
        loadJob?.cancel()
        val loader = VodHostWiring.catalogLoader(work.siteKey)
        if (loader == null) {
            showHint("该来源已下线")
            return
        }
        loadJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                loader.loadDetail(work.workId, work.detailPageUrl)
            }
            state = VodDetailUiReducer.reduce(
                state,
                VodDetailEvent.DetailResult(work.workId, generation, result),
            )
            render()
        }
    }

    private fun render() {
        val detail = state.detail
        if (detail != null) {
            // 详情回包后必须以规范 title、posterUrl 与元信息回写覆盖 L1 摘要占位。
            val canonicalTitle = detail.title.ifBlank { work.title }
            binding.vodDetailTitle.text = canonicalTitle
            val canonicalPoster = detail.posterUrl.ifBlank { work.posterUrl }
            bindPoster(work.siteKey, canonicalPoster)
            // 规范海报同步回写 L1 内存摘要，返回列表后不再显示旧缩略图。
            VodHostWiring.catalogCoordinator.overrideWorkPoster(work.siteKey, work.workId, detail.posterUrl)
            renderMetaTags(detail.metaTags)
        } else {
            renderMetaTags(emptyList())
        }

        val synopsis = detail?.synopsis.orEmpty()
        binding.vodDetailSynopsisCard.visibility = if (synopsis.isBlank()) View.GONE else View.VISIBLE
        binding.vodDetailSynopsis.text = synopsis

        val sourcesView = VodDetailUiReducer.sourcesView(detail, state.activeSourceId)
        val episodes = sourcesView.episodes
        episodeAdapter.submitList(episodes)
        episodeAdapter.setSelected(state.selectedRef)

        val firstEpisode = episodes.firstOrNull()?.takeIf { sourcesView.canPlayImmediately }
        binding.vodDetailPlayPrimary.visibility = if (firstEpisode != null) View.VISIBLE else View.GONE
        binding.vodDetailPlayPrimary.setOnClickListener {
            if (firstEpisode != null) openPlayer(firstEpisode)
        }

        renderSourcesAndSummary(detail, sourcesView.groups, sourcesView.candidates, episodes.size)

        when (state.view) {
            VodDetailViewState.LOADING -> showHint(sourcesView.message, loading = true)
            VodDetailViewState.CONTENT -> showHint(sourcesView.message)
            VodDetailViewState.REFRESH_FAILED -> showHint("刷新失败，显示上次内容")
            VodDetailViewState.FAILURE -> showHint("详情加载失败，请重试", retry = {
                val gen = VodHostWiring.catalogCoordinator.nextDetailGeneration(work.siteKey, work.workId)
                state = VodDetailUiReducer.reduce(state, VodDetailEvent.SwitchWork(work.workId, gen))
                render()
                loadDetail(gen)
            })
        }
    }

    private fun bindPoster(siteKey: String, url: String) {
        if (renderedPosterUrl == url) return
        renderedPosterUrl = url
        posterLoader.load(siteKey, url, binding.vodDetailPoster)
        binding.vodDetailAmbientPoster.visibility = View.GONE
        posterLoader.load(siteKey, url, binding.vodDetailAmbientPoster) { loaded ->
            binding.vodDetailAmbientPoster.visibility = if (loaded) View.VISIBLE else View.GONE
        }
    }

    private fun renderMetaTags(tags: List<String>) {
        binding.vodDetailMetaContainer.removeAllViews()
        if (tags.isEmpty()) {
            binding.vodDetailMetaScroll.visibility = View.GONE
            return
        }
        binding.vodDetailMetaScroll.visibility = View.VISIBLE
        val inflater = LayoutInflater.from(this)
        tags.forEach { tag ->
            val chip = ItemVodMetaChipBinding.inflate(inflater, binding.vodDetailMetaContainer, false)
            chip.vodMetaChipText.text = tag
            binding.vodDetailMetaContainer.addView(chip.root)
        }
    }

    private fun renderSourcesAndSummary(
        detail: VodWorkDetail?,
        groups: List<VodSourceGroup>,
        candidates: List<VodMatchCandidate>,
        visibleEpisodeCount: Int,
    ) {
        binding.vodSourceTabs.removeAllViews()
        if (candidates.isNotEmpty()) {
            // 消歧候选只展示元数据，不携带播放引用，也不自动选择首条。
            binding.vodSourceSection.visibility = View.VISIBLE
            binding.vodEpisodeSummary.visibility = View.GONE
            val inflater = LayoutInflater.from(this)
            candidates.take(DISAMBIGUATION_LIMIT).forEach { candidate ->
                val chipBinding = ItemVodChipBinding.inflate(inflater, binding.vodSourceTabs, false)
                chipBinding.vodChipText.text = listOfNotNull(
                    candidate.title,
                    candidate.year?.toString(),
                    candidate.area?.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                chipBinding.vodChipRoot.isSelected = false
                chipBinding.vodChipRoot.isClickable = false
                binding.vodSourceTabs.addView(chipBinding.root)
            }
            return
        }

        if (groups.size <= 1) {
            binding.vodSourceSection.visibility = View.GONE
            val summary = when {
                visibleEpisodeCount <= 0 -> ""
                groups.firstOrNull()?.availability == VodSourceAvailability.UNAVAILABLE -> "该来源已下线"
                else -> "共 $visibleEpisodeCount 集"
            }
            binding.vodEpisodeSummary.visibility = if (summary.isBlank()) View.GONE else View.VISIBLE
            binding.vodEpisodeSummary.text = summary
            return
        }

        binding.vodSourceSection.visibility = View.VISIBLE
        binding.vodEpisodeSummary.visibility = if (visibleEpisodeCount > 0) View.VISIBLE else View.GONE
        binding.vodEpisodeSummary.text = "共 $visibleEpisodeCount 集"

        val inflater = LayoutInflater.from(this)
        val fallbackNames = detail?.sourceNames ?: emptyMap()
        val options = listOf<String?>(null) + groups.map { it.sourceId }
        options.forEach { sourceId ->
            val group = groups.firstOrNull { it.sourceId == sourceId }
            val label = when {
                sourceId == null -> "全部"
                group?.availability == VodSourceAvailability.UNAVAILABLE -> "该来源已下线"
                group?.availability == VodSourceAvailability.UNVERIFIED -> "来源待验证"
                else -> group?.displayName?.takeIf { it.isNotBlank() }
                    ?: sourceId?.let { fallbackNames[it] }?.takeIf { it.isNotBlank() }
                    ?: "线路 ${groups.indexOf(group) + 1}"
            }
            val chipBinding = ItemVodChipBinding.inflate(inflater, binding.vodSourceTabs, false)
            chipBinding.vodChipText.text = label
            chipBinding.vodChipRoot.isSelected = sourceId == state.activeSourceId
            chipBinding.vodChipRoot.setOnClickListener {
                state = VodDetailUiReducer.reduce(state, VodDetailEvent.SelectSource(sourceId))
                render()
            }
            binding.vodSourceTabs.addView(chipBinding.root)
        }
    }

    private fun showHint(text: String?, loading: Boolean = false, retry: (() -> Unit)? = null) {
        binding.vodDetailLoading.visibility = if (loading) View.VISIBLE else View.GONE
        binding.vodDetailHintContainer.visibility = if (text == null) View.GONE else View.VISIBLE
        binding.vodDetailHint.text = text.orEmpty()
        binding.vodDetailRetry.visibility = if (retry != null) View.VISIBLE else View.GONE
        binding.vodDetailRetry.setOnClickListener { retry?.invoke() }
    }

    private fun openPlayer(episode: VodEpisode) {
        state = VodDetailUiReducer.reduce(state, VodDetailEvent.SelectEpisode(episode.ref))
        val ordered = VodDetailUiReducer.visibleSourceEpisodes(state)
        val effectiveWork = state.detail?.let { d ->
            work.copy(
                title = d.title.ifBlank { work.title },
                posterUrl = d.posterUrl.ifBlank { work.posterUrl },
            )
        } ?: work
        val token = VodNavigationHolder.storePlayer(effectiveWork, ordered, episode.ref)
        startActivity(VodPlayerActivity.createIntent(this, token))
    }

    override fun onDestroy() {
        loadJob?.cancel()
        posterLoader.shutdown()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NAV_TOKEN = "com.livetv.android.ui.vod.NAV_TOKEN"
        const val EXTRA_SITE_KEY = "siteKey"
        private const val WIDE_BREAKPOINT_DP = 600
        private const val EPISODE_SPAN_COMPACT = 4
        private const val EPISODE_SPAN_WIDE = 6
        private const val EPISODE_SPACING_DP = 8
        private const val DISAMBIGUATION_LIMIT = 8

        fun createIntent(context: Context, work: VodWorkSummary): Intent {
            val token = VodNavigationHolder.storeDetail(work)
            return Intent(context, VodDetailActivity::class.java).putExtra(EXTRA_NAV_TOKEN, token)
        }
    }
}
