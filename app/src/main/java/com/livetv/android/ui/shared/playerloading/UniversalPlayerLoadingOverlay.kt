package com.livetv.android.ui.shared.playerloading

import android.content.Context
import android.graphics.Typeface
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
 * 自适应通用加载容器：居中 [WhaleLoadingView] 与左上角只读日志插槽相互独立。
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
            gravity = Gravity.TOP or Gravity.START
            maxLines = MAX_DEBUG_LOG_LINES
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
                Gravity.TOP or Gravity.START,
            ).apply {
                marginStart = dp(16)
                topMargin = dp(12)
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
        setDebugLogs(request.debugLogs)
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

    /** 左上角只读日志插槽，与中央动画解耦；为空时不渲染。 */
    fun setDebugLogs(logs: List<String>) {
        if (logs.isEmpty()) {
            debugLogsView.text = ""
            debugLogsView.visibility = View.GONE
            return
        }
        debugLogsView.text = logs.takeLast(MAX_DEBUG_LOG_LINES).joinToString("\n")
        debugLogsView.visibility = View.VISIBLE
    }

    fun setVariant(variant: LoadingVisualVariant) {
        if (released) return
        whaleLoadingView.setVariant(variant)
    }

    fun setStyle(style: LoadingStyle) {
        if (released) return
        whaleLoadingView.setStyle(style)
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
        const val VARIANT_AUTO = 0
        const val VARIANT_PHONE = 1
        const val VARIANT_TV = 2
    }
}
