package com.livetv.android.ui.vod

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.livetv.android.R
import com.livetv.android.data.vod.VodDiscoveryEntryState
import com.livetv.android.databinding.ActivityVodCatalogBinding

/**
 * L1 独立分类浏览页（保留作 TV 主浏览页与深度链接兼容入口）。
 *
 * 目录分页与渲染逻辑全部委托给 [VodCatalogPaneController]，与 `MobileMainActivity`
 * 单宿主水平分页保持一致的视觉与行为。
 */
class VodCatalogActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodCatalogBinding
    private var paneController: VodCatalogPaneController? = null

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (VodHostWiring.resolveEntryState(this, isOnline = true) == VodDiscoveryEntryState.HIDDEN_UNCONFIGURED) {
            finish()
            return
        }
        binding = ActivityVodCatalogBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyImmersiveSystemBars()

        val controller = VodCatalogPaneController(
            hostActivity = this,
            binding = SharedVodCatalogPaneViews(binding.vodCatalogPane),
            initialCategoryId = savedInstanceState?.getString(STATE_CATEGORY_ID),
            showTopScrim = false,
        )
        paneController = controller
        applyEdgeToEdgeInsets(controller)

        binding.vodTabLive.setOnClickListener { returnToLiveHome() }
        binding.vodCatalogSearch.setOnClickListener {
            startActivity(VodSearchActivity.createIntent(this))
        }
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = returnToLiveHome()
            },
        )
        controller.attachAndLoad()
        window.decorView.post {
            com.livetv.android.media.VodMediaCache.warmUpAsync(this)
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveSystemBars()
    }

    override fun onStart() {
        super.onStart()
        // 对齐 MobileMainActivity：从 L2 返回后补齐点击进详情时被取消的可见海报。
        paneController?.resumeVisiblePosterLoads()
    }

    override fun onStop() {
        paneController?.pausePosterLoads(keepUrl = null)
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveSystemBars()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        paneController?.selectedCategoryId?.let { outState.putString(STATE_CATEGORY_ID, it) }
    }

    private fun applyImmersiveSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
    }

    private fun returnToLiveHome() {
        finish()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun applyEdgeToEdgeInsets(controller: VodCatalogPaneController) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val topBreathingPx = resources.getDimensionPixelSize(R.dimen.mobile_home_top_header_breathing)
        ViewCompat.setOnApplyWindowInsetsListener(binding.vodCatalogRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            binding.vodCatalogContent.setPadding(bars.left, bars.top + topBreathingPx, bars.right, 0)
            controller.applyInsets(
                safeLeftPx = 0,
                safeTopPx = 0,
                safeRightPx = 0,
                safeBottomPx = bars.bottom,
                headerTotalHeightPx = 0,
            )
            insets
        }
        ViewCompat.requestApplyInsets(binding.vodCatalogRoot)
    }

    override fun onDestroy() {
        paneController?.release()
        paneController = null
        super.onDestroy()
    }

    companion object {
        private const val STATE_CATEGORY_ID = "state_category_id"

        fun createIntent(context: Context): Intent =
            Intent(context, VodCatalogActivity::class.java)
    }
}
