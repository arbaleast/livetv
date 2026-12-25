package com.livetv.android.ui.mobile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.util.UnstableApi
import com.livetv.android.R
import com.livetv.android.databinding.ActivityMobileVodCacheDetailBinding
import com.livetv.android.media.VodCacheBreakdownSnapshot
import com.livetv.android.media.VodCacheSourceStats
import com.livetv.android.media.VodMediaCache
import com.livetv.android.ui.shared.PlayerUiPreferences
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * 设置 → 缓存管理 → 点播媒体缓存（二级详情页）：
 * 展示当前占用与上限、活跃/可回收透明状态、4 档上限调节与按来源清理。
 */
@OptIn(UnstableApi::class)
class MobileVodCacheDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMobileVodCacheDetailBinding
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "livetv-vod-cache-detail-io").apply { isDaemon = true }
    }

    private var currentSnapshot: VodCacheBreakdownSnapshot? = null
    private var selectedLimitBytes: Long = PlayerUiPreferences.MOBILE_VOD_CACHE_QUOTA_OPTIONS[1]
    private var busy: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMobileVodCacheDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        selectedLimitBytes = PlayerUiPreferences.getVodMediaCacheMaxBytes(this)
        binding.btnVodCacheBack.setOnClickListener { finish() }
        binding.btnVodCacheClear.setOnClickListener { confirmClearAllVod() }
        applyEdgeToEdgeInsets()
    }

    override fun onResume() {
        super.onResume()
        selectedLimitBytes = PlayerUiPreferences.getVodMediaCacheMaxBytes(this)
        refreshDetail()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        val basePadding = dp(16)
        val baseBottomPad = resources.getDimensionPixelSize(R.dimen.mobile_cache_list_bottom_padding)
        val baseFabMargin = resources.getDimensionPixelSize(R.dimen.mobile_cache_fab_bottom_margin)
        ViewCompat.setOnApplyWindowInsetsListener(binding.vodCacheDetailRoot) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            binding.vodCacheDetailContent.setPadding(
                basePadding + safe.left,
                dp(8) + safe.top,
                basePadding + safe.right,
                baseBottomPad + safe.bottom,
            )
            (binding.btnVodCacheClear.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.bottomMargin = baseFabMargin + safe.bottom
                binding.btnVodCacheClear.layoutParams = lp
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.vodCacheDetailRoot)
    }

    private fun refreshDetail() {
        ioExecutor.execute {
            val snap = runCatching { VodMediaCache.getInstance(this).queryBreakdownSnapshot() }
                .getOrDefault(VodCacheBreakdownSnapshot(0L, 0L, 0L, selectedLimitBytes, emptyList()))
            if (isFinishing || isDestroyed) return@execute
            binding.vodCacheDetailRoot.post {
                if (isFinishing || isDestroyed) return@post
                currentSnapshot = snap
                renderDetail(snap)
            }
        }
    }

    private fun renderDetail(snap: VodCacheBreakdownSnapshot) {
        binding.vodCacheUsedBytes.text = VodCacheSettingsUi.formatSpace(snap.totalBytes)
        binding.vodCacheLimitText.text = "| ${VodCacheSettingsUi.formatSpace(selectedLimitBytes)}"

        binding.vodCacheDetailBar.setData(
            segments = listOf(
                CacheUsageBarView.Segment(snap.activeBytes, R.color.mobile_cache_bar_vod_active),
                CacheUsageBarView.Segment(snap.reclaimableBytes, R.color.mobile_cache_bar_vod),
            ),
            totalCapacityBytes = selectedLimitBytes,
        )

        binding.vodCacheStatusLine.text = when {
            snap.totalBytes > selectedLimitBytes -> getString(R.string.mobile_cache_vod_status_over_limit)
            snap.activeBytes > 0L -> getString(
                R.string.mobile_cache_vod_status_with_active,
                VodCacheSettingsUi.formatSpace(snap.reclaimableBytes),
                VodCacheSettingsUi.formatSpace(snap.activeBytes),
            )
            else -> getString(R.string.mobile_cache_vod_status_all_reclaimable)
        }

        renderLimitChips()
        renderSources(snap.sources)

        val canClear = !busy && snap.reclaimableBytes > 0L
        binding.btnVodCacheClear.isEnabled = canClear
        binding.btnVodCacheClear.alpha = if (canClear) 1f else 0.4f
    }

    private fun renderLimitChips() {
        val card = binding.vodCacheLimitCard
        card.removeAllViews()
        val options = listOf(
            PlayerUiPreferences.MOBILE_VOD_CACHE_QUOTA_OPTIONS[0] to R.string.mobile_cache_vod_limit_256,
            PlayerUiPreferences.MOBILE_VOD_CACHE_QUOTA_OPTIONS[1] to R.string.mobile_cache_vod_limit_384,
            PlayerUiPreferences.MOBILE_VOD_CACHE_QUOTA_OPTIONS[2] to R.string.mobile_cache_vod_limit_512,
            PlayerUiPreferences.MOBILE_VOD_CACHE_QUOTA_OPTIONS[3] to R.string.mobile_cache_vod_limit_1024,
        )
        options.forEachIndexed { idx, (bytes, labelRes) ->
            val selected = bytes == selectedLimitBytes
            val chip = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                    if (idx > 0) marginStart = dp(8)
                }
                gravity = Gravity.CENTER
                text = getString(labelRes)
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MobileVodCacheDetailActivity, R.color.mobile_text_primary))
                setBackgroundResource(
                    if (selected) R.drawable.bg_cache_limit_chip_selected else R.drawable.bg_cache_limit_chip,
                )
                isClickable = true
                isFocusable = true
                setOnClickListener { if (!busy) onSelectLimit(bytes) }
            }
            card.addView(chip)
        }
    }

    private fun onSelectLimit(newLimitBytes: Long) {
        if (newLimitBytes == selectedLimitBytes) return
        val snap = currentSnapshot
        if (snap != null && newLimitBytes < snap.totalBytes) {
            MobileAppDialogs.showConfirm(
                context = this,
                title = getString(R.string.mobile_cache_vod_trim_dialog_title),
                message = getString(R.string.mobile_cache_vod_trim_dialog_msg),
                positiveLabel = getString(R.string.mobile_settings_vod_cache_clear),
                negativeLabel = getString(R.string.vod_settings_cancel),
                destructive = true,
            ) { applyNewLimitAndTrim(newLimitBytes) }
        } else {
            selectedLimitBytes = newLimitBytes
            PlayerUiPreferences.setVodMediaCacheMaxBytes(this, newLimitBytes)
            snap?.let(::renderDetail)
            Toast.makeText(this, R.string.mobile_cache_vod_limit_updated, Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyNewLimitAndTrim(newLimitBytes: Long) {
        if (busy) return
        busy = true
        selectedLimitBytes = newLimitBytes
        PlayerUiPreferences.setVodMediaCacheMaxBytes(this, newLimitBytes)
        ioExecutor.execute {
            val freed = runCatching {
                VodMediaCache.getInstance(this).trimUnusedResourcesToMaxBytes(newLimitBytes)
            }.getOrDefault(0L)
            val updated = runCatching { VodMediaCache.getInstance(this).queryBreakdownSnapshot() }
                .getOrDefault(VodCacheBreakdownSnapshot(0L, 0L, 0L, newLimitBytes, emptyList()))
            if (isFinishing || isDestroyed) return@execute
            binding.vodCacheDetailRoot.post {
                if (isFinishing || isDestroyed) return@post
                busy = false
                currentSnapshot = updated
                renderDetail(updated)
                Toast.makeText(
                    this,
                    getString(R.string.mobile_cache_cleared_bytes, VodCacheSettingsUi.formatSpace(freed)),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun renderSources(sources: List<VodCacheSourceStats>) {
        val card = binding.vodCacheSourcesCard
        card.removeAllViews()
        if (sources.isEmpty()) {
            card.addView(
                TextView(this).apply {
                    text = getString(R.string.mobile_cache_vod_sources_empty)
                    setTextColor(ContextCompat.getColor(this@MobileVodCacheDetailActivity, R.color.mobile_text_secondary))
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setPadding(dp(16), dp(24), dp(16), dp(24))
                },
            )
            return
        }
        sources.forEachIndexed { idx, source ->
            val row = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                isClickable = true
                isFocusable = true
                setOnClickListener { if (!busy) onSourceClicked(source) }
            }
            val leftCol = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                orientation = LinearLayout.VERTICAL
            }
            leftCol.addView(
                TextView(this).apply {
                    text = source.displayName
                    setTextColor(ContextCompat.getColor(this@MobileVodCacheDetailActivity, R.color.mobile_text_primary))
                    textSize = 15f
                },
            )
            if (source.activeBytes > 0L) {
                leftCol.addView(
                    TextView(this).apply {
                        text = getString(
                            R.string.mobile_cache_vod_source_active_sub,
                            VodCacheSettingsUi.formatSpace(source.activeBytes),
                        )
                        setTextColor(ContextCompat.getColor(this@MobileVodCacheDetailActivity, R.color.mobile_text_secondary))
                        textSize = 12f
                    },
                )
            }
            val rightVal = TextView(this).apply {
                text = VodCacheSettingsUi.formatSpace(source.totalBytes)
                setTextColor(ContextCompat.getColor(this@MobileVodCacheDetailActivity, R.color.mobile_text_secondary))
                textSize = 14f
            }
            row.addView(leftCol)
            row.addView(rightVal)
            card.addView(row)
            if (idx < sources.lastIndex) {
                card.addView(
                    View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                            marginStart = dp(16)
                            marginEnd = dp(16)
                        }
                        setBackgroundColor(ContextCompat.getColor(this@MobileVodCacheDetailActivity, R.color.mobile_cache_divider))
                    },
                )
            }
        }
    }

    private fun onSourceClicked(source: VodCacheSourceStats) {
        if (source.reclaimableBytes <= 0L) {
            Toast.makeText(this, R.string.mobile_cache_vod_source_no_reclaimable, Toast.LENGTH_SHORT).show()
            return
        }
        MobileAppDialogs.showConfirm(
            context = this,
            title = source.displayName,
            message = getString(R.string.mobile_cache_vod_source_clear_dialog_msg, source.displayName),
            positiveLabel = getString(R.string.mobile_settings_vod_cache_clear),
            negativeLabel = getString(R.string.vod_settings_cancel),
            destructive = true,
        ) { clearSingleSource(source.siteKey) }
    }

    private fun clearSingleSource(siteKey: String) {
        if (busy) return
        busy = true
        ioExecutor.execute {
            val freed = runCatching {
                VodMediaCache.getInstance(this).clearUnusedResourcesBySource(siteKey)
            }.getOrDefault(0L)
            val updated = runCatching { VodMediaCache.getInstance(this).queryBreakdownSnapshot() }
                .getOrDefault(VodCacheBreakdownSnapshot(0L, 0L, 0L, selectedLimitBytes, emptyList()))
            if (isFinishing || isDestroyed) return@execute
            binding.vodCacheDetailRoot.post {
                if (isFinishing || isDestroyed) return@post
                busy = false
                currentSnapshot = updated
                renderDetail(updated)
                Toast.makeText(
                    this,
                    getString(R.string.mobile_cache_cleared_bytes, VodCacheSettingsUi.formatSpace(freed)),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun confirmClearAllVod() {
        val snap = currentSnapshot ?: return
        if (snap.reclaimableBytes <= 0L || busy) return
        MobileAppDialogs.showConfirm(
            context = this,
            title = getString(R.string.mobile_settings_vod_cache_dialog_title),
            message = getString(R.string.mobile_settings_vod_cache_dialog_message),
            positiveLabel = getString(R.string.mobile_settings_vod_cache_clear),
            negativeLabel = getString(R.string.vod_settings_cancel),
            destructive = true,
        ) {
            if (busy) return@showConfirm
            busy = true
            ioExecutor.execute {
                val result = runCatching { VodMediaCache.getInstance(this).clearUnusedResources() }
                val updated = runCatching { VodMediaCache.getInstance(this).queryBreakdownSnapshot() }
                    .getOrDefault(VodCacheBreakdownSnapshot(0L, 0L, 0L, selectedLimitBytes, emptyList()))
                if (isFinishing || isDestroyed) return@execute
                binding.vodCacheDetailRoot.post {
                    if (isFinishing || isDestroyed) return@post
                    busy = false
                    currentSnapshot = updated
                    renderDetail(updated)
                    val freed = result.getOrNull()?.clearedBytes ?: 0L
                    Toast.makeText(
                        this,
                        getString(R.string.mobile_cache_cleared_bytes, VodCacheSettingsUi.formatSpace(freed)),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, MobileVodCacheDetailActivity::class.java)
    }
}
