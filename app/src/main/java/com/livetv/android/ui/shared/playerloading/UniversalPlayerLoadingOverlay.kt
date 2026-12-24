package com.livetv.android.ui.shared.playerloading

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.livetv.android.R
import kotlin.math.roundToInt

/**
 * 自适应通用加载容器：进度条上方固定锚点水平居中的 [WhaleLoadingView] 与左下角只读日志插槽相互独立，
 * 日志行数变化或淡出不推动动图列移动。
 *
 * 通过 `app:loadingVariant` 声明设备档位；点击、手势与方向键完全穿透，TV 端不可获焦。
 */
class UniversalPlayerLoadingOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private val density = resources.displayMetrics.density
    private val whaleLoadingView: WhaleLoadingView
    private val debugLogsView: TextView
    private var safeLeftPx = 0
    private var safeBottomPx = 0
    private var released = false

    init {
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        setOnTouchListener { _, _ -> false }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE

        val variant = resolveVariant(attrs)
        whaleLoadingView = WhaleLoadingView(context).apply {
            setVariant(variant)
        }
        debugLogsView = TextView(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.cb_on_dark_text))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.START
            maxLines = MAX_DEBUG_LOG_LINES
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), ContextCompat.getColor(context, R.color.cb_canvas))
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            isFocusableInTouchMode = false
        }
        addView(
            whaleLoadingView,
            LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        addView(
            debugLogsView,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START,
            ).apply {
                marginStart = dp(16)
                bottomMargin = dp(92)
                marginEnd = dp(16)
            },
        )
    }

    /** 渲染一次加载请求；传入 null 即卸载动图并隐去全部插槽。 */
    fun render(request: PlayerLoadingRequest?) {
        if (released) return
        if (request == null) {
            whaleLoadingView.hide()
            setDebugLogs(emptyList())
            return
        }
        visibility = View.VISIBLE
        whaleLoadingView.submit(request)
        if (request.debugLogs.isNotEmpty()) setDebugLogs(request.debugLogs)
    }

    /** 结束加载态，遵守内置最短展示窗口。 */
    fun clear() {
        if (released) return
        whaleLoadingView.hide()
    }

    /** 立即撤销待执行任务并卸载动图，供退后台与销毁调用。 */
    fun cancelNow() {
        if (released) return
        whaleLoadingView.cancelNow()
        setDebugLogs(emptyList())
        visibility = View.GONE
    }

    /** 左下角只读日志插槽，与动图列解耦；为空时不渲染。 */
    fun setDebugLogs(logs: List<String>) {
        setDebugLogs(logs.takeLast(MAX_DEBUG_LOG_LINES).joinToString("\n"))
    }

    /** 以已排版文本更新左下角唯一日志插槽，供渐变透明度诊断流使用。 */
    fun setDebugLogs(text: CharSequence) {
        cancelDebugLogsFade()
        if (TextUtils.isEmpty(text)) {
            setDebugLogsContent("", View.GONE)
            return
        }
        setDebugLogsContent(text, View.VISIBLE)
    }

    /** 首帧后淡出日志插槽；被后续更新取消时保持可见。 */
    fun fadeOutDebugLogs(durationMs: Long = DEFAULT_LOG_FADE_MS) {
        cancelDebugLogsFade()
        if (debugLogsView.visibility != View.VISIBLE) return
        val listener = object : AnimatorListenerAdapter() {
            private var cancelled = false

            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }

            override fun onAnimationEnd(animation: Animator) {
                if (cancelled) return
                setDebugLogsContent("", View.GONE)
            }
        }
        debugLogsView.animate()
            .alpha(0f)
            .setDuration(durationMs)
            .setListener(listener)
            .start()
    }

    /** 取消淡出动画并复位日志插槽透明度，供新会话启动时调用。 */
    fun cancelDebugLogsFade() {
        debugLogsView.animate().setListener(null).cancel()
        debugLogsView.alpha = 1f
    }

    /** 同步系统栏 / 挖孔安全区，让日志与动图列贴近进度条上方。 */
    fun setSafeAreaInsets(leftPx: Int, bottomPx: Int) {
        if (released) return
        safeLeftPx = leftPx
        safeBottomPx = bottomPx
        val lp = debugLogsView.layoutParams as LayoutParams
        val start = dp(16) + safeLeftPx
        val bottom = dp(92) + safeBottomPx
        if (lp.marginStart != start || lp.bottomMargin != bottom) {
            lp.marginStart = start
            lp.bottomMargin = bottom
            debugLogsView.layoutParams = lp
        }
        syncContentAnchor()
        syncLogMaxWidth()
    }

    private fun setDebugLogsContent(text: CharSequence, visibility: Int) {
        debugLogsView.text = text
        debugLogsView.visibility = visibility
    }

    /** 动图列水平居中并固定在进度条上方，与左下角日志高度完全解耦。 */
    private fun syncContentAnchor() {
        if (released) return
        whaleLoadingView.setContentAnchor(
            bottomMarginPx = dp(92) + safeBottomPx,
        )
    }

    /** 约束日志宽度以避开居中动图列，长行按省略号截断。 */
    private fun syncLogMaxWidth() {
        if (released || width <= 0) return
        val columnLeft = (width - dp(whaleLoadingView.currentWhaleSizeDp())) / 2
        val logStart = dp(16) + safeLeftPx
        val maxWidth = (columnLeft - logStart - dp(12)).coerceIn(dp(96), dp(220))
        if (debugLogsView.maxWidth != maxWidth) debugLogsView.maxWidth = maxWidth
    }

    fun setVariant(variant: LoadingVisualVariant) {
        if (released) return
        whaleLoadingView.setVariant(variant)
        syncLogMaxWidth()
    }

    fun setStyle(style: LoadingStyle) {
        if (released) return
        whaleLoadingView.setStyle(style)
    }

    /** 切换加载动图角色风格；传 null 跟随共享偏好。 */
    fun setCharacterStyle(style: LoadingCharacterStyle?) {
        if (released) return
        whaleLoadingView.setCharacterStyle(style)
    }

    fun release() {
        if (released) return
        released = true
        whaleLoadingView.release()
        setDebugLogs(emptyList())
        visibility = View.GONE
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean = false

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        syncContentAnchor()
        syncLogMaxWidth()
    }

    private fun resolveVariant(attrs: AttributeSet?): LoadingVisualVariant {
        if (attrs == null) return LoadingVisualVariant.AUTO
        val typed = context.obtainStyledAttributes(attrs, R.styleable.UniversalPlayerLoadingOverlay)
        val value = try {
            typed.getInt(R.styleable.UniversalPlayerLoadingOverlay_loadingVariant, VARIANT_AUTO)
        } finally {
            typed.recycle()
        }
        return when (value) {
            VARIANT_PHONE -> LoadingVisualVariant.PHONE
            VARIANT_TV -> LoadingVisualVariant.TV
            else -> LoadingVisualVariant.AUTO
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private companion object {
        const val MAX_DEBUG_LOG_LINES = 6
        const val DEFAULT_LOG_FADE_MS = 300L
        const val VARIANT_AUTO = 0
        const val VARIANT_PHONE = 1
        const val VARIANT_TV = 2
    }
}
