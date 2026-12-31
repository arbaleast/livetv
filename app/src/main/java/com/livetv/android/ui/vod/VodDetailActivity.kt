package com.livetv.android.ui.vod

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.transition.platform.MaterialContainerTransform
import com.livetv.android.R
import com.livetv.android.data.vod.VodDiscoveryResult
import com.livetv.android.data.vod.VodMetadataCoordinator
import com.livetv.android.data.vod.VodSeasonAvailabilityRequest
import com.livetv.android.databinding.ActivityVodDetailBinding
import com.livetv.android.databinding.ItemVodChipBinding
import com.livetv.android.databinding.ItemVodMetaChipBinding
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodWorkDetail
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodDetailEvent
import com.livetv.android.domain.vod.ui.VodDetailUiReducer
import com.livetv.android.domain.vod.ui.VodDetailUiState
import com.livetv.android.domain.vod.ui.VodDetailViewState
import com.livetv.android.domain.vod.ui.VodSeasonAvailabilityCoordinator
import com.livetv.android.ui.shared.SpringMotionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * L2 影视详情与统一剧集页（ui/vod，Cinematic Broadcast 视觉规格）。
 *
 * - 独立展示 TMDB 与豆瓣双评分（不混算），渲染 `VodSeason` 分季选择器与统一剧集网格；
 * - 彻底移除多源胶囊、来源数量与未验证静态画质标签；
 * - 剧集与「立即播放」默认乐观可点，不在 L2 前置探测三站，点击后由 L3 按需映射并自动起播。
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
    private var seasonJob: Job? = null
    private var navToken: Long = -1L
    private var availabilityJob: Job? = null
    private val availabilityCoordinator = VodSeasonAvailabilityCoordinator()
    private var lastCheckedSeasonKey: String? = null
    private var loadingSeasonNumber: Int? = null
    private var failedSeasonNumber: Int? = null
    private val loadedSeasons = HashMap<Int, VodSeason>()
    private var renderedPosterUrl: String? = null
    private var renderedPosterSiteKey: String? = null
    private var navClickAtMs: Long = 0L
    private var detailTextLogged: Boolean = false
    private var detailTextPostPending: Boolean = false
    private var detailPosterLogged: Boolean = false
    private var detailRemoteLogged: Boolean = false
    private var lastRenderedMetaTags: List<String>? = null
    private var lastRenderedSeasonTabsKey: String? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        window.requestFeature(Window.FEATURE_ACTIVITY_TRANSITIONS)
        super.onCreate(savedInstanceState)
        navToken = savedInstanceState
            ?.getLong(STATE_NAV_TOKEN, -1L)
            ?.takeIf { it > 0L }
            ?: intent.getLongExtra(EXTRA_NAV_TOKEN, -1L)
        work = VodNavigationHolder.peekDetail(navToken)?.work ?: run {
            finish()
            return
        }
        navClickAtMs = intent.getLongExtra(EXTRA_CLICK_AT_MS, SystemClock.elapsedRealtime())
        binding = ActivityVodDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.decorView.post {
            val firstFrameMs = (SystemClock.elapsedRealtime() - navClickAtMs).coerceAtLeast(0L)
            android.util.Log.i("VodNavPerf", "detail_first_frame_ms=$firstFrameMs")
            com.livetv.android.media.VodMediaCache.warmUpAsync(this)
        }
        setupSharedElementTransition()
        applyEdgeToEdgeInsets()

        val spanCount = resolveEpisodeSpanCount()
        binding.vodEpisodeRecycler.layoutManager = GridLayoutManager(this, spanCount)
        binding.vodEpisodeRecycler.adapter = episodeAdapter
        (binding.vodEpisodeRecycler.itemAnimator as? SimpleItemAnimator)
            ?.supportsChangeAnimations = false
        binding.vodEpisodeRecycler.addItemDecoration(
            VodGridSpacingDecoration(
                spanCount = spanCount,
                horizontalSpacingPx = dpToPx(EPISODE_SPACING_DP),
                verticalSpacingPx = dpToPx(EPISODE_SPACING_DP),
            ),
        )
        binding.vodDetailBack.setOnClickListener { finish() }

        val generation = VodHostWiring.catalogCoordinator.nextDetailGeneration(work.siteKey, work.workId)
        state = VodDetailUiReducer.reduce(
            state,
            VodDetailEvent.SwitchWork(work.workId, generation, work),
        )
        binding.vodDetailTitle.text = work.title
        bindPoster(work.siteKey, work.posterUrl)
        render()
        maybeLogDetailText()
        loadDetail(generation)
    }

    private fun setupSharedElementTransition() {
        if (!SpringMotionHelper.animationsEnabled(this)) return
        val posterName = intent.getStringExtra(EXTRA_SHARED_POSTER_NAME) ?: return
        binding.vodDetailPoster.transitionName = posterName
        val transform = MaterialContainerTransform().apply {
            setDrawingViewId(android.R.id.content)
            setDuration(280L)
            // Restrict the transform to the shared poster; otherwise the framework
            // also creates a container animator for the DecorView, whose ancestor
            // chain has no android:id/content.
            addTarget(binding.vodDetailPoster)
        }
        window.sharedElementEnterTransition = transform
        window.sharedElementReturnTransition = transform
    }

    private fun applyEdgeToEdgeInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val baseLeft = binding.vodDetailContent.paddingLeft
        val baseTop = binding.vodDetailContent.paddingTop
        val baseRight = binding.vodDetailContent.paddingRight
        val baseBottom = binding.vodDetailContent.paddingBottom
        val topBreathingPx = resources.getDimensionPixelSize(com.livetv.android.R.dimen.mobile_home_top_header_breathing)
        ViewCompat.setOnApplyWindowInsetsListener(binding.vodDetailRoot) { _, insets ->
            val visibleBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val statusIgnoring = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val topInset = maxOf(visibleBars.top, statusIgnoring.top) + topBreathingPx
            val leftInset = maxOf(visibleBars.left, statusIgnoring.left)
            val rightInset = maxOf(visibleBars.right, statusIgnoring.right)
            binding.vodDetailContent.setPadding(
                baseLeft + leftInset,
                baseTop + topInset,
                baseRight + rightInset,
                baseBottom + visibleBars.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.vodDetailRoot)
    }

    private fun resolveEpisodeSpanCount(): Int =
        if (resources.configuration.screenWidthDp >= WIDE_BREAKPOINT_DP) EPISODE_SPAN_WIDE else EPISODE_SPAN_COMPACT

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).roundToInt()

    private fun loadDetail(generation: Long, forceRefresh: Boolean = false) {
        loadJob?.cancel()
        seasonJob?.cancel()
        seasonJob = null
        loadingSeasonNumber = null
        failedSeasonNumber = null
        val mediaType = resolveMediaType(work.categoryId)
        val memoryDetail = VodHostWiring.catalogCoordinator.detailOf(work.siteKey, work.workId)
        val request = VodMetadataCoordinator.Request(
            siteKey = work.siteKey,
            workId = work.workId,
            mediaType = mediaType,
            generation = generation,
            seed = work,
            memoryDetail = memoryDetail,
            forceRefresh = forceRefresh,
        )
        loadJob = lifecycleScope.launch {
            VodHostWiring.vodMetadataCoordinator(this@VodDetailActivity)
                .observe(request)
                .collect { event ->
                    if (event.workId != work.workId || event.generation != state.detailGeneration) {
                        return@collect
                    }
                    when (event) {
                        is VodMetadataCoordinator.Event.Snapshot -> {
                            val detail = event.detail
                            state = if (detail != null) {
                                VodDetailUiReducer.reduce(
                                    state,
                                    VodDetailEvent.DetailResult(
                                        workId = work.workId,
                                        generation = generation,
                                        result = VodDetailResult.Success(detail),
                                        refreshing = event.refreshing,
                                    ),
                                )
                            } else {
                                VodDetailUiReducer.reduce(
                                    state,
                                    VodDetailEvent.SummaryReady(
                                        workId = work.workId,
                                        generation = generation,
                                        summary = event.summary,
                                        refreshing = event.refreshing,
                                    ),
                                )
                            }
                            if (detail != null) maybeEnsureSeasonEpisodesLoaded()
                            render()
                            maybeLogDetailText()
                            if (event.networkAttempted) logDetailRemoteOnce()
                        }
                        is VodMetadataCoordinator.Event.Failure -> {
                            state = VodDetailUiReducer.reduce(
                                state,
                                VodDetailEvent.DetailResult(
                                    workId = work.workId,
                                    generation = generation,
                                    result = VodDetailResult.Failure(event.error),
                                ),
                            )
                            render()
                            maybeLogDetailText()
                            if (event.networkAttempted) logDetailRemoteOnce()
                        }
                    }
                }
        }
    }

    /**
     * 按需拉取当前选中季的剧集列表（优先复用内存/磁盘缓存，绝不触发三站探测）。
     */
    private fun maybeEnsureSeasonEpisodesLoaded() {
        val detail = state.detail ?: return
        if (detail.seasons.isEmpty()) return
        val seasonNumber = state.activeSeasonNumber ?: return
        ensureSeasonEpisodesLoaded(seasonNumber)
    }

    private fun ensureSeasonEpisodesLoaded(seasonNumber: Int, forceRetry: Boolean = false) {
        val detail = state.detail ?: return
        val existing = detail.seasons.firstOrNull { it.seasonNumber == seasonNumber } ?: return
        if (existing.episodes.isNotEmpty()) {
            loadingSeasonNumber = null
            failedSeasonNumber = null
            return
        }
        val cached = loadedSeasons[seasonNumber]
        if (cached != null) {
            loadingSeasonNumber = null
            failedSeasonNumber = null
            state = VodDetailUiReducer.reduce(
                state,
                VodDetailEvent.SeasonLoaded(work.workId, state.detailGeneration, cached),
            )
            render()
            return
        }
        if (!shouldStartSeasonLoad(
                seasonNumber = seasonNumber,
                loadingSeasonNumber = loadingSeasonNumber,
                seasonJobActive = seasonJob?.isActive == true,
                failedSeasonNumber = failedSeasonNumber,
                forceRetry = forceRetry,
            )
        ) {
            return
        }
        val generation = state.detailGeneration
        seasonJob?.cancel()
        loadingSeasonNumber = seasonNumber
        failedSeasonNumber = null
        render()
        seasonJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                VodHostWiring.discoveryProvider(this@VodDetailActivity)
                    .loadSeason(
                        tmdbId = work.workId,
                        seasonNumber = seasonNumber,
                        onBackgroundRefresh = { bgResult ->
                            runOnUiThread {
                                if (generation != state.detailGeneration) return@runOnUiThread
                                if (bgResult is VodDiscoveryResult.Success && !bgResult.refreshFailed) {
                                    loadedSeasons[seasonNumber] = bgResult.data
                                    state = VodDetailUiReducer.reduce(
                                        state,
                                        VodDetailEvent.SeasonLoaded(work.workId, generation, bgResult.data),
                                    )
                                    render()
                                }
                            }
                        },
                    )
            }
            if (generation != state.detailGeneration) return@launch
            loadingSeasonNumber = null
            when (result) {
                is VodDiscoveryResult.Success -> {
                    failedSeasonNumber = null
                    loadedSeasons[seasonNumber] = result.data
                    state = VodDetailUiReducer.reduce(
                        state,
                        VodDetailEvent.SeasonLoaded(work.workId, generation, result.data),
                    )
                }
                is VodDiscoveryResult.Failure -> {
                    Log.w(TAG, "loadSeason failed: workId=${work.workId} season=$seasonNumber error=${result.error}")
                    failedSeasonNumber = seasonNumber
                }
            }
            render()
        }
    }

    private fun render() {
        val detail = state.detail
        val summary = state.summary
        if (detail != null) {
            val canonicalTitle = detail.title
                .ifBlank { summary?.title.orEmpty() }
                .ifBlank { work.title }
            setTextIfChanged(binding.vodDetailTitle, canonicalTitle)
            val canonicalPoster = detail.posterUrl
                .ifBlank { summary?.posterUrl.orEmpty() }
                .ifBlank { work.posterUrl }
            bindPoster(work.siteKey, canonicalPoster)
            VodHostWiring.catalogCoordinator.overrideWorkPoster(work.siteKey, work.workId, detail.posterUrl)
        } else {
            val canonicalTitle = summary?.title?.ifBlank { work.title } ?: work.title
            setTextIfChanged(binding.vodDetailTitle, canonicalTitle)
            val canonicalPoster = summary?.posterUrl?.ifBlank { work.posterUrl } ?: work.posterUrl
            bindPoster(work.siteKey, canonicalPoster)
        }
        val metaTags = buildDisplayMetaTags(detail, summary)
        if (metaTags != lastRenderedMetaTags) {
            lastRenderedMetaTags = metaTags
            renderMetaTags(metaTags)
        }

        val synopsis = detail?.synopsis.orEmpty()
        val synopsisVisible = synopsis.isNotBlank()
        val synopsisCard = binding.vodDetailSynopsisCard
        if ((synopsisCard.visibility == View.VISIBLE) != synopsisVisible) {
            synopsisCard.visibility = if (synopsisVisible) View.VISIBLE else View.GONE
        }
        setTextIfChanged(binding.vodDetailSynopsis, synopsis)

        val sourcesView = VodDetailUiReducer.sourcesView(detail, state.activeSeasonNumber)
        val episodes = sourcesView.episodes
        episodeAdapter.submitList(episodes)
        episodeAdapter.setSelected(state.selectedRef)

        val activeSeason = state.activeSeasonNumber ?: 1
        if (episodes.isNotEmpty() && state.view == VodDetailViewState.CONTENT && loadingSeasonNumber != activeSeason) {
            val checkKey = "${work.workId}:$activeSeason:${episodes.size}"
            if (lastCheckedSeasonKey != checkKey) {
                lastCheckedSeasonKey = checkKey
                startSeasonAvailabilityCheck(activeSeason, episodes, forceRefresh = false)
            }
        }
        episodeAdapter.updateSourceStatuses(availabilityCoordinator.episodeStatuses)

        val primaryEpisode = resolvePrimaryEpisode(episodes)
        binding.vodDetailPlayPrimary.visibility = if (primaryEpisode != null) View.VISIBLE else View.GONE
        binding.vodDetailPlayPrimary.setOnClickListener {
            if (primaryEpisode != null) openPlayer(primaryEpisode)
        }

        renderSeasonsAndSummary(detail?.seasons.orEmpty(), episodes.size)

        when (state.view) {
            VodDetailViewState.LOADING -> showHint(sourcesView.message, loading = true)
            VodDetailViewState.PROGRESSIVE_LOADING -> showHint(null, loading = false)
            VodDetailViewState.CONTENT -> when {
                loadingSeasonNumber != null && loadingSeasonNumber == state.activeSeasonNumber ->
                    showHint(null, loading = true)
                failedSeasonNumber != null && failedSeasonNumber == state.activeSeasonNumber ->
                    showHint("分季剧集加载失败，请重试", retry = {
                        failedSeasonNumber?.let { ensureSeasonEpisodesLoaded(it, forceRetry = true) }
                    })
                else -> when (
                    resolveEpisodeEmptyHint(
                        view = state.view,
                        episodesEmpty = episodes.isEmpty(),
                        refreshing = state.refreshing,
                        loadingSeasonNumber = loadingSeasonNumber,
                        hasConfirmedSeasons = detail?.seasons?.isNotEmpty() == true,
                    )
                ) {
                    VodEpisodeEmptyHint.HOLD_LOADING ->
                        showHint(null, loading = loadingSeasonNumber != null)
                    VodEpisodeEmptyHint.SHOW_EMPTY,
                    VodEpisodeEmptyHint.NONE -> showHint(sourcesView.message)
                }
            }
            VodDetailViewState.REFRESH_FAILED -> showHint(
                if (detail != null) "刷新失败，显示上次内容" else null,
            )
            VodDetailViewState.FAILURE -> showHint("详情加载失败，请重试", retry = {
                val gen = VodHostWiring.catalogCoordinator.nextDetailGeneration(work.siteKey, work.workId)
                state = VodDetailUiReducer.reduce(state, VodDetailEvent.SwitchWork(work.workId, gen, work))
                render()
                loadDetail(gen, forceRefresh = true)
            })
        }
    }

    private fun setTextIfChanged(view: TextView, value: String) {
        if (shouldApplyText(view.text, value)) view.text = value
    }

    private fun buildDisplayMetaTags(
        detail: VodWorkDetail?,
        summary: VodWorkSummary?,
    ): List<String> {
        val tags = LinkedHashSet<String>()
        if (detail != null) {
            tags.addAll(detail.metaTags)
            detail.tmdbRating?.takeIf { it > 0.0 }?.let { tags.add("TMDB %.1f".format(it)) }
            detail.doubanRating?.takeIf { it > 0.0 }?.let { tags.add("豆瓣 %.1f".format(it)) }
        } else if (summary != null) {
            summary.year?.let { tags.add(it.toString()) }
            summary.area?.takeIf { it.isNotBlank() }?.let { tags.add(it) }
            summary.tmdbRating?.takeIf { it > 0.0 }?.let { tags.add("TMDB %.1f".format(it)) }
            summary.doubanRating?.takeIf { it > 0.0 }?.let { tags.add("豆瓣 %.1f".format(it)) }
        }
        return tags.toList()
    }

    private fun maybeLogDetailText() {
        if (detailTextLogged || detailTextPostPending) return
        val hasContent = state.detail != null ||
            state.summary?.let { it.title.isNotBlank() || it.posterUrl.isNotBlank() } == true
        if (!hasContent) return
        detailTextPostPending = true
        binding.vodDetailContent.post {
            detailTextPostPending = false
            if (detailTextLogged || isFinishing || isDestroyed) return@post
            detailTextLogged = true
            val textMs = (SystemClock.elapsedRealtime() - navClickAtMs).coerceAtLeast(0L)
            Log.i("VodNavPerf", "detail_text_ms=$textMs")
        }
    }

    private fun logDetailRemoteOnce() {
        if (detailRemoteLogged) return
        detailRemoteLogged = true
        val remoteMs = (SystemClock.elapsedRealtime() - navClickAtMs).coerceAtLeast(0L)
        Log.i("VodNavPerf", "detail_remote_ms=$remoteMs")
    }

    private fun resolvePrimaryEpisode(episodes: List<VodEpisode>): VodEpisode? {
        if (episodes.isEmpty()) return null
        val progress = VodHostWiring.localLibraryStore(this).findProgress(work.workId)
        val targetIdx = if (progress != null &&
            (state.activeSeasonNumber == null || progress.seasonNumber == state.activeSeasonNumber)
        ) {
            (progress.episodeNumber - 1).coerceIn(0, episodes.lastIndex)
        } else {
            0
        }
        return episodes[targetIdx]
    }

    private fun bindPoster(siteKey: String, url: String, forceReload: Boolean = false) {
        if (!forceReload && renderedPosterUrl == url) return
        val hasExisting = renderedPosterUrl != null
        renderedPosterUrl = url
        renderedPosterSiteKey = siteKey
        val targetW = binding.vodDetailPoster.layoutParams?.width?.takeIf { it > 0 } ?: dpToPx(132)
        val targetH = binding.vodDetailPoster.layoutParams?.height?.takeIf { it > 0 } ?: (targetW * 3 / 2)
        posterLoader.load(
            siteKey = siteKey,
            url = url,
            view = binding.vodDetailPoster,
            targetWidthPx = targetW,
            targetHeightPx = targetH,
            keepExistingDrawable = hasExisting,
            onResultWithSource = { loaded, source ->
                if (loaded && !detailPosterLogged) {
                    detailPosterLogged = true
                    val posterMs = (SystemClock.elapsedRealtime() - navClickAtMs).coerceAtLeast(0L)
                    android.util.Log.i("VodNavPerf", "detail_poster_ms=$posterMs poster_source=${source.tag}")
                }
            },
        )
        if (!hasExisting) {
            binding.vodDetailAmbientPoster.visibility = View.GONE
        }
        posterLoader.load(
            siteKey = siteKey,
            url = url,
            view = binding.vodDetailAmbientPoster,
            targetWidthPx = targetW,
            targetHeightPx = targetH,
            keepExistingDrawable = hasExisting,
        ) { loaded ->
            binding.vodDetailAmbientPoster.visibility = if (loaded) View.VISIBLE else View.GONE
        }
    }

    /** 退后台取消过的海报在回前台时重新绑定；已被取消的占位图不会因旧 tag 被跳过。 */
    private fun resumeVisiblePosterLoads() {
        val url = renderedPosterUrl ?: return
        val siteKey = renderedPosterSiteKey ?: work.siteKey
        bindPoster(siteKey, url, forceReload = true)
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

    private fun renderSeasonsAndSummary(seasons: List<VodSeason>, visibleEpisodeCount: Int) {
        val seasonTabsKey = buildString {
            append(state.activeSeasonNumber)
            seasons.forEach { season ->
                append('|').append(season.seasonNumber)
                    .append(':').append(season.title)
                    .append(':').append(season.episodes.size)
            }
        }
        if (seasonTabsKey != lastRenderedSeasonTabsKey) {
            lastRenderedSeasonTabsKey = seasonTabsKey
            binding.vodSeasonTabs.removeAllViews()
            if (seasons.size <= 1) {
                binding.vodSeasonSection.visibility = View.GONE
            } else {
                binding.vodSeasonSection.visibility = View.VISIBLE
                val inflater = LayoutInflater.from(this)
                seasons.forEach { season ->
                    val chipBinding = ItemVodChipBinding.inflate(inflater, binding.vodSeasonTabs, false)
                    chipBinding.vodChipText.text = season.title
                    chipBinding.vodChipRoot.isSelected = season.seasonNumber == state.activeSeasonNumber
                    chipBinding.vodChipRoot.setOnClickListener {
                        cancelSeasonAvailabilityCheck()
                        lastCheckedSeasonKey = null
                        state = VodDetailUiReducer.reduce(state, VodDetailEvent.SelectSeason(season.seasonNumber))
                        render()
                        ensureSeasonEpisodesLoaded(season.seasonNumber)
                    }
                    binding.vodSeasonTabs.addView(chipBinding.root)
                }
            }
        }
        val summary = if (visibleEpisodeCount <= 0) {
            ""
        } else {
            "共 $visibleEpisodeCount 集 · 未标记的剧集仍可直接播放，系统会自动查找播放来源。"
        }
        binding.vodEpisodeSummary.visibility = if (summary.isBlank()) View.GONE else View.VISIBLE
        binding.vodEpisodeSummary.text = summary
        val showRetryCheck = visibleEpisodeCount > 0 && !availabilityCoordinator.isChecking
        binding.vodSourceCheckRetry.visibility = if (showRetryCheck) View.VISIBLE else View.GONE
        binding.vodSourceCheckRetry.setOnClickListener {
            val activeSeason = state.activeSeasonNumber ?: 1
            val currentEpisodes = VodDetailUiReducer.sourcesView(state.detail, state.activeSeasonNumber).episodes
            if (currentEpisodes.isNotEmpty()) {
                startSeasonAvailabilityCheck(activeSeason, currentEpisodes, forceRefresh = true)
            }
        }
    }

    private fun startSeasonAvailabilityCheck(
        seasonNumber: Int,
        episodes: List<VodEpisode>,
        forceRefresh: Boolean,
    ) {
        cancelSeasonAvailabilityCheck()
        val expectedNumbers = episodes.indices.map { it + 1 }
        val expectedTitles = episodes.mapIndexed { idx, ep -> (idx + 1) to ep.title }.toMap()
        val generation = availabilityCoordinator.beginSeason(seasonNumber, expectedNumbers)
        episodeAdapter.updateSourceStatuses(availabilityCoordinator.episodeStatuses)
        updateEpisodeSummaryLine(episodes.size)

        val detail = state.detail
        val seriesYear = detail?.year ?: work.year
        val targetSeasonObj = detail?.seasons?.firstOrNull { it.seasonNumber == seasonNumber }
        val seasonAirYear = targetSeasonObj?.airYear
        val seasonTitle = targetSeasonObj?.title
        val effectiveYear = if (seasonNumber >= 2 && seasonAirYear != null) seasonAirYear else seriesYear
        val req = VodSeasonAvailabilityRequest(
            workId = work.workId,
            titleZh = detail?.title?.ifBlank { work.title } ?: work.title,
            year = effectiveYear,
            mediaType = resolveMediaType(work.categoryId),
            seasonNumber = seasonNumber,
            expectedEpisodeNumbers = expectedNumbers,
            expectedTitleByNumber = expectedTitles,
            forceRefresh = forceRefresh,
            seriesYear = if (seasonNumber >= 2 && seasonAirYear != null) seriesYear else null,
            verifiedAliases = detail?.verifiedAliases.orEmpty(),
            seasonTitle = seasonTitle,
        )
        availabilityJob = lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                VodHostWiring.workCandidateResolver().inspectSeasonAvailability(
                    request = req,
                    isCancelled = { !isActive || generation != availabilityCoordinator.activeGeneration },
                    onProgress = { progress ->
                        runOnUiThread {
                            if (availabilityCoordinator.applyProgress(generation, seasonNumber, progress)) {
                                episodeAdapter.updateSourceStatuses(availabilityCoordinator.episodeStatuses)
                                updateEpisodeSummaryLine(episodes.size)
                            }
                        }
                    },
                )
            }
        }
    }

    private fun cancelSeasonAvailabilityCheck() {
        availabilityJob?.cancel()
        availabilityJob = null
        availabilityCoordinator.cancelActive()
    }

    private fun updateEpisodeSummaryLine(visibleEpisodeCount: Int) {
        val summary = if (visibleEpisodeCount <= 0) {
            ""
        } else {
            "共 $visibleEpisodeCount 集 · 未标记的剧集仍可直接播放，系统会自动查找播放来源。"
        }
        binding.vodEpisodeSummary.visibility = if (summary.isBlank()) View.GONE else View.VISIBLE
        binding.vodEpisodeSummary.text = summary
        binding.vodSourceCheckRetry.visibility =
            if (visibleEpisodeCount > 0 && !availabilityCoordinator.isChecking) View.VISIBLE else View.GONE
    }

    private fun showHint(text: String?, loading: Boolean = false, retry: (() -> Unit)? = null) {
        binding.vodDetailLoading.visibility = if (loading) View.VISIBLE else View.GONE
        binding.vodDetailHintContainer.visibility = if (text == null) View.GONE else View.VISIBLE
        binding.vodDetailHint.text = text.orEmpty()
        binding.vodDetailRetry.visibility = if (retry != null) View.VISIBLE else View.GONE
        binding.vodDetailRetry.setOnClickListener { retry?.invoke() }
    }

    private fun openPlayer(episode: VodEpisode) {
        // 进入 L3 播放前仅解绑 L2 UI 回调，不中止共享在途查询，供 L3 直接复用
        availabilityCoordinator.cancelActive()
        state = VodDetailUiReducer.reduce(state, VodDetailEvent.SelectEpisode(episode.ref))
        val ordered = VodDetailUiReducer.visibleEpisodes(state)
        val effectiveWork = state.detail?.let { d ->
            work.copy(
                title = d.title.ifBlank { work.title },
                posterUrl = d.posterUrl.ifBlank { work.posterUrl },
                year = d.year ?: work.year,
                area = d.area?.takeIf { it.isNotBlank() } ?: work.area,
                genres = d.genres.ifEmpty { work.genres },
                tmdbRating = d.tmdbRating ?: work.tmdbRating,
                doubanRating = d.doubanRating ?: work.doubanRating,
                titleLogoUrl = d.titleLogoUrl?.takeIf { it.isNotBlank() } ?: work.titleLogoUrl,
                backdropUrl = d.backdropUrl?.takeIf { it.isNotBlank() } ?: work.backdropUrl,
            )
        } ?: work
        val activeSeason = state.activeSeasonNumber ?: 1
        val activeSeasonObj = state.detail?.seasons
            ?.firstOrNull { it.seasonNumber == activeSeason }
        val activeSeasonAirYear = activeSeasonObj?.airYear
        val token = VodNavigationHolder.storePlayer(
            effectiveWork,
            ordered,
            episode.ref,
            activeSeason,
            clickAtMs = SystemClock.elapsedRealtime(),
            titleLogoUrl = state.detail?.titleLogoUrl,
            seasonAirYear = activeSeasonAirYear,
            verifiedAliases = state.detail?.verifiedAliases.orEmpty(),
            seasonTitle = activeSeasonObj?.title,
        )
        startActivity(VodPlayerActivity.createIntent(this, token))
    }

    private fun resolveMediaType(categoryId: String): String =
        if (categoryId.equals("movie", ignoreCase = true)) "movie" else "tv"

    override fun onStart() {
        super.onStart()
        resumeVisiblePosterLoads()
    }

    override fun onStop() {
        posterLoader.cancelScope(keepUrl = null)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (navToken > 0L) outState.putLong(STATE_NAV_TOKEN, navToken)
    }

    override fun onDestroy() {
        if (shouldReleaseDetailToken(isFinishing, isChangingConfigurations, navToken)) {
            VodNavigationHolder.releaseDetail(navToken)
        }
        loadJob?.cancel()
        seasonJob?.cancel()
        cancelSeasonAvailabilityCheck()
        posterLoader.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "VodDetailActivity"
        private const val STATE_NAV_TOKEN = "state_nav_token"
        const val EXTRA_NAV_TOKEN = "com.livetv.android.ui.vod.NAV_TOKEN"
        const val EXTRA_SHARED_POSTER_NAME = "com.livetv.android.ui.vod.SHARED_POSTER_NAME"
        const val EXTRA_CLICK_AT_MS = "com.livetv.android.ui.vod.CLICK_AT_MS"
        private const val WIDE_BREAKPOINT_DP = 600
        private const val EPISODE_SPAN_COMPACT = 4
        private const val EPISODE_SPAN_WIDE = 6
        private const val EPISODE_SPACING_DP = 8

        fun createIntent(context: Context, work: VodWorkSummary): Intent {
            val token = VodNavigationHolder.storeDetail(work)
            return Intent(context, VodDetailActivity::class.java).putExtra(EXTRA_NAV_TOKEN, token)
        }
    }
}

