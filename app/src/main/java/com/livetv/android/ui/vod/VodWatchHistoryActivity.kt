package com.livetv.android.ui.vod

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.livetv.android.R
import com.livetv.android.data.vod.VodWatchHistoryRepository
import com.livetv.android.databinding.ActivityVodWatchHistoryBinding
import com.livetv.android.domain.vod.VodHistoryDayBucket
import com.livetv.android.domain.vod.VodWatchHistoryEntry
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import com.livetv.android.domain.vod.VodWatchHistoryState
import com.livetv.android.ui.mobile.MobileAppDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import kotlin.coroutines.coroutineContext

/** 完整观看历史二级页：按今天/昨天/更早分组，支持续播、单条删除与清空。 */
class VodWatchHistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodWatchHistoryBinding
    private lateinit var repository: VodWatchHistoryRepository
    private lateinit var targetResolver: VodWatchHistoryTargetResolver
    private lateinit var adapter: VodHistoryListAdapter
    private var resolveJob: Job? = null
    private var resolvingKey: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityVodWatchHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = VodHostWiring.watchHistoryRepository(applicationContext)
        targetResolver = VodWatchHistoryTargetResolver(applicationContext)
        adapter = VodHistoryListAdapter(
            onClick = ::resumeEntry,
            onMoreClick = { entry, _ -> showRowActions(entry) },
            onLongClick = ::showRowActions,
        )
        binding.vodHistoryList.layoutManager = LinearLayoutManager(this)
        binding.vodHistoryList.adapter = adapter
        binding.vodHistoryList.itemAnimator = null

        binding.vodHistoryBack.setOnClickListener {
            cancelResolve()
            finish()
        }
        binding.vodHistoryClear.setOnClickListener { confirmClear() }

        applyInsets()
        observeHistory()
    }

    override fun onDestroy() {
        cancelResolve()
        adapter.release()
        super.onDestroy()
    }

    override fun onStop() {
        cancelResolve()
        super.onStop()
    }

    private fun applyInsets() {
        val topBarBaseHeight = dp(56)
        ViewCompat.setOnApplyWindowInsetsListener(binding.vodHistoryRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val statusIgnoring = insets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val top = maxOf(bars.top, statusIgnoring.top)
            val left = maxOf(bars.left, statusIgnoring.left)
            val right = maxOf(bars.right, statusIgnoring.right)
            val bottom = maxOf(bars.bottom, statusIgnoring.bottom)

            binding.vodHistoryTopBar.layoutParams = binding.vodHistoryTopBar.layoutParams.apply {
                height = top + topBarBaseHeight
            }
            binding.vodHistoryTopBar.setPadding(left, top, right, 0)
            binding.vodHistoryList.setPadding(left, 0, right, bottom)
            insets
        }
    }

    private fun observeHistory() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                repository.state.collect { render(it) }
            }
        }
    }

    private fun render(state: VodWatchHistoryState) {
        repository.requestMetadataBackfill()
        val groups = VodWatchHistoryPolicy.groupByDay(
            entries = state.entries,
            nowMs = System.currentTimeMillis(),
            zoneId = ZoneId.systemDefault(),
        )
        val rows = buildList {
            groups.forEach { group ->
                add(VodHistoryListRow.Header(group.bucket))
                group.entries.forEach { add(VodHistoryListRow.Entry(it)) }
            }
        }
        adapter.submit(rows)
        binding.vodHistoryEmpty.visibility =
            if (state.hydrated && state.entries.isEmpty()) View.VISIBLE else View.GONE
        val hasEntries = state.entries.isNotEmpty()
        binding.vodHistoryClear.isEnabled = hasEntries
        binding.vodHistoryClear.alpha = if (hasEntries) 1f else 0.3f
    }

    private fun confirmClear() {
        if (repository.state.value.entries.isEmpty()) return
        MobileAppDialogs.showConfirm(
            context = this,
            title = getString(R.string.vod_history_clear_confirm_title),
            message = getString(R.string.vod_history_clear_confirm_message),
            positiveLabel = getString(R.string.vod_history_clear),
            negativeLabel = getString(R.string.vod_history_cancel),
            destructive = true,
            onConfirm = {
                val ok = repository.clearAll()
                Toast.makeText(
                    this,
                    if (ok) R.string.vod_history_deleted else R.string.vod_history_clear_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            },
        )
    }

    private fun showRowActions(entry: VodWatchHistoryEntry) {
        MobileAppDialogs.showSingleChoiceSheet(
            context = this,
            title = VodWatchHistoryPolicy.displayTitle(entry),
            items = listOf(
                getString(R.string.vod_history_action_detail),
                getString(R.string.vod_history_action_delete),
            ),
            selectedIndex = -1,
            onSelected = { index ->
                when (index) {
                    0 -> startActivity(VodDetailActivity.createIntent(this, entry.toDetailWorkSummary()))
                    1 -> deleteEntry(entry)
                }
            },
        )
    }

    private fun deleteEntry(entry: VodWatchHistoryEntry) {
        val ok = repository.delete(entry.workKey)
        Toast.makeText(
            this,
            if (ok) R.string.vod_history_deleted else R.string.vod_history_delete_failed,
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun resumeEntry(entry: VodWatchHistoryEntry) {
        if (resolvingKey == entry.workKey && resolveJob?.isActive == true) return
        cancelResolve()
        resolvingKey = entry.workKey
        Toast.makeText(this, R.string.vod_history_resolving, Toast.LENGTH_SHORT).show()
        resolveJob = lifecycleScope.launch {
            val currentJob = coroutineContext[Job]
            try {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { targetResolver.resolve(entry) }.getOrNull()
                }
                if (!isActive || isFinishing || isDestroyed) return@launch
                when (outcome) {
                    is VodHistoryResumeOutcome.Play -> {
                        if (outcome.switchedSource) {
                            Toast.makeText(this@VodWatchHistoryActivity, R.string.vod_history_source_switched_generic, Toast.LENGTH_SHORT).show()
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
                        startActivity(VodPlayerActivity.createIntent(this@VodWatchHistoryActivity, token))
                    }
                    is VodHistoryResumeOutcome.OpenDetail -> {
                        Toast.makeText(this@VodWatchHistoryActivity, outcome.notice, Toast.LENGTH_SHORT).show()
                        startActivity(VodDetailActivity.createIntent(this@VodWatchHistoryActivity, outcome.work))
                    }
                    null -> {
                        Toast.makeText(this@VodWatchHistoryActivity, R.string.vod_history_detail_fallback, Toast.LENGTH_SHORT).show()
                        startActivity(VodDetailActivity.createIntent(this@VodWatchHistoryActivity, entry.toDetailWorkSummary()))
                    }
                }
            } finally {
                if (resolveJob === currentJob) {
                    resolveJob = null
                    resolvingKey = null
                }
            }
        }
    }

    private fun cancelResolve() {
        resolveJob?.cancel()
        resolveJob = null
        resolvingKey = null
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
