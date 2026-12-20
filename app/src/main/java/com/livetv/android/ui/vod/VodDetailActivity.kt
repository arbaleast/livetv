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
import com.livetv.android.databinding.ActivityVodDetailBinding
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodDetailEvent
import com.livetv.android.domain.vod.ui.VodDetailUiReducer
import com.livetv.android.domain.vod.ui.VodDetailUiState
import com.livetv.android.domain.vod.ui.VodDetailViewState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * L2 作品详情与选集页（ui/vod，方案 B 独立领域，P5-2A-2）。
 *
 * 作品身份、世代丢弃、多来源切换与剧集可见性全部由 [VodDetailUiReducer] 归约；
 * 海报经 [VodPosterLoader] 隔离加载。Activity 只绑定与采集点击，不持有第二份详情状态。
 * 内容实体经 [VodNavigationHolder] 进程内传递，不依赖 Parcelable，也不跨进程恢复。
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        work = VodNavigationHolder.takeDetail(
            intent.getLongExtra(EXTRA_NAV_TOKEN, -1L),
        ) ?: run {
            finish()
            return
        }
        binding = ActivityVodDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.vodEpisodeRecycler.layoutManager = GridLayoutManager(this, 4)
        binding.vodEpisodeRecycler.adapter = episodeAdapter
        binding.vodDetailBack.setOnClickListener { finish() }

        val generation = VodHostWiring.catalogCoordinator.nextDetailGeneration(work.siteKey, work.workId)
        state = VodDetailUiReducer.reduce(state, VodDetailEvent.SwitchWork(work.workId, generation))
        binding.vodDetailTitle.text = work.title
        posterLoader.load(work.posterUrl, binding.vodDetailPoster)
        loadDetail(generation)
    }

    private fun loadDetail(generation: Long) {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                VodHostWiring.catalogLoader.loadDetail(work.workId, work.detailPageUrl)
            }
            state = VodDetailUiReducer.reduce(
                state,
                VodDetailEvent.DetailResult(work.workId, generation, result),
            )
            render()
        }
    }

    private fun render() {
        binding.vodDetailSynopsis.text = state.detail?.synopsis.orEmpty()
        val episodes = VodDetailUiReducer.visibleEpisodes(state)
        episodeAdapter.submitList(episodes)
        episodeAdapter.setSelected(state.selectedRef)

        val sourceIds = state.detail?.episodes.orEmpty().map { it.ref.sourceId }.distinct()
        buildSourceTabs(sourceIds)

        when (state.view) {
            VodDetailViewState.LOADING -> showHint("加载中…", loading = true)
            VodDetailViewState.CONTENT -> showHint(null)
            VodDetailViewState.REFRESH_FAILED -> showHint("刷新失败，显示上次内容")
            VodDetailViewState.FAILURE -> showHint("详情加载失败，点击重试", retry = {
                val gen = VodHostWiring.catalogCoordinator.nextDetailGeneration(work.siteKey, work.workId)
                state = VodDetailUiReducer.reduce(state, VodDetailEvent.SwitchWork(work.workId, gen))
                loadDetail(gen)
            })
        }
    }

    private fun buildSourceTabs(sourceIds: List<String>) {
        binding.vodSourceTabs.removeAllViews()
        if (sourceIds.size <= 1) return
        val options = listOf<String?>(null) + sourceIds
        options.forEach { sourceId ->
            val selected = sourceId == state.activeSourceId
            val tab = TextView(this).apply {
                text = sourceId ?: "全部"
                textSize = 13f
                setPadding(20, 12, 20, 12)
                setTextColor(
                    ContextCompat.getColor(
                        this@VodDetailActivity,
                        if (selected) android.R.color.white
                        else com.livetv.android.R.color.stage_text_secondary,
                    ),
                )
                setBackgroundColor(
                    if (selected) {
                        ContextCompat.getColor(
                            this@VodDetailActivity,
                            com.livetv.android.R.color.stage_action_normal,
                        )
                    } else {
                        Color.TRANSPARENT
                    },
                )
                gravity = Gravity.CENTER
                setOnClickListener {
                    state = VodDetailUiReducer.reduce(state, VodDetailEvent.SelectSource(sourceId))
                    render()
                }
            }
            binding.vodSourceTabs.addView(tab)
        }
    }

    private fun showHint(text: String?, loading: Boolean = false, retry: (() -> Unit)? = null) {
        binding.vodDetailLoading.visibility = if (loading) View.VISIBLE else View.GONE
        binding.vodDetailHint.visibility = if (text == null) View.GONE else View.VISIBLE
        binding.vodDetailHint.text = text.orEmpty()
        binding.vodDetailHint.setOnClickListener { if (retry != null) retry() }
    }

    private fun openPlayer(episode: VodEpisode) {
        state = VodDetailUiReducer.reduce(state, VodDetailEvent.SelectEpisode(episode.ref))
        val ordered = VodDetailUiReducer.visibleEpisodes(state)
        val token = VodNavigationHolder.storePlayer(work, ordered, episode.ref)
        startActivity(VodPlayerActivity.createIntent(this, token))
    }

    override fun onDestroy() {
        posterLoader.shutdown()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NAV_TOKEN = "com.livetv.android.ui.vod.NAV_TOKEN"

        fun createIntent(context: Context, work: VodWorkSummary): Intent {
            val token = VodNavigationHolder.storeDetail(work)
            return Intent(context, VodDetailActivity::class.java).putExtra(EXTRA_NAV_TOKEN, token)
        }
    }
}
