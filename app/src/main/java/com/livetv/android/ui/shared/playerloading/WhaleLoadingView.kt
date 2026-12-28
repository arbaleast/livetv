package com.livetv.android.ui.shared.playerloading

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.livetv.android.R
import com.livetv.android.ui.shared.PlayerUiPreferences
import kotlin.math.roundToInt

/**
 * 全端通用的大肥鱼加载视图。
 *
 * 对外以 [submit] / [hide] / [cancelNow] 统一承载加载状态，内置防闪烁、容器尺寸分档、
 * 动图异步降采样解码、透明圆角裁切与生命周期停帧；触摸与遥控器事件完全穿透。
 */
class WhaleLoadingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val density = resources.displayMetrics.density
    private val contentColumn: LinearLayout
    private val medallion: FrameLayout
    private val rigView: WhaleRigView
    private val spinner: ProgressBar
    private val captionView: TextView
    private val scheduler = AndroidPlayerLoadingScheduler()
    private val debounce = PlayerLoadingDebounceController(
        scheduler = scheduler,
        onRender = { request -> apply(request) },
    )

    private var variant: LoadingVisualVariant = LoadingVisualVariant.AUTO
    private var forcedTier: LoadingVisualTier? = null
    private var appliedTier: LoadingVisualTier? = null
    private var styleOverride: LoadingStyle? = null
    private var characterStyleOverride: LoadingCharacterStyle? = null
    private var appliedCharacterStyle: LoadingCharacterStyle? = null
    private var backgroundLit = false
    private var appliedBackgroundLit = false
    private var activeKey: String? = null
    private var decodeGeneration = 0
    private var lastAppliedRequest: PlayerLoadingRequest? = null
    private var contentBottomMarginPx: Int? = null
    private var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var released = false

    private val currentTier: LoadingVisualTier
        get() = appliedTier ?: LoadingVisualTier.FULL

    init {
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        setOnTouchListener { _, _ -> false }
        setOnKeyListener { _, _, _ -> false }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE

        rigView = WhaleRigView(context).apply {
            visibility = View.GONE
        }
        medallion = FrameLayout(context).apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    if (view.width <= 0 || view.height <= 0) {
                        outline.setEmpty()
                        return
                    }
                    outline.setRoundRect(
                        0,
                        0,
                        view.width,
                        view.height,
                        dpFloat(currentTier.cornerRadiusDp),
                    )
                }
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            addView(
                rigView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        spinner = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            indeterminateTintList = ColorStateList.valueOf(
                ContextCompat.getColor(context, R.color.palette_text_white),
            )
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
        }
        captionView = TextView(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.palette_text_white_b3))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
        }
        contentColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
            addView(
                medallion,
                LinearLayout.LayoutParams(
                    dp(LoadingVisualTier.FULL.whaleSizeDp),
                    dp(LoadingVisualTier.FULL.whaleSizeDp),
                ),
            )
            addView(
                captionView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        addView(
            contentColumn,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        addView(
            spinner,
            LayoutParams(dp(20), dp(20), Gravity.CENTER),
        )
    }

    /** 提交加载请求；起播与切台立即展示，播中缓冲按内置防抖延迟确认。 */
    fun submit(request: PlayerLoadingRequest) {
        if (released) return
        debounce.request(request)
    }

    /**
     * 将动图文案列水平居中并锚定到进度条上方；传 null 恢复垂直居中。
     *
     * 仅在主线程调用，参数单位为像素，避免在绘制热路径重复触发布局。
     */
    fun setContentAnchor(bottomMarginPx: Int?) {
        if (released) return
        if (contentBottomMarginPx == bottomMarginPx) return
        contentBottomMarginPx = bottomMarginPx
        applyContentAnchor()
    }

    private fun applyContentAnchor() {
        val lp = contentColumn.layoutParams as LayoutParams
        val gravity = if (contentBottomMarginPx == null) {
            Gravity.CENTER
        } else {
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }
        val bottomMargin = contentBottomMarginPx ?: 0
        if (lp.gravity == gravity && lp.bottomMargin == bottomMargin) return
        lp.gravity = gravity
        lp.bottomMargin = bottomMargin
        contentColumn.layoutParams = lp
    }

    /** 结束加载态，遵守最短展示窗口，避免瞬时抖动闪烁。 */
    fun hide() {
        if (released) return
        debounce.clear()
    }

    /** 立即撤销所有延迟任务并卸载画面，供退后台与销毁调用。 */
    fun cancelNow() {
        debounce.cancel()
        stopAnimation()
        releaseRigAssets()
    }

    /** 指定设备档位；`AUTO` 按系统界面模式推导 TV 与手机。 */
    fun setVariant(variant: LoadingVisualVariant) {
        if (released || this.variant == variant) return
        this.variant = variant
        appliedTier = null
        activeKey = null
        stopAnimation()
        recomputeTier()
        lastAppliedRequest?.let { apply(it) }
    }

    /** 固定视觉档位；用于已确认处于全屏的独立浮层，为空时恢复按容器尺寸分档。 */
    fun setTierOverride(tier: LoadingVisualTier?) {
        if (released || this.forcedTier == tier) return
        this.forcedTier = tier
        appliedTier = null
        activeKey = null
        stopAnimation()
        recomputeTier()
        lastAppliedRequest?.let { apply(it) }
    }

    /** 覆盖视觉样式；为空时跟随请求中的 [LoadingStyle]。 */
    fun setStyle(style: LoadingStyle?) {
        if (released || this.styleOverride == style) return
        this.styleOverride = style
        activeKey = null
        stopAnimation()
        lastAppliedRequest?.let { apply(it) }
    }

    /** 覆盖角色风格；为空时跟随 [PlayerUiPreferences] 中的双端共享偏好。 */
    fun setCharacterStyle(style: LoadingCharacterStyle?) {
        if (released || this.characterStyleOverride == style) return
        this.characterStyleOverride = style
        activeKey = null
        stopAnimation()
        lastAppliedRequest?.let { apply(it) }
    }

    /** 当前档位动图边长（dp），供宿主约束左下角日志宽度。 */
    fun currentWhaleSizeDp(): Int = currentTier.whaleSizeDp

    /** 释放全部动画回调、待执行任务与布局监听。 */
    fun release() {
        if (released) return
        released = true
        layoutListener?.let { viewTreeObserver.removeOnGlobalLayoutListener(it) }
        layoutListener = null
        cancelNow()
    }

    private fun apply(request: PlayerLoadingRequest?) {
        if (released) return
        lastAppliedRequest = request
        if (request == null) {
            stopAnimation()
            captionView.text = ""
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE
        val previousTier = appliedTier
        recomputeTier()
        val lit = request.backgroundLit && currentTier != LoadingVisualTier.PIP
        backgroundLit = lit
        val caption = request.primaryText.ifBlank { context.getString(R.string.player_loading_whale) }
        if (captionView.text?.toString() != caption) captionView.text = caption
        if (previousTier != appliedTier || appliedBackgroundLit != lit) {
            appliedBackgroundLit = lit
            applySizing()
            applyCaptionTier()
            applyMedallionBackground()
        }

        if (appliedTier == LoadingVisualTier.PIP) {
            stopAnimation()
            releaseRigAssets()
            medallion.visibility = View.GONE
            captionView.visibility = View.VISIBLE
            return
        }
        medallion.visibility = View.VISIBLE
        captionView.visibility = View.VISIBLE

        val style = styleOverride ?: request.style
        val characterStyle = characterStyleOverride ?: PlayerUiPreferences.getLoadingCharacterStyle(context)
        appliedCharacterStyle = characterStyle
        val spinnerFallback = style == LoadingStyle.MINIMAL_SPINNER ||
            AnimatedLoadingDrawableFactory.isLowRamDevice(context)
        val key = "${style.name}|${characterStyle.name}|${currentTier.name}|$backgroundLit"
        // 高频 submit（网速、切台文案）只刷新文案；档位与角色风格未变时不重新解码或重置姿态。
        if (activeKey == key) {
            if (spinnerFallback) return
            if (rigView.hasAssets() && rigView.characterStyle() == characterStyle) {
                showRig()
                rigView.play()
                return
            }
            if (spinner.visibility == View.VISIBLE) return
        }
        stopAnimation()
        activeKey = key
        if (spinnerFallback) {
            releaseRigAssets()
            showSpinner()
            return
        }
        if (rigView.hasAssets() && rigView.characterStyle() == characterStyle) {
            showRig()
            rigView.play()
            return
        }
        val generation = ++decodeGeneration
        showSpinner()
        AnimatedLoadingDrawableFactory.decodeRigAsync(context, characterStyle) { bitmaps ->
            if (released || generation != decodeGeneration || activeKey != key || visibility != View.VISIBLE) {
                bitmaps?.recycle()
                return@decodeRigAsync
            }
            if (bitmaps == null) {
                activeKey = null
                releaseRigAssets()
                showSpinner()
                return@decodeRigAsync
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                bindAndPlayRig(bitmaps, key, generation)
            } else {
                post { bindAndPlayRig(bitmaps, key, generation) }
            }
        }
    }

    private fun bindAndPlayRig(bitmaps: WhaleRigBitmaps, key: String, generation: Int) {
        if (released || generation != decodeGeneration || activeKey != key || visibility != View.VISIBLE) {
            bitmaps.recycle()
            return
        }
        rigView.setAssets(bitmaps)
        showRig()
        rigView.play()
    }

    /** 停止骨架播放并递增解码代次，避免后台常驻帧调度与过期回调落地。 */
    fun stopAnimation() {
        decodeGeneration++
        activeKey = null
        rigView.stop()
        rigView.visibility = View.GONE
        spinner.isIndeterminate = false
        spinner.visibility = View.GONE
    }

    private fun releaseRigAssets() {
        rigView.stop()
        rigView.setAssets(null)
        rigView.visibility = View.GONE
    }

    private fun showSpinner() {
        rigView.visibility = View.GONE
        spinner.isIndeterminate = true
        spinner.visibility = View.VISIBLE
    }

    private fun showRig() {
        spinner.isIndeterminate = false
        spinner.visibility = View.GONE
        rigView.visibility = View.VISIBLE
    }

    private fun pauseActiveVisual() {
        rigView.pause()
    }

    private fun resumeActiveVisualIfVisible() {
        if (released || visibility != View.VISIBLE || !isShown) return
        if (rigView.visibility == View.VISIBLE && rigView.hasAssets()) rigView.play()
    }

    private fun recomputeTier() {
        if (width <= 0 || height <= 0) return
        val resolvedVariant = when (variant) {
            LoadingVisualVariant.AUTO -> if (isTelevisionUiMode()) LoadingVisualVariant.TV else LoadingVisualVariant.PHONE
            else -> variant
        }
        val next = resolveLoadingVisualTier(height / density, width / density, resolvedVariant)
        val nextTier = forcedTier ?: next
        if (appliedTier == nextTier) return
        appliedTier = nextTier
        activeKey = null
        applySizing()
        applyCaptionTier()
        applyMedallionBackground()
    }

    private fun isTelevisionUiMode(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION

    private fun applySizing() {
        val medallionLp = medallion.layoutParams as ViewGroup.MarginLayoutParams
        val size = dp(currentTier.whaleSizeDp)
        medallionLp.width = size
        medallionLp.height = size
        medallion.layoutParams = medallionLp
        medallion.invalidateOutline()

        val spinnerLp = spinner.layoutParams as ViewGroup.MarginLayoutParams
        spinnerLp.width = dp(SPINNER_SIZE_DP)
        spinnerLp.height = dp(SPINNER_SIZE_DP)
        spinner.layoutParams = spinnerLp
    }

    private fun applyCaptionTier() {
        captionView.textSize = currentTier.captionSizeSp
        (captionView.layoutParams as ViewGroup.MarginLayoutParams).topMargin =
            if (currentTier == LoadingVisualTier.PIP) 0 else dp(currentTier.gapDp)
    }

    private fun applyMedallionBackground() {
        if (!backgroundLit || appliedTier == LoadingVisualTier.PIP) {
            medallion.background = null
            medallion.elevation = 0f
            return
        }
        (ContextCompat.getDrawable(context, R.drawable.bg_player_loading_medallion)?.mutate() as? GradientDrawable)?.apply {
            cornerRadius = dpFloat(currentTier.cornerRadiusDp)
            medallion.background = this
        }
        medallion.elevation = 0f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeTier()
        lastAppliedRequest?.let { apply(it) }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        layoutListener = ViewTreeObserver.OnGlobalLayoutListener { recomputeTier() }
        viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
        // 设置弹窗写入偏好后，复用的加载层重新挂载时同步最新角色风格。
        val request = lastAppliedRequest
        if (characterStyleOverride == null && request != null &&
            appliedCharacterStyle != PlayerUiPreferences.getLoadingCharacterStyle(context)
        ) {
            apply(request)
        }
        resumeActiveVisualIfVisible()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this) {
            if (visibility != View.VISIBLE) {
                pauseActiveVisual()
            } else {
                resumeActiveVisualIfVisible()
            }
            return
        }
        if (visibility == View.VISIBLE) {
            resumeActiveVisualIfVisible()
        } else {
            pauseActiveVisual()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE) {
            resumeActiveVisualIfVisible()
        } else {
            pauseActiveVisual()
        }
    }

    override fun onDetachedFromWindow() {
        layoutListener?.let { viewTreeObserver.removeOnGlobalLayoutListener(it) }
        layoutListener = null
        cancelNow()
        super.onDetachedFromWindow()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean = false

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private fun dpFloat(value: Float): Float = value * density

    private companion object {
        const val SPINNER_SIZE_DP = 20
    }
}
