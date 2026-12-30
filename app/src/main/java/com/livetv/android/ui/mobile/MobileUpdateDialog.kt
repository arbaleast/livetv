package com.livetv.android.ui.mobile

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.livetv.android.R
import com.livetv.android.data.update.AppUpdateChangelogParser
import com.livetv.android.data.update.AppUpdateCoordinator
import com.livetv.android.data.update.AppUpdateManifest
import com.livetv.android.ui.shared.SpringMotionHelper
import com.livetv.android.ui.shared.update.AppUpdateUiPolicy
import com.livetv.android.ui.shared.update.MobileSheetLayout
import java.io.File
import kotlin.math.roundToInt

/**
 * 手机端内容优先高容积更新 BottomSheet。
 *
 * 固定顶栏展示标题、版本演进、包体大小与缓存就绪标签，中部滚动展示结构化更新日志，
 * 底部吸底区按协调器状态原位切换按钮与进度。窗口使用 Material BottomSheetDialog，
 * 外观与 [MobileAppDialogs] 同源，控件与文字全部取 `cb_*` 与共享字阶资源。
 */
internal class MobileUpdateDialog(
    private val context: Context,
    private val manifest: AppUpdateManifest,
    private val currentVersionName: String,
    private val onStartDownload: () -> Unit,
    private val onCancelDownload: () -> Unit,
    private val onIgnoreVersion: (Int) -> Unit,
    private val onReadyToInstall: (File) -> Unit,
    private val onExitApp: () -> Unit,
    private val onShareApk: (File) -> Unit = {},
    private val onExportApk: (File) -> Unit = {},
    private val onBackgroundDownload: () -> Unit = {},
) {

    private var dialog: BottomSheetDialog? = null
    private lateinit var root: View
    private lateinit var header: View
    private lateinit var actions: View
    private lateinit var titleView: TextView
    private lateinit var versionPill: TextView
    private lateinit var sizeView: TextView
    private lateinit var readyTag: TextView
    private lateinit var expandButton: TextView
    private lateinit var changelogScroll: ScrollView
    private lateinit var changelogContainer: LinearLayout
    private lateinit var changelogFade: View
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var progressDetail: TextView
    private lateinit var progressSpeed: TextView
    private lateinit var primaryButton: TextView
    private lateinit var negativeButton: TextView
    private lateinit var neutralButton: TextView

    private var currentState: AppUpdateCoordinator.State = AppUpdateCoordinator.State.Idle
    private var expanded = false
    private var installRequested = false
    private var heightAnimator: ValueAnimator? = null
    private val scrollBottomPaddingPx: Int =
        context.resources.getDimensionPixelSize(R.dimen.mobile_update_scroll_bottom_padding)
    private val dividerHeightPx: Int =
        context.resources.getDimensionPixelSize(R.dimen.stage_stroke_thin)
    private val minLogViewportPx: Int =
        (AppUpdateUiPolicy.MOBILE_SHEET_MIN_LOG_VIEWPORT_DP * context.resources.displayMetrics.density)
            .roundToInt()

    fun show() {
        if (dialog?.isShowing == true) return
        installRequested = false
        expanded = false
        currentState = AppUpdateCoordinator.State.Available(manifest, null)

        val view = LayoutInflater.from(context).inflate(R.layout.dialog_mobile_update, null, false)
        root = view
        bindViews(view)
        bindStaticContent()
        renderChangelog()
        expandButton.setOnClickListener { toggleExpanded() }
        applyState(currentState)

        val sheet = object : BottomSheetDialog(context) {
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            @SuppressLint("MissingSuperCall")
            override fun onBackPressed() {
                handleBackPressed()
            }
        }
        sheet.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        sheet.setContentView(view)
        val initialMeasurement = measureSheetLayout(
            expanded = false,
            widthPx = context.resources.displayMetrics.widthPixels,
            paddingLeft = 0,
            paddingRight = 0,
            paddingTop = 0,
            paddingBottom = 0,
            availableHeightPx = context.resources.displayMetrics.heightPixels,
        )
        applySheetLayout(initialMeasurement, expanded = false, animate = false)
        sheet.setCancelable(!manifest.forceUpdate)
        sheet.setCanceledOnTouchOutside(false)
        sheet.setOnDismissListener {
            heightAnimator?.cancel()
            heightAnimator = null
        }
        dialog = sheet
        sheet.show()
        view.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) {
                view.post { recomputeSheetLayout(expanded = expanded, animate = false) }
            }
        }

        sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { bottomSheet ->
            bottomSheet.background = ColorDrawable(Color.TRANSPARENT)
            BottomSheetBehavior.from(bottomSheet).apply {
                isDraggable = false
                skipCollapsed = true
                state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            v.setPadding(safe.left, v.paddingTop, safe.right, safe.bottom)
            v.post { recomputeSheetLayout(expanded = expanded, animate = false) }
            insets
        }
        ViewCompat.requestApplyInsets(view)
        view.post { recomputeSheetLayout(expanded = expanded, animate = false) }
        changelogScroll.setOnScrollChangeListener { _, _, _, _, _ -> updateFadeVisibility() }
    }

    fun renderState(state: AppUpdateCoordinator.State) {
        val dlg = dialog ?: return
        if (!dlg.isShowing) return
        currentState = state
        applyState(state)
        recomputeSheetLayout(expanded = expanded, animate = false)
    }

    private fun applyState(state: AppUpdateCoordinator.State) {
        when (state) {
            is AppUpdateCoordinator.State.Available -> renderPendingState(state.cachedApkFile)
            is AppUpdateCoordinator.State.Downloading -> renderDownloadingState(state)
            is AppUpdateCoordinator.State.ReadyToInstall -> renderReadyToInstallState(state)
            is AppUpdateCoordinator.State.Failed -> renderFailedState(state)
            AppUpdateCoordinator.State.Idle -> renderPendingState(null)
            else -> Unit
        }
    }

    /** 签名冲突时稳定停在当前弹窗内，保留分享与导出入口。 */
    fun renderSignatureMismatch(apkFile: File) {
        val dlg = dialog ?: return
        if (!dlg.isShowing) return
        progressBar.visibility = View.GONE
        statusText.visibility = View.VISIBLE
        statusText.setText(R.string.update_signature_mismatch_mobile)
        progressDetail.visibility = View.GONE
        progressSpeed.visibility = View.GONE
        readyTag.visibility = View.VISIBLE
        setPrimaryButton(R.string.update_action_share_package, enabled = true) { onShareApk(apkFile) }
        setNegativeButton(R.string.update_action_export_package, visible = true) { onExportApk(apkFile) }
        if (manifest.forceUpdate) {
            setNeutralButton(R.string.update_action_exit_app, visible = true) {
                onCancelDownload()
                onExitApp()
            }
        } else {
            setNeutralButton(R.string.update_action_close, visible = true) { dismiss() }
        }
        recomputeSheetLayout(expanded = expanded, animate = false)
    }

    fun dismiss() {
        heightAnimator?.cancel()
        heightAnimator = null
        runCatching { dialog?.dismiss() }
        dialog = null
    }

    private fun bindViews(view: View) {
        header = view.findViewById(R.id.mobile_update_header)
        actions = view.findViewById(R.id.mobile_update_actions)
        titleView = view.findViewById(R.id.mobile_update_title)
        versionPill = view.findViewById(R.id.mobile_update_version_pill)
        sizeView = view.findViewById(R.id.mobile_update_size)
        readyTag = view.findViewById(R.id.mobile_update_ready_tag)
        expandButton = view.findViewById(R.id.mobile_update_expand)
        changelogScroll = view.findViewById(R.id.mobile_update_changelog_scroll)
        changelogContainer = view.findViewById(R.id.mobile_update_changelog_container)
        changelogFade = view.findViewById(R.id.mobile_update_changelog_fade)
        progressBar = view.findViewById(R.id.mobile_update_progress)
        statusText = view.findViewById(R.id.mobile_update_status)
        progressDetail = view.findViewById(R.id.mobile_update_progress_detail)
        progressSpeed = view.findViewById(R.id.mobile_update_progress_speed)
        primaryButton = view.findViewById(R.id.mobile_update_primary)
        negativeButton = view.findViewById(R.id.mobile_update_negative)
        neutralButton = view.findViewById(R.id.mobile_update_neutral)
    }

    private fun bindStaticContent() {
        titleView.text = context.getString(
            if (manifest.forceUpdate) R.string.update_dialog_title_force else R.string.update_dialog_title,
            manifest.versionName,
        )
        versionPill.text = context.getString(
            R.string.update_version_evolution,
            currentVersionName,
            manifest.versionName,
        )
        sizeView.text = context.getString(
            R.string.update_dialog_size,
            AppUpdateUiPolicy.formatBytes(manifest.sizeBytes),
        )
        readyTag.visibility = View.GONE
        expandButton.setText(R.string.update_expand_reading)
    }

    private fun renderChangelog() {
        changelogContainer.removeAllViews()
        val sections = AppUpdateChangelogParser.parse(manifest.changelog)
        if (sections.isEmpty()) {
            addChangelogEntry(context.getString(R.string.update_dialog_changelog_empty))
            return
        }
        sections.forEachIndexed { index, section ->
            if (section.title != null) {
                changelogContainer.addView(
                    TextView(context).apply {
                        text = section.title
                        setTextColor(ContextCompat.getColor(context, R.color.cb_on_dark_text))
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, dimension(R.dimen.stage_text_subtitle))
                        setTypeface(typeface, Typeface.BOLD)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            topMargin = if (index == 0) 0 else dp(14)
                            bottomMargin = dp(6)
                        }
                    },
                )
            }
            section.entries.forEach { addChangelogEntry(it) }
        }
    }

    private fun addChangelogEntry(entry: String) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) }
        }
        row.addView(
            TextView(context).apply {
                text = context.getString(R.string.update_bullet)
                setTextColor(ContextCompat.getColor(context, R.color.cb_drawer_text_secondary))
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dimension(R.dimen.stage_text_body))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8) }
            },
        )
        row.addView(
            TextView(context).apply {
                text = entry
                setTextColor(ContextCompat.getColor(context, R.color.cb_drawer_text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dimension(R.dimen.stage_text_body))
                setLineSpacing(0f, 1.15f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        changelogContainer.addView(row)
    }

    private fun renderPendingState(cachedApkFile: File?) {
        progressBar.visibility = View.GONE
        progressDetail.visibility = View.GONE
        progressSpeed.visibility = View.GONE
        if (cachedApkFile != null) {
            statusText.visibility = View.VISIBLE
            statusText.setText(R.string.update_ready_cached)
            readyTag.visibility = View.VISIBLE
            setPrimaryButton(R.string.update_action_install_now, enabled = true) {
                onReadyToInstall(cachedApkFile)
            }
        } else {
            statusText.visibility = View.GONE
            readyTag.visibility = View.GONE
            setPrimaryButton(R.string.update_action_now, enabled = true) { onStartDownload() }
        }
        if (manifest.forceUpdate) {
            setNegativeButton(R.string.update_action_exit_app, visible = true) {
                onCancelDownload()
                onExitApp()
            }
            setNeutralButton(0, visible = false, listener = null)
        } else {
            setNegativeButton(R.string.update_action_later, visible = true) { dismiss() }
            setNeutralButton(R.string.update_action_ignore, visible = true) {
                onIgnoreVersion(manifest.versionCode)
                dismiss()
            }
        }
        updateFadeVisibility()
    }

    private fun renderDownloadingState(state: AppUpdateCoordinator.State.Downloading) {
        progressBar.visibility = View.VISIBLE
        progressBar.progress = state.progressPercent
        statusText.visibility = View.VISIBLE
        statusText.setText(R.string.update_downloading_status)
        progressDetail.visibility = View.VISIBLE
        progressDetail.text = context.getString(
            R.string.update_progress_detail,
            state.progressPercent,
            AppUpdateUiPolicy.formatBytes(state.downloadedBytes),
            AppUpdateUiPolicy.formatBytes(state.totalBytes),
        )
        progressSpeed.visibility = View.VISIBLE
        progressSpeed.text = context.getString(
            R.string.update_progress_speed_mirror,
            AppUpdateUiPolicy.formatSpeed(state.speedBytesPerSec),
            state.mirrorIndex + 1,
            state.mirrorCount,
        )
        readyTag.visibility = View.GONE
        if (manifest.forceUpdate) {
            setPrimaryButton(R.string.update_action_now, enabled = false, listener = null)
            setNegativeButton(R.string.update_action_exit_app, visible = true) {
                onCancelDownload()
                onExitApp()
            }
            setNeutralButton(0, visible = false, listener = null)
        } else {
            setPrimaryButton(R.string.update_action_background_download, enabled = true) {
                moveToBackground()
            }
            setNegativeButton(R.string.update_action_cancel_download, visible = true) {
                onCancelDownload()
                dismiss()
            }
            setNeutralButton(0, visible = false, listener = null)
        }
        updateFadeVisibility()
    }

    private fun renderReadyToInstallState(state: AppUpdateCoordinator.State.ReadyToInstall) {
        if (installRequested) return
        installRequested = true
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 100
        statusText.visibility = View.VISIBLE
        statusText.setText(R.string.update_ready_install)
        progressDetail.visibility = View.GONE
        progressSpeed.visibility = View.GONE
        readyTag.visibility = View.VISIBLE
        setPrimaryButton(R.string.update_action_installing, enabled = false, listener = null)
        if (manifest.forceUpdate) {
            setNegativeButton(R.string.update_action_exit_app, visible = true) {
                onCancelDownload()
                onExitApp()
            }
        } else {
            setNegativeButton(R.string.update_action_later, visible = true) { dismiss() }
        }
        setNeutralButton(0, visible = false, listener = null)
        updateFadeVisibility()
        onReadyToInstall(state.apkFile)
    }

    private fun renderFailedState(state: AppUpdateCoordinator.State.Failed) {
        progressBar.visibility = View.GONE
        statusText.visibility = View.VISIBLE
        statusText.setText(
            when (state.kind) {
                AppUpdateCoordinator.FailureKind.NETWORK_OR_MIRROR -> R.string.update_failure_network
                AppUpdateCoordinator.FailureKind.PACKAGE_INTEGRITY -> R.string.update_failure_integrity
                AppUpdateCoordinator.FailureKind.STORAGE -> R.string.update_failure_storage
                AppUpdateCoordinator.FailureKind.UNKNOWN -> R.string.update_failure_unknown
            },
        )
        progressDetail.visibility = View.GONE
        progressSpeed.visibility = View.GONE
        readyTag.visibility = View.GONE
        setPrimaryButton(R.string.update_action_retry, enabled = true) { onStartDownload() }
        if (manifest.forceUpdate) {
            setNegativeButton(R.string.update_action_exit_app, visible = true) {
                onCancelDownload()
                onExitApp()
            }
        } else {
            setNegativeButton(R.string.update_action_cancel, visible = true) { dismiss() }
        }
        setNeutralButton(0, visible = false, listener = null)
        updateFadeVisibility()
    }

    private fun setPrimaryButton(textRes: Int, enabled: Boolean, listener: (() -> Unit)?) {
        primaryButton.setText(textRes)
        primaryButton.isEnabled = enabled
        primaryButton.setOnClickListener(onClickListener(if (enabled) listener else null))
    }

    private fun setNegativeButton(textRes: Int, visible: Boolean, listener: (() -> Unit)?) {
        negativeButton.visibility = if (visible) View.VISIBLE else View.GONE
        negativeButton.setText(textRes)
        negativeButton.isEnabled = visible
        negativeButton.setOnClickListener(onClickListener(if (visible) listener else null))
    }

    private fun setNeutralButton(textRes: Int, visible: Boolean, listener: (() -> Unit)?) {
        neutralButton.visibility = if (visible) View.VISIBLE else View.GONE
        if (textRes != 0) neutralButton.setText(textRes)
        neutralButton.isEnabled = visible
        neutralButton.setOnClickListener(onClickListener(if (visible) listener else null))
    }

    private fun onClickListener(listener: (() -> Unit)?): View.OnClickListener? =
        listener?.let { action -> View.OnClickListener { action() } }

    private fun handleBackPressed() {
        if (manifest.forceUpdate) return
        if (currentState is AppUpdateCoordinator.State.Downloading) {
            moveToBackground()
        } else {
            dismiss()
        }
    }

    private fun moveToBackground() {
        if (manifest.forceUpdate) return
        onBackgroundDownload()
        dismiss()
    }

    private fun toggleExpanded() {
        expanded = !expanded
        recomputeSheetLayout(expanded = expanded, animate = true)
    }

    private data class SheetMeasurement(
        val layout: MobileSheetLayout,
        val logContentHeightPx: Int,
    )

    private fun recomputeSheetLayout(expanded: Boolean, animate: Boolean) {
        if (!::root.isInitialized) return
        val dlg = dialog ?: return
        if (!dlg.isShowing) return
        if (root.width <= 0) {
            root.post { recomputeSheetLayout(expanded = expanded, animate = false) }
            return
        }
        val measurement = measureSheetLayout(
            expanded = expanded,
            widthPx = root.width,
            paddingLeft = root.paddingLeft,
            paddingRight = root.paddingRight,
            paddingTop = root.paddingTop,
            paddingBottom = root.paddingBottom,
            availableHeightPx = availableViewportHeightPx(),
        )
        applySheetLayout(measurement, expanded = expanded, animate = animate)
    }

    private fun measureSheetLayout(
        expanded: Boolean,
        widthPx: Int,
        paddingLeft: Int,
        paddingRight: Int,
        paddingTop: Int,
        paddingBottom: Int,
        availableHeightPx: Int,
    ): SheetMeasurement {
        val contentWidth = (widthPx - paddingLeft - paddingRight).coerceAtLeast(1)
        val headerHeight = measureViewHeight(header, contentWidth)
        val actionsHeight = measureViewHeight(actions, contentWidth)
        val logContentWidth =
            (contentWidth - changelogScroll.paddingLeft - changelogScroll.paddingRight).coerceAtLeast(1)
        val logContentHeight =
            (measureViewHeight(changelogContainer, logContentWidth) - changelogContainer.paddingBottom)
                .coerceAtLeast(0)
        val fixedHeight =
            headerHeight + actionsHeight + dividerHeightPx * 2 + paddingTop + paddingBottom
        val layout = AppUpdateUiPolicy.mobileSheetLayout(
            availableHeightPx = availableHeightPx,
            fixedHeightPx = fixedHeight,
            changelogContentHeightPx = logContentHeight,
            minLogViewportPx = minLogViewportPx,
            expanded = expanded,
        )
        return SheetMeasurement(layout = layout, logContentHeightPx = logContentHeight)
    }

    private fun measureViewHeight(view: View, widthPx: Int): Int {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        return view.measuredHeight.coerceAtLeast(0)
    }

    private fun applySheetLayout(
        measurement: SheetMeasurement,
        expanded: Boolean,
        animate: Boolean,
    ) {
        val layout = measurement.layout
        expandButton.visibility = if (layout.showExpandAction) View.VISIBLE else View.GONE
        expandButton.setText(
            if (expanded) R.string.update_collapse_reading else R.string.update_expand_reading,
        )
        val bottomPadding = if (measurement.logContentHeightPx > layout.logViewportHeightPx) {
            scrollBottomPaddingPx
        } else {
            0
        }
        if (changelogContainer.paddingBottom != bottomPadding) {
            changelogContainer.setPadding(
                changelogContainer.paddingLeft,
                changelogContainer.paddingTop,
                changelogContainer.paddingRight,
                bottomPadding,
            )
        }
        applyTargetHeight(layout.sheetHeightPx, animate)
    }

    private fun applyTargetHeight(target: Int, animate: Boolean) {
        if (!::root.isInitialized) return
        val safeTarget = target.coerceAtLeast(1)
        val current = root.layoutParams?.height?.takeIf { it > 0 } ?: root.height
        heightAnimator?.cancel()
        if (!animate || !SpringMotionHelper.animationsEnabled(context) || current <= 0) {
            setRootHeight(safeTarget)
            return
        }
        heightAnimator = ValueAnimator.ofInt(current, safeTarget).apply {
            duration = 220L
            addUpdateListener { animation -> setRootHeight(animation.animatedValue as Int) }
            start()
        }
    }

    private fun setRootHeight(height: Int) {
        val params = root.layoutParams ?: FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            height,
        )
        params.width = ViewGroup.LayoutParams.MATCH_PARENT
        params.height = height
        root.layoutParams = params
        root.requestLayout()
        root.post { updateFadeVisibility() }
    }

    private fun availableViewportHeightPx(): Int {
        val decorHeight = root.rootView.height.takeIf { it > 0 }
            ?: context.resources.displayMetrics.heightPixels
        val topInset = ViewCompat.getRootWindowInsets(root)
            ?.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            ?.top ?: 0
        return (decorHeight - topInset).coerceAtLeast(1)
    }

    private fun updateFadeVisibility() {
        if (!::changelogScroll.isInitialized || !::changelogFade.isInitialized) return
        changelogFade.visibility = if (changelogScroll.canScrollVertically(1)) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private fun dimension(resId: Int): Float = context.resources.getDimension(resId)

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

}