/**
 * 调用方已确认当前季没有已加载/已缓存剧集后，只有不存在同季在途请求、且不是失败后的
 * 自动重复触发时，才允许发起新的 loadSeason 请求；显式重试通过 forceRetry 绕过失败冷却。
 */
internal fun shouldStartSeasonLoad(
    seasonNumber: Int,
    loadingSeasonNumber: Int?,
    seasonJobActive: Boolean,
    failedSeasonNumber: Int?,
    forceRetry: Boolean,
): Boolean {
    if (loadingSeasonNumber == seasonNumber && seasonJobActive) return false
    if (!forceRetry && failedSeasonNumber == seasonNumber) return false
    return true
}

/** L2 空剧集提示区的三态：加载中保持安静/转圈、确认无剧集才显示“暂无剧集信息”。 */
internal enum class VodEpisodeEmptyHint {
    NONE,
    HOLD_LOADING,
    SHOW_EMPTY,
}

internal fun resolveEpisodeEmptyHint(
    view: VodDetailViewState,
    episodesEmpty: Boolean,
    refreshing: Boolean,
    loadingSeasonNumber: Int?,
    hasConfirmedSeasons: Boolean,
): VodEpisodeEmptyHint {
    if (view != VodDetailViewState.CONTENT || !episodesEmpty) return VodEpisodeEmptyHint.NONE
    if (loadingSeasonNumber != null || refreshing) return VodEpisodeEmptyHint.HOLD_LOADING
    return if (hasConfirmedSeasons) {
        VodEpisodeEmptyHint.SHOW_EMPTY
    } else {
        // 尚无真实 seasons 时 sourcesView.message 可能来自其它来源态（如歧义/无匹配），
        // 不把这类提示吞掉，只确保不会凭空的“暂无剧集信息”抢占画面。
        VodEpisodeEmptyHint.NONE
    }
}

/** 配置重建期间不得释放详情 token；只有真正退出且 token 有效时才清理。 */
internal fun shouldReleaseDetailToken(
    isFinishing: Boolean,
    isChangingConfigurations: Boolean,
    token: Long,
): Boolean = isFinishing && !isChangingConfigurations && token > 0L

/** L2 阶段回包不得对相同文本重复触发 TextView.setText 与布局。 */
internal fun shouldApplyText(current: CharSequence?, next: String): Boolean =
    current?.toString() != next
