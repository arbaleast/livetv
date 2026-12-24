package com.livetv.android.ui.vod

import android.app.Activity
import android.app.Dialog
import android.os.Build
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.RequiresApi
import com.livetv.android.R
import com.livetv.android.domain.vod.ui.VodUpNextCountdownPolicy
import com.livetv.android.domain.vod.ui.VodUpNextSurfaceMode
import java.util.function.Consumer
import kotlin.math.roundToInt

/**
 * 点播片尾「下一集」毛玻璃子窗口宿主（面向 SurfaceView 安全实现）。
 *
 * - API 31+ 且系统开启跨窗口模糊时，通过非模态/非抢焦子窗口启用 SurfaceFlinger 硬件实时高斯模糊
 *   (`window.setBackgroundBlurRadius`)，无需将 PlayerView 降级为 TextureView。
 * - API < 31 或系统关闭模糊（省电模式/开发者开关）时，自动降级为高质感半透明深灰胶囊。
 * - 严格绑定宿主 Activity 生命周期：onPause/onStop/PiP 立即隐藏，onDestroy 销毁并反注册监听，
 *   防止 WindowLeaked 与跨应用残留。
 */
class VodUpNextOverlayHost(
    private val activity: Activity,
    private val onAdvanceClick: () -> Unit,
    private val onDismissClick: () -> Unit,
) {
    private val dialog: Dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
    private val rootView: View
    private val headerView: TextView
    private val titleView: TextView
    private val dismissView: TextView
    private val progressView: ProgressBar

    private val blurRadiusPx: Int = (BLUR_RADIUS_DP * activity.resources.displayMetrics.density).roundToInt()
    private var blurListener: Consumer<Boolean>? = null
    private var currentSurfaceMode: VodUpNextSurfaceMode = VodUpNextSurfaceMode.TRANSLUCENT_FALLBACK
    private var lastBottomMarginPx: Int = -1
    private var lastEndMarginPx: Int = -1
    private var destroyed: Boolean = false

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(false)
        dialog.setCanceledOnTouchOutside(false)

        rootView = LayoutInflater.from(activity).inflate(R.layout.view_vod_up_next_capsule, null, false)
        // 背景由 Dialog Window 承载，确保 API 31+ setBackgroundBlurRadius 按 14dp 圆角轮廓精准裁剪且不叠加双层底色
        rootView.background = null
        headerView = rootView.findViewById(R.id.vodUpNextHeader)
        titleView = rootView.findViewById(R.id.vodUpNextTitle)
        dismissView = rootView.findViewById(R.id.vodUpNextDismiss)
        progressView = rootView.findViewById(R.id.vodUpNextProgress)

        rootView.setOnClickListener { onAdvanceClick() }
        dismissView.setOnClickListener { onDismissClick() }

        dialog.setContentView(rootView)
        configureWindow()
        registerBlurListenerIfSupported()
    }

    val isShowing: Boolean
        get() = !destroyed && dialog.isShowing

    fun update(
        visible: Boolean,
        headerText: String,
        titleText: String,
        showProgress: Boolean,
        progress: Float,
        bottomMarginPx: Int,
        endMarginPx: Int,
    ) {
        if (destroyed || activity.isFinishing || activity.isDestroyed) {
            hideImmediately()
            return
        }
        if (!visible) {
            hideImmediately()
            return
        }
        if (activity.window?.decorView?.windowToken == null) {
            return
        }

        headerView.text = headerText
        titleView.text = titleText
        if (showProgress) {
            progressView.visibility = View.VISIBLE
            progressView.progress = (progress * 1000f).toInt().coerceIn(0, 1000)
        } else {
            progressView.visibility = View.GONE
            progressView.progress = 0
        }

        updateWindowPosition(bottomMarginPx = bottomMarginPx, endMarginPx = endMarginPx)

        if (!dialog.isShowing) {
            runCatching { dialog.show() }
        }
    }

    fun hideImmediately() {
        if (dialog.isShowing) {
            runCatching { dialog.dismiss() }
        }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        unregisterBlurListenerIfSupported()
        hideImmediately()
    }

    private fun configureWindow() {
        val window = dialog.window ?: return
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        )
        window.setDimAmount(0f)
        val lp = window.attributes
        lp.gravity = Gravity.BOTTOM or Gravity.END
        lp.width = WindowManager.LayoutParams.WRAP_CONTENT
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
        window.attributes = lp

        val initialBlurEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            isCrossWindowBlurEnabledApi31()
        applySurfaceMode(
            VodUpNextCountdownPolicy.selectSurfaceMode(
                sdkInt = Build.VERSION.SDK_INT,
                crossWindowBlurEnabled = initialBlurEnabled,
            ),
        )
    }

    private fun updateWindowPosition(bottomMarginPx: Int, endMarginPx: Int) {
        val clampedBottom = bottomMarginPx.coerceAtLeast(0)
        val clampedEnd = endMarginPx.coerceAtLeast(0)
        if (clampedBottom == lastBottomMarginPx && clampedEnd == lastEndMarginPx) return
        lastBottomMarginPx = clampedBottom
        lastEndMarginPx = clampedEnd
        val window = dialog.window ?: return
        val lp = window.attributes
        lp.gravity = Gravity.BOTTOM or Gravity.END
        lp.x = clampedEnd
        lp.y = clampedBottom
        window.attributes = lp
    }

    private fun applySurfaceMode(mode: VodUpNextSurfaceMode) {
        currentSurfaceMode = mode
        val window = dialog.window ?: return
        when (mode) {
            VodUpNextSurfaceMode.HARDWARE_BLUR -> {
                window.setBackgroundDrawableResource(R.drawable.bg_vod_up_next_glass_blur)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setBackgroundBlurRadiusApi31(window, blurRadiusPx)
                }
            }
            VodUpNextSurfaceMode.TRANSLUCENT_FALLBACK -> {
                window.setBackgroundDrawableResource(R.drawable.bg_vod_up_next_glass_fallback)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setBackgroundBlurRadiusApi31(window, 0)
                }
            }
        }
    }

    private fun registerBlurListenerIfSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        registerBlurListenerApi31()
    }

    private fun unregisterBlurListenerIfSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        unregisterBlurListenerApi31()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun isCrossWindowBlurEnabledApi31(): Boolean =
        runCatching { activity.windowManager.isCrossWindowBlurEnabled }.getOrDefault(false)

    @RequiresApi(Build.VERSION_CODES.S)
    private fun setBackgroundBlurRadiusApi31(window: Window, radiusPx: Int) {
        runCatching { window.setBackgroundBlurRadius(radiusPx) }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerBlurListenerApi31() {
        val listener = Consumer<Boolean> { enabled ->
            if (destroyed) return@Consumer
            applySurfaceMode(
                VodUpNextCountdownPolicy.selectSurfaceMode(
                    sdkInt = Build.VERSION.SDK_INT,
                    crossWindowBlurEnabled = enabled,
                ),
            )
        }
        blurListener = listener
        runCatching { activity.windowManager.addCrossWindowBlurEnabledListener(listener) }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun unregisterBlurListenerApi31() {
        val listener = blurListener ?: return
        blurListener = null
        runCatching { activity.windowManager.removeCrossWindowBlurEnabledListener(listener) }
    }

    companion object {
        private const val BLUR_RADIUS_DP = 22f
    }
}
