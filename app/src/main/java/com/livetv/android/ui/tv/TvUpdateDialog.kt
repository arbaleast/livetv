package com.livetv.android.ui.tv

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.livetv.android.R
import com.livetv.android.data.update.AppUpdateChangelogParser
import com.livetv.android.data.update.AppUpdateCoordinator
import com.livetv.android.data.update.AppUpdateManifest
import com.livetv.android.ui.shared.update.AppUpdateUiPolicy
import com.livetv.android.util.TvUpdateButton
import com.livetv.android.util.TvUpdateFocusPolicy
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * TV 端升级弹窗：16:9 非对称双栏暗卡。
 *
 * 左栏固定承担标题、版本演进、下载状态与纵向操作按钮，右栏是带焦点描边的结构化更新日志
 * 阅读面板。遥控器右键从任意左栏按钮切入右栏，右栏上下键平滑翻页、左键返回左栏当前主入口。
 */
internal class TvUpdateDialog(
    private val context: Context,
    private val manifest: AppUpdateManifest,
    private val currentVersionName: String,
    private val onStartDownload: () -> Unit,
    private val onCancelDownload: () -> Unit,
    private val onIgnoreVersion: (Int) -> Unit,
    private val onReadyToInstall: (File) -> Unit,
    private val onExitApp: () -> Unit,
    /** 弹窗消隐回调：宿主在此归还主内容焦点，归还前须自行校验存活与无高优先级视图。 */
    private val onDismiss: () -> Unit = {},
) {

    private var dialog: Dialog? = null
    private lateinit var root: View
    private lateinit var card: View
    private lateinit var titleView: TextView
    private lateinit var versionPill: TextView
    private lateinit var sizeView: TextView
    private lateinit var readyTag: TextView
    private lateinit var statusView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var progressDetail: TextView
    private lateinit var progressSpeed: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logContainer: LinearLayout
    private lateinit var primaryBtn: TextView
    private lateinit var laterBtn: TextView
    private lateinit var ignoreBtn: TextView
    private var installRequested = false

    fun show() {
        if (dialog?.isShowing == true) return
        installRequested = false
        root = LayoutInflater.from(context).inflate(R.layout.dialog_tv_update, null)
        bindViews(root)
        bindStaticContent()
        renderChangelog()
        resizeCard()
        setupLogKeyHandling()
        setupButtonActions()

        val dlg = Dialog(context, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(root)
            setCancelable(!manifest.forceUpdate)
            setCanceledOnTouchOutside(false)
            window?.setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            setOnCancelListener { onCancelDownload() }
            // 所有消隐路径（按钮 / 返回键 / 主动 dismiss）统一回调宿主归还焦点。
            setOnDismissListener { onDismiss() }
        }
        dialog = dlg
        dlg.show()
        renderState(AppUpdateCoordinator.State.Available(manifest, null))
        focusPreferredEntry()
    }

    fun renderState(state: AppUpdateCoordinator.State) {
        val dlg = dialog ?: return
        if (!dlg.isShowing) return
        when (state) {
            is AppUpdateCoordinator.State.Available -> renderPendingState(state.cachedApkFile)
            is AppUpdateCoordinator.State.Downloading -> renderDownloadingState(state)
            is AppUpdateCoordinator.State.ReadyToInstall -> renderReadyToInstallState(state)
            is AppUpdateCoordinator.State.Failed -> renderFailedState(state)
            AppUpdateCoordinator.State.Idle -> renderPendingState(null)
            else -> Unit
        }
    }

    fun renderSignatureMismatch() {
        val dlg = dialog ?: return
        if (!dlg.isShowing) return
        hideProgress()
        statusView.visibility = View.VISIBLE
        statusView.setText(R.string.update_install_signature_mismatch)
        readyTag.visibility = View.GONE
        setButton(primaryBtn, visible = false, enabled = false, textRes = 0, listener = null)
        setButton(ignoreBtn, visible = false, enabled = false, textRes = 0, listener = null)
        if (manifest.forceUpdate) {
            setButton(laterBtn, visible = true, enabled = true, textRes = R.string.update_action_exit_app) {
                onCancelDownload()
                onExitApp()
            }
        } else {
            setButton(laterBtn, visible = true, enabled = true, textRes = R.string.update_action_close) {
                dismiss()
            }
        }
        applyFocusChain()
        ensureValidFocus()
    }

    fun dismiss() {
        runCatching { dialog?.dismiss() }
        dialog = null
    }

    private fun bindViews(view: View) {
        card = view.findViewById(R.id.tv_update_card)
        titleView = view.findViewById(R.id.tv_update_title)
        versionPill = view.findViewById(R.id.tv_update_version_pill)
        sizeView = view.findViewById(R.id.tv_update_size)
        readyTag = view.findViewById(R.id.tv_update_ready_tag)
        statusView = view.findViewById(R.id.tv_update_status)
        progressBar = view.findViewById(R.id.tv_update_progress)
        progressDetail = view.findViewById(R.id.tv_update_progress_detail)
        progressSpeed = view.findViewById(R.id.tv_update_progress_speed)
        logScroll = view.findViewById(R.id.tv_update_log_scroll)
        logContainer = view.findViewById(R.id.tv_update_log_container)
        primaryBtn = view.findViewById(R.id.tv_update_primary_btn)
        laterBtn = view.findViewById(R.id.tv_update_later_btn)
        ignoreBtn = view.findViewById(R.id.tv_update_ignore_btn)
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
    }

    private fun resizeCard() {
        val metrics = context.resources.displayMetrics
        val horizontalInset = context.resources.getDimensionPixelSize(R.dimen.tv_overscan_horizontal)
        val verticalInset = context.resources.getDimensionPixelSize(R.dimen.tv_overscan_vertical)
        val availableWidth = (metrics.widthPixels - horizontalInset * 2).coerceAtLeast(1)
        val availableHeight = (metrics.heightPixels - verticalInset * 2).coerceAtLeast(1)
        val width = min(availableWidth, (availableHeight.toLong() * 16L / 9L).toInt()).coerceAtLeast(1)
        val height = (width.toLong() * 9L / 16L).toInt().coerceAtLeast(1)
        card.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.CENTER)
    }

    private fun setupButtonActions() {
        laterBtn.setOnClickListener {
            if (manifest.forceUpdate) {
                onCancelDownload()
                onExitApp()
            } else {
                onCancelDownload()
                dismiss()
            }
        }
        ignoreBtn.setOnClickListener {
            onIgnoreVersion(manifest.versionCode)
            dismiss()
        }
        primaryBtn.setOnClickListener { onStartDownload() }
    }

    private fun setupLogKeyHandling() {
        logScroll.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    logScroll.smoothScrollBy(0, -logPageStep())
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    logScroll.smoothScrollBy(0, logPageStep())
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    focusPreferredEntry()
                    true
                }
                else -> false
            }
        }
    }

    private fun logPageStep(): Int =
        (logScroll.height * 4 / 5).coerceAtLeast(1)

    private fun renderPendingState(cachedApkFile: File?) {
        hideProgress()
        if (cachedApkFile != null) {
            statusView.visibility = View.VISIBLE
            statusView.setText(R.string.update_ready_cached)
            readyTag.visibility = View.VISIBLE
            setButton(primaryBtn, visible = true, enabled = true, textRes = R.string.update_action_install_now) {
                onReadyToInstall(cachedApkFile)
            }
        } else {
            statusView.visibility = View.GONE
            readyTag.visibility = View.GONE
            setButton(primaryBtn, visible = true, enabled = true, textRes = R.string.update_action_now) {
                onStartDownload()
            }
        }
        if (manifest.forceUpdate) {
            setButton(ignoreBtn, visible = false, enabled = false, textRes = 0, listener = null)
            setButton(laterBtn, visible = true, enabled = true, textRes = R.string.update_action_exit_app) {
                onCancelDownload()
                onExitApp()
            }
        } else {
            setButton(ignoreBtn, visible = true, enabled = true, textRes = R.string.update_action_ignore) {
                onIgnoreVersion(manifest.versionCode)
                dismiss()
            }
            setButton(laterBtn, visible = true, enabled = true, textRes = R.string.update_action_later) {
                onCancelDownload()
                dismiss()
            }
        }
        applyFocusChain()
        ensureValidFocus()
    }

    private fun renderDownloadingState(state: AppUpdateCoordinator.State.Downloading) {
        progressBar.visibility = View.VISIBLE
        progressBar.progress = state.progressPercent
        statusView.visibility = View.VISIBLE
        statusView.setText(R.string.update_downloading_status)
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
        setButton(primaryBtn, visible = false, enabled = false, textRes = 0, listener = null)
        setButton(ignoreBtn, visible = false, enabled = false, textRes = 0, listener = null)
        if (manifest.forceUpdate) {
            setButton(laterBtn, visible = true, enabled = true, textRes = R.string.update_action_exit_app) {
                onCancelDownload()
                onExitApp()
            }
        } else {
            setButton(laterBtn, visible = true, enabled = true, textRes = R.string.update_action_cancel_download) {
                onCancelDownload()
                dismiss()
            }
        }
        applyFocusChain()
        ensureValidFocus()
    }

    private fun renderReadyToInstallState(state: AppUpdateCoordinator.State.ReadyToInstall) {
        if (installRequested) return
        installRequested = true
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 100
        statusView.visibility = View.VISIBLE
        statusView.setText(R.string.update_ready_install)
        progressDetail.visibility = View.GONE
        progressSpeed.visibility = View.GONE
        readyTag.visibility = View.VISIBLE
        setButton(primaryBtn, visible = false, enabled = false, textRes = 0, listener = null)
        setButton(ignoreBtn, visible = false, enabled = false, textRes = 0, listener = null)
        if (manifest.forceUpdate) {
            setButton(laterBtn, visible = true, enabled = true, textRes = R.string.update_action_exit_app) {
                onCancelDownload()
                onExitApp()
            }
        } else {
            setButton(laterBtn, visible = true, enabled = true, textRes = R.string.update_action_later) {
                dismiss()
            }
        }
        applyFocusChain()
        ensureValidFocus()
        onReadyToInstall(state.apkFile)
    }

    private fun renderFailedState(state: AppUpdateCoordinator.State.Failed) {
        hideProgress()
        statusView.visibility = View.VISIBLE
        statusView.setText(
            when (state.kind) {
                AppUpdateCoordinator.FailureKind.NETWORK_OR_MIRROR -> R.string.update_failure_network
                AppUpdateCoordinator.FailureKind.PACKAGE_INTEGRITY -> R.string.update_failure_integrity
                AppUpdateCoordinator.FailureKind.STORAGE -> R.string.update_failure_storage
                AppUpdateCoordinator.FailureKind.UNKNOWN -> R.string.update_failure_unknown
            },
        )
        readyTag.visibility = View.GONE
        setButton(primaryBtn, visible = true, enabled = true, textRes = R.string.update_action_retry) {
            onStartDownload()
        }
        setButton(ignoreBtn, visible = false, enabled = false, textRes = 0, listener = null)
        if (manifest.forceUpdate) {
            setButton(laterBtn, visible = true, enabled = true, textRes = R.string.update_action_exit_app) {
                onCancelDownload()
                onExitApp()
            }
        } else {
            setButton(laterBtn, visible = true, enabled = true, textRes = R.string.update_action_cancel) {
                dismiss()
            }
        }
        applyFocusChain()
        ensureValidFocus()
    }

    private fun hideProgress() {
        progressBar.visibility = View.GONE
        progressDetail.visibility = View.GONE
        progressSpeed.visibility = View.GONE
    }

    private fun renderChangelog() {
        logContainer.removeAllViews()
        val sections = AppUpdateChangelogParser.parse(manifest.changelog)
        if (sections.isEmpty()) {
            addChangelogEntry(context.getString(R.string.update_dialog_changelog_empty))
            return
        }
        sections.forEachIndexed { index, section ->
            if (section.title != null) {
                logContainer.addView(
                    TextView(context).apply {
                        text = section.title
                        setTextColor(ContextCompat.getColor(context, R.color.tv_text_primary))
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, dimension(R.dimen.stage_text_title))
                        setTypeface(typeface, Typeface.BOLD)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            topMargin = if (index == 0) 0 else dp(18)
                            bottomMargin = dp(8)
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
            ).apply { bottomMargin = dp(6) }
        }
        row.addView(
            TextView(context).apply {
                text = context.getString(R.string.update_bullet)
                setTextColor(ContextCompat.getColor(context, R.color.tv_text_secondary))
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dimension(R.dimen.stage_text_title))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(10) }
            },
        )
        row.addView(
            TextView(context).apply {
                text = entry
                setTextColor(ContextCompat.getColor(context, R.color.tv_text_primary))
                setTextSize(TypedValue.COMPLEX_UNIT_PX, dimension(R.dimen.stage_text_title))
                setLineSpacing(0f, 1.12f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        logContainer.addView(row)
    }

    private fun setButton(
        view: TextView,
        visible: Boolean,
        enabled: Boolean,
        textRes: Int,
        listener: (() -> Unit)?,
    ) {
        view.visibility = if (visible) View.VISIBLE else View.GONE
        view.isEnabled = enabled
        view.isFocusable = visible && enabled
        if (textRes != 0) view.setText(textRes)
        view.setOnClickListener(
            if (visible && enabled) listener?.let { action -> View.OnClickListener { action() } } else null,
        )
    }

    private fun currentFocusOrder(): List<TvUpdateButton> = TvUpdateFocusPolicy.focusOrder(
        ignoreFocusable = canFocus(ignoreBtn),
        primaryFocusable = canFocus(primaryBtn),
        laterFocusable = canFocus(laterBtn),
    )

    private fun applyFocusChain() {
        val order = currentFocusOrder()
        val vertical = TvUpdateFocusPolicy.verticalNeighbors(order)
        applyButtonFocus(ignoreBtn, TvUpdateButton.IGNORE, vertical)
        applyButtonFocus(laterBtn, TvUpdateButton.LATER, vertical)
        applyButtonFocus(primaryBtn, TvUpdateButton.PRIMARY, vertical)
        val preferred = TvUpdateFocusPolicy.preferredEntry(order)
        logScroll.nextFocusLeftId = preferred?.let(::buttonId) ?: R.id.tv_update_log_scroll
        logScroll.nextFocusRightId = R.id.tv_update_log_scroll
        logScroll.nextFocusUpId = R.id.tv_update_log_scroll
        logScroll.nextFocusDownId = R.id.tv_update_log_scroll
    }

    private fun applyButtonFocus(
        view: TextView,
        button: TvUpdateButton,
        vertical: Map<TvUpdateButton, TvUpdateFocusPolicy.VerticalNeighbors>,
    ) {
        val pair = vertical[button]
        view.nextFocusUpId = pair?.up?.let(::buttonId) ?: View.NO_ID
        view.nextFocusDownId = pair?.down?.let(::buttonId) ?: View.NO_ID
        view.nextFocusLeftId = view.id
        view.nextFocusRightId = R.id.tv_update_log_scroll
    }

    private fun ensureValidFocus() {
        val focused = root.findFocus()
        val valid = when (focused?.id) {
            R.id.tv_update_ignore_btn -> canFocus(ignoreBtn)
            R.id.tv_update_later_btn -> canFocus(laterBtn)
            R.id.tv_update_primary_btn -> canFocus(primaryBtn)
            R.id.tv_update_log_scroll -> logScroll.visibility == View.VISIBLE && logScroll.isFocusable
            else -> false
        }
        if (valid) return
        focusPreferredEntry()
    }

    private fun focusPreferredEntry() {
        val preferred = TvUpdateFocusPolicy.preferredEntry(currentFocusOrder())
        if (preferred != null) {
            buttonById(preferred).requestFocus()
        } else if (logScroll.isFocusable) {
            logScroll.requestFocus()
        }
    }

    private fun canFocus(view: TextView): Boolean =
        view.visibility == View.VISIBLE && view.isEnabled && view.isFocusable

    private fun buttonId(button: TvUpdateButton): Int = when (button) {
        TvUpdateButton.IGNORE -> R.id.tv_update_ignore_btn
        TvUpdateButton.LATER -> R.id.tv_update_later_btn
        TvUpdateButton.PRIMARY -> R.id.tv_update_primary_btn
    }

    private fun buttonById(button: TvUpdateButton): TextView = when (button) {
        TvUpdateButton.IGNORE -> ignoreBtn
        TvUpdateButton.LATER -> laterBtn
        TvUpdateButton.PRIMARY -> primaryBtn
    }

    private fun dimension(resId: Int): Float = context.resources.getDimension(resId)

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()
}
