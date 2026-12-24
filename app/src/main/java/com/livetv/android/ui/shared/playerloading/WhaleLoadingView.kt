package com.livetv.android.ui.shared.playerloading

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.drawable.Animatable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.livetv.android.R
import kotlin.math.roundToInt

/**
 * 全端通用的大肥鱼加载视图。
 *
 * 对外以 [submit] / [hide] / [cancelNow] 统一承载加载状态，内置防闪烁、容器尺寸分档、
 * 动图异步降采样解码、播中圆角衬底与生命周期停帧；触摸与遥控器事件完全穿透。
 */
class WhaleLoadingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val density = resources.displayMetrics.density
    private val medallion: FrameLayout
    private val whaleView: ImageView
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
    private var backgroundLit = false
    private var activeKey: String? = null
    private var decodeGeneration = 0
    private var lastAppliedRequest: PlayerLoadingRequest? = null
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

        whaleView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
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
                whaleView,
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
        addView(
            medallion,
            LayoutParams(dp(LoadingVisualTier.FULL.whaleSizeDp), dp(LoadingVisualTier.FULL.whaleSizeDp), Gravity.CENTER),
        )
        addView(
            spinner,
            LayoutParams(dp(20), dp(20), Gravity.CENTER),
        )
        addView(
            captionView,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            ),
        )
    }

    /** 提交加载请求；起播与切台立即展示，播中缓冲按内置防抖延迟确认。 */
    fun submit(request: PlayerLoadingRequest) {
        if (released) return
        debounce.request(request)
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
        recomputeTier()
        backgroundLit = request.backgroundLit && appliedTier != LoadingVisualTier.PIP
        captionView.text = request.primaryText.ifBlank { context.getString(R.string.player_loading_whale) }
        applySizing()
        applyCaptionTier()
        applyMedallionBackground()

        if (appliedTier == LoadingVisualTier.PIP) {
            stopAnimation()
            medallion.visibility = View.GONE
            captionView.visibility = View.VISIBLE
            return
        }
        medallion.visibility = View.VISIBLE
        captionView.visibility = View.VISIBLE

        val style = styleOverride ?: request.style
        val key = "${style.name}|${currentTier.name}|$backgroundLit|$DRAWABLE_RES_ID"
        if (activeKey == key && (whaleView.drawable != null || spinner.visibility == View.VISIBLE)) {
            (whaleView.drawable as? Animatable)?.takeIf { !it.isRunning }?.start()
            return
        }
        stopAnimation()
        activeKey = key
        if (style == LoadingStyle.MINIMAL_SPINNER || AnimatedLoadingDrawableFactory.isLowRamDevice(context)) {
            showSpinner()
            return
        }
        val generation = ++decodeGeneration
        showSpinner()
        AnimatedLoadingDrawableFactory.decodeAsync(
            context = context,
            style = style,
            targetSizePx = dp(currentTier.whaleSizeDp),
            resId = DRAWABLE_RES_ID,
        ) { drawable ->
            if (released || generation != decodeGeneration || activeKey != key || visibility != View.VISIBLE) {
                (drawable as? Animatable)?.stop()
                drawable?.callback = null
                return@decodeAsync
            }
            if (drawable == null) {
                showSpinner()
                return@decodeAsync
            }
            whaleView.setImageDrawable(drawable)
            whaleView.visibility = View.VISIBLE
            spinner.visibility = View.GONE
            (drawable as? Animatable)?.start()
        }
    }

    /** 停止帧播放并释放动图 Drawable 与动画回调，避免后台常驻帧调度。 */
    fun stopAnimation() {
        decodeGeneration++
        activeKey = null
        whaleView.drawable?.let { existing ->
            (existing as? Animatable)?.stop()
            existing.callback = null
        }
        whaleView.setImageDrawable(null)
        whaleView.visibility = View.GONE
        spinner.isIndeterminate = false
        spinner.visibility = View.GONE
    }

    private fun showSpinner() {
        whaleView.visibility = View.GONE
        spinner.isIndeterminate = true
        spinner.visibility = View.VISIBLE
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
        val medallionLp = medallion.layoutParams as LayoutParams
        val size = dp(currentTier.whaleSizeDp)
        medallionLp.width = size
        medallionLp.height = size
        medallion.layoutParams = medallionLp
        medallion.invalidateOutline()

        val spinnerLp = spinner.layoutParams as LayoutParams
        spinnerLp.width = dp(SPINNER_SIZE_DP)
        spinnerLp.height = dp(SPINNER_SIZE_DP)
        spinner.layoutParams = spinnerLp
    }

    private fun applyCaptionTier() {
        captionView.textSize = currentTier.captionSizeSp
        (captionView.layoutParams as LayoutParams).topMargin = dp(currentTier.gapDp)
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
        medallion.elevation = dp(MEDALLION_ELEVATION_DP).toFloat()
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
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility != View.VISIBLE) stopAnimation()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility != View.VISIBLE) stopAnimation()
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
        val DRAWABLE_RES_ID = R.drawable.loading_whale
        const val SPINNER_SIZE_DP = 20
        const val MEDALLION_ELEVATION_DP = 3
    }
}
