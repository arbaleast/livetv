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
import com.livetv.android.databinding.ActivityVodCatalogBinding
import com.livetv.android.domain.vod.ui.VodEntryVisibility
import com.livetv.android.domain.vod.ui.VodEntryVisibilityPolicy

/**
 * L1 独立分类浏览页（保留作 TV 主浏览页与深度链接兼容入口）。
 *
 * 目录分页与渲染逻辑全部委托给 [VodCatalogPaneController]，与 `MobileMainActivity`
 * 单宿主水平分页保持一致的视觉与行为。
 */
class VodCatalogActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodCatalogBinding
    private var paneController: VodCatalogPaneController? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val optIn = intent.getBooleanExtra(EXTRA_VOD_OPT_IN, false)
        if (VodEntryVisibilityPolicy.resolve(VodHostWiring.enabledSiteKeys().isNotEmpty(), optIn)
            == VodEntryVisibility.HIDDEN
        ) {
            finish()
            return
        }
        binding = ActivityVodCatalogBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyImmersiveSystemBars()

        val controller = VodCatalogPaneController(
            hostActivity = this,
            binding = binding.vodCatalogPane,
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
        /** 受控显式开关：默认关闭，真机实播验收时由调试启动器显式打开。 */
        const val EXTRA_VOD_OPT_IN = "com.livetv.android.ui.vod.OPT_IN"
        private const val STATE_CATEGORY_ID = "state_category_id"

        fun createIntent(context: Context, optIn: Boolean): Intent =
            Intent(context, VodCatalogActivity::class.java).putExtra(EXTRA_VOD_OPT_IN, optIn)
    }
}
