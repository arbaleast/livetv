package com.livetv.android.perfbridge

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.TextView
import com.livetv.android.domain.perf.PerfSnapshot

/**
 * Debug 专用实时性能浮窗。
 *
 * 直接挂到当前 Activity 的 decorView 子层，不申请 [android.Manifest.permission.SYSTEM_ALERT_WINDOW]，
 * 随 Activity 生命周期创建与回收。低对比暗底、避让状态栏与挖孔、不抢焦点；
 * 进入画中画时隐藏；刷新按固定最小间隔节流，绝不逐帧重绘。
 *
 * 仅存在于 `app/src/debug`，Release 包与 main 源码均不引用。
 */
internal class PerfDebugHud {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activity: Activity? = null
    private var host: ViewGroup? = null
    private var view: TextView? = null
    private var lastRenderMs = 0L
    private val renderIntervalMs = 250L

    /** 绑定前台 Activity；仅在 HUD 已开启时真正挂载子视图。 */
    fun attach(activity: Activity, enabled: Boolean) {
        this.activity = activity
        host = activity.window.decorView as? ViewGroup
        if (enabled) install()
    }

    /** 解除当前 Activity 绑定，移除子视图。 */
    fun detach() {
        removeView()
        host = null
        activity = null
    }

    /** 显示浮窗；无宿主时仅记录状态，等下一次 [attach] 生效。 */
    fun show() = install()

    /** 隐藏并移除浮窗。 */
    fun hide() = removeView()

    /** 接受一次快照；按最小间隔节流后刷新文本。 */
    fun update(snapshot: PerfSnapshot) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastRenderMs < renderIntervalMs) return
        lastRenderMs = now
        mainHandler.post {
            val target = view ?: return@post
            val currentActivity = activity ?: return@post
            // 画中画时隐藏，避免浮窗遮挡小窗画面
            val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                currentActivity.isInPictureInPictureMode
            target.visibility = if (inPip) View.GONE else View.VISIBLE
            target.text = format(snapshot)
        }
    }

    private fun install() {
        val container = host ?: return
        if (view != null) return
        val ctx = activity ?: return
        val textView = TextView(ctx).apply {
            text = "perf: 等待首帧快照"
            textSize = 11f
            setTextColor(Color.rgb(230, 230, 230))
            setBackgroundColor(Color.argb(200, 24, 24, 28))
            setPadding(12, 8, 12, 8)
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            )
            setOnApplyWindowInsetsListener { v, insets ->
                // systemWindowInsetTop 已包含状态栏与挖孔(Cutout)高度，避免逐版本取 DisplayCutout 字段
                params.topMargin = insets.systemWindowInsetTop + 8
                v.layoutParams = params
                insets
            }
            layoutParams = params
        }
        container.addView(textView)
        view = textView
    }

    private fun removeView() {
        view?.let { runCatching { host?.removeView(it) } }
        view = null
    }

    private fun format(s: PerfSnapshot): String {
        val m = s.metrics
        val heal = if (m.selfHealEvents.isEmpty()) "-" else {
            m.selfHealEvents.entries.joinToString(",") { "${it.key}:${it.value}" }
        }
        return buildString {
            append("trace=${s.traceId} ${s.engine.value} ch=${s.channelId}\n")
            append("ttff=${m.ttffTotalMs}ms resolve=${m.tResolveMs}ms prepare=${m.tPrepareMs}ms\n")
            append("rebuf=${m.rebufferCount}/${m.rebufferMs}ms drop=${m.droppedFrames} heal=$heal")
        }
    }
}
