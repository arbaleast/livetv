package com.livetv.android.ui.mobile

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.livetv.android.R
import com.livetv.android.data.cache.AppCacheManager
import com.livetv.android.data.cache.AppCacheOverviewSnapshot
import com.livetv.android.databinding.ActivityMobileCacheManagementBinding
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * 设置 → 缓存管理（一级总览页）：展示三类真实自有缓存占比与安全清理入口。
 * 绝不展示 384 MB 配额分母，绝不触碰 `updates/` 等硬排除目录。
 */
class MobileCacheManagementActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMobileCacheManagementBinding
    private lateinit var cacheManager: AppCacheManager
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "livetv-cache-mgmt-io").apply { isDaemon = true }
    }

    private var currentSnapshot: AppCacheOverviewSnapshot? = null
    private var busy: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMobileCacheManagementBinding.inflate(layoutInflater)
        setContentView(binding.root)
        cacheManager = AppCacheManager(this)

        binding.btnCacheMgmtBack.setOnClickListener { finish() }
        binding.btnCacheMgmtClearAll.setOnClickListener { confirmClearAll() }
        applyEdgeToEdgeInsets()
    }

    override fun onResume() {
        super.onResume()
        refreshOverview()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        val basePadding = dp(16)
        val baseBottomPad = resources.getDimensionPixelSize(R.dimen.mobile_cache_list_bottom_padding)
        val baseFabMargin = resources.getDimensionPixelSize(R.dimen.mobile_cache_fab_bottom_margin)
        ViewCompat.setOnApplyWindowInsetsListener(binding.cacheMgmtRoot) { _, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            binding.cacheMgmtContent.setPadding(
                basePadding + safe.left,
                dp(8) + safe.top,
                basePadding + safe.right,
                baseBottomPad + safe.bottom,
            )
            (binding.btnCacheMgmtClearAll.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                lp.bottomMargin = baseFabMargin + safe.bottom
                binding.btnCacheMgmtClearAll.layoutParams = lp
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.cacheMgmtRoot)
    }

    private fun refreshOverview() {
        ioExecutor.execute {
            val snapshot = cacheManager.queryOverviewSnapshot()
            if (isFinishing || isDestroyed) return@execute
            binding.cacheMgmtRoot.post {
                if (isFinishing || isDestroyed) return@post
                currentSnapshot = snapshot
                renderSnapshot(snapshot)
            }
        }
    }

    private fun renderSnapshot(snapshot: AppCacheOverviewSnapshot) {
        binding.cacheMgmtTotalBytes.text = VodCacheSettingsUi.formatSpace(snapshot.totalBytes)
        if (snapshot.activeBytes > 0L) {
            binding.cacheMgmtActiveHint.text = getString(
                R.string.mobile_cache_active_hint,
                VodCacheSettingsUi.formatSpace(snapshot.activeBytes),
            )
            binding.cacheMgmtActiveHint.visibility = View.VISIBLE
        } else {
            binding.cacheMgmtActiveHint.visibility = View.GONE
        }

        binding.cacheMgmtBar.setData(
            segments = listOf(
                CacheUsageBarView.Segment(snapshot.vodMediaBytes, R.color.mobile_cache_bar_vod),
                CacheUsageBarView.Segment(snapshot.posterAndHeroBytes, R.color.mobile_cache_bar_poster),
                CacheUsageBarView.Segment(snapshot.catalogAndMetadataBytes, R.color.mobile_cache_bar_metadata),
            ),
            totalCapacityBytes = null,
        )

        val card = binding.cacheMgmtCategoriesCard
        card.removeAllViews()
        addCategoryRow(
            card = card,
            dotColorRes = R.color.mobile_cache_bar_vod,
            titleRes = R.string.mobile_cache_cat_vod,
            bytes = snapshot.vodMediaBytes,
            showChevron = true,
            addDivider = true,
            onClick = { startActivity(MobileVodCacheDetailActivity.createIntent(this)) },
        )
        addCategoryRow(
            card = card,
            dotColorRes = R.color.mobile_cache_bar_poster,
            titleRes = R.string.mobile_cache_cat_poster_hero,
            bytes = snapshot.posterAndHeroBytes,
            showChevron = false,
            addDivider = true,
            onClick = { confirmClearCategory(R.string.mobile_cache_cat_poster_hero, R.string.mobile_cache_clear_poster_dialog_msg) { cacheManager.clearPosterAndHero() } },
        )
        addCategoryRow(
            card = card,
            dotColorRes = R.color.mobile_cache_bar_metadata,
            titleRes = R.string.mobile_cache_cat_catalog_meta,
            bytes = snapshot.catalogAndMetadataBytes,
            showChevron = false,
            addDivider = false,
            onClick = { confirmClearCategory(R.string.mobile_cache_cat_catalog_meta, R.string.mobile_cache_clear_catalog_dialog_msg) { cacheManager.clearCatalogAndMetadata() } },
        )

        val canClear = !busy && snapshot.reclaimableBytes > 0L
        binding.btnCacheMgmtClearAll.isEnabled = canClear
        binding.btnCacheMgmtClearAll.alpha = if (canClear) 1f else 0.4f
    }

    private fun addCategoryRow(
        card: LinearLayout,
        @ColorRes dotColorRes: Int,
        @StringRes titleRes: Int,
        bytes: Long,
        showChevron: Boolean,
        addDivider: Boolean,
        onClick: () -> Unit,
    ) {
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
            setOnClickListener { if (!busy) onClick() }
        }
        val dot = View(this).apply {
            val size = resources.getDimensionPixelSize(R.dimen.mobile_cache_dot_size)
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(12) }
            setBackgroundResource(R.drawable.bg_cache_dot)
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@MobileCacheManagementActivity, dotColorRes))
        }
        val title = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            text = getString(titleRes)
            setTextColor(ContextCompat.getColor(this@MobileCacheManagementActivity, R.color.mobile_text_primary))
            textSize = 15f
        }
        val value = TextView(this).apply {
            text = VodCacheSettingsUi.formatSpace(bytes)
            setTextColor(ContextCompat.getColor(this@MobileCacheManagementActivity, R.color.mobile_text_secondary))
            textSize = 14f
        }
        row.addView(dot)
        row.addView(title)
        row.addView(value)
        if (showChevron) {
            row.addView(
                ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(6) }
                    setImageResource(R.drawable.ic_settings_chevron)
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
            )
        }
        card.addView(row)
        if (addDivider) {
            card.addView(
                View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        marginStart = dp(38)
                        marginEnd = dp(16)
                    }
                    setBackgroundColor(ContextCompat.getColor(this@MobileCacheManagementActivity, R.color.mobile_cache_divider))
                },
            )
        }
    }

    private fun confirmClearCategory(@StringRes titleRes: Int, @StringRes msgRes: Int, action: () -> Long) {
        MobileAppDialogs.showConfirm(
            context = this,
            title = getString(titleRes),
            message = getString(msgRes),
            positiveLabel = getString(R.string.mobile_settings_vod_cache_clear),
            negativeLabel = getString(R.string.vod_settings_cancel),
            destructive = true,
        ) { runClearAction(action) }
    }

    private fun confirmClearAll() {
        val snap = currentSnapshot ?: return
        if (snap.reclaimableBytes <= 0L || busy) return
        MobileAppDialogs.showConfirm(
            context = this,
            title = getString(R.string.mobile_cache_clear_all_dialog_title),
            message = getString(R.string.mobile_cache_clear_all_dialog_msg),
            positiveLabel = getString(R.string.mobile_settings_vod_cache_clear),
            negativeLabel = getString(R.string.vod_settings_cancel),
            destructive = true,
        ) { runClearAction { cacheManager.clearAllReclaimable() } }
    }

    private fun runClearAction(action: () -> Long) {
        if (busy) return
        busy = true
        binding.btnCacheMgmtClearAll.isEnabled = false
        binding.btnCacheMgmtClearAll.alpha = 0.4f
        ioExecutor.execute {
            val freed = runCatching(action).getOrDefault(0L)
            val updated = cacheManager.queryOverviewSnapshot()
            if (isFinishing || isDestroyed) return@execute
            binding.cacheMgmtRoot.post {
                if (isFinishing || isDestroyed) return@post
                busy = false
                currentSnapshot = updated
                renderSnapshot(updated)
                Toast.makeText(
                    this,
                    getString(R.string.mobile_cache_cleared_bytes, VodCacheSettingsUi.formatSpace(freed)),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, MobileCacheManagementActivity::class.java)
    }
}
