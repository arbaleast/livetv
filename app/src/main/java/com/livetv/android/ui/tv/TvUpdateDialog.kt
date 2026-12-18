package com.livetv.android.ui.tv

import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import com.livetv.android.R
import com.livetv.android.data.update.AppUpdateCoordinator
import com.livetv.android.data.update.AppUpdateManifest
import com.livetv.android.util.TvUpdateButton
import com.livetv.android.util.TvUpdateFocusPolicy
import java.io.File
import java.util.Locale

/**
 * TV 端独立升级弹窗：复用 `bg_tv_error_card` / `bg_tv_action_button` 暗色卡片风格与 Overscan，
 * 默认焦点落于「立即更新」按钮，强更模式下仅保留「立即更新」与「退出应用」。
 */
internal class TvUpdateDialog(
    private val context: Context,
    private val manifest: AppUpdateManifest,
    private val onStartDownload: () -> Unit,
    private val onCancelDownload: () -> Unit,
    private val onIgnoreVersion: (Int) -> Unit,
    private val onReadyToInstall: (File) -> Unit,
    private val onExitApp: () -> Unit,
    /** 弹窗消隐回调：宿主在此归还主内容焦点，归还前须自行校验存活与无高优先级视图。 */
    private val onDismiss: () -> Unit = {},
) {

    private var dialog: Dialog? = null
    private lateinit var progressBar: ProgressBar
    private lateinit var statusView: TextView
    private lateinit var primaryBtn: TextView
    private lateinit var laterBtn: TextView
    private lateinit var ignoreBtn: TextView

    fun show() {
        if (dialog?.isShowing == true) return
        val root = LayoutInflater.from(context).inflate(R.layout.dialog_tv_update, null)
        val titleView = root.findViewById<TextView>(R.id.tv_update_title)
        val sizeView = root.findViewById<TextView>(R.id.tv_update_size)
        val changelogView = root.findViewById<TextView>(R.id.tv_update_changelog)
        progressBar = root.findViewById(R.id.tv_update_progress)
        statusView = root.findViewById(R.id.tv_update_status)
        primaryBtn = root.findViewById(R.id.tv_update_primary_btn)
        laterBtn = root.findViewById(R.id.tv_update_later_btn)
        ignoreBtn = root.findViewById(R.id.tv_update_ignore_btn)

        titleView.text = context.getString(
            if (manifest.forceUpdate) R.string.update_dialog_title_force else R.string.update_dialog_title,
            manifest.versionName,
        )
        val sizeMb = manifest.sizeBytes / (1024.0 * 1024.0)
        sizeView.text = context.getString(
            R.string.update_dialog_size,
            String.format(Locale.US, "%.1f MB", sizeMb),
        )
        changelogView.text = manifest.changelog.ifBlank {
            context.getString(R.string.update_dialog_changelog_empty)
        }

        primaryBtn.setOnClickListener { onStartDownload() }

        if (manifest.forceUpdate) {
            ignoreBtn.visibility = View.GONE
            laterBtn.text = context.getString(R.string.update_action_exit_app)
            laterBtn.setOnClickListener {
                onCancelDownload()
                onExitApp()
            }
        } else {
            ignoreBtn.visibility = View.VISIBLE
            ignoreBtn.setOnClickListener {
                onIgnoreVersion(manifest.versionCode)
                dismiss()
            }
            laterBtn.setOnClickListener {
                onCancelDownload()
                dismiss()
            }
        }
        updateButtonFocusLinks()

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
            // 所有消隐路径（按钮 / 返回键 / 主动 dismiss）统一回调宿主归还焦点，
            // 宿主在回调内校验存活与高优先级视图后才 requestFocus。
            setOnDismissListener { onDismiss() }
        }
        dlg.show()
        primaryBtn.requestFocus()
        dialog = dlg
    }

    fun renderState(state: AppUpdateCoordinator.State) {
        val dlg = dialog ?: return
        if (!dlg.isShowing) return
        when (state) {
            is AppUpdateCoordinator.State.Downloading -> {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = state.progressPercent
                statusView.visibility = View.VISIBLE
                statusView.text = context.getString(
                    R.string.update_downloading_progress,
                    state.progressPercent,
                    state.mirrorIndex + 1,
                    state.mirrorCount,
                )
                primaryBtn.isEnabled = false
                primaryBtn.isFocusable = false
                ignoreBtn.visibility = View.GONE
                updateButtonFocusLinks()
                if (!manifest.forceUpdate) {
                    laterBtn.text = context.getString(R.string.update_action_cancel_download)
                    laterBtn.requestFocus()
                }
            }

            is AppUpdateCoordinator.State.ReadyToInstall -> {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = 100
                statusView.visibility = View.VISIBLE
                statusView.text = context.getString(R.string.update_ready_install)
                dismiss()
                onReadyToInstall(state.apkFile)
            }

            is AppUpdateCoordinator.State.Failed -> {
                progressBar.visibility = View.GONE
                statusView.visibility = View.VISIBLE
                statusView.text = state.reason
                primaryBtn.isEnabled = true
                primaryBtn.isFocusable = true
                primaryBtn.text = context.getString(R.string.update_action_retry)
                updateButtonFocusLinks()
                primaryBtn.requestFocus()
            }

            AppUpdateCoordinator.State.Idle -> {
                progressBar.visibility = View.GONE
                statusView.visibility = View.GONE
                primaryBtn.isEnabled = true
                primaryBtn.isFocusable = true
                primaryBtn.text = context.getString(R.string.update_action_now)
                updateButtonFocusLinks()
                primaryBtn.requestFocus()
            }

            else -> Unit
        }
    }

    fun dismiss() {
        runCatching { dialog?.dismiss() }
        dialog = null
    }

    private fun updateButtonFocusLinks() {
        val order = TvUpdateFocusPolicy.focusOrder(
            ignoreFocusable = ignoreBtn.visibility == View.VISIBLE && ignoreBtn.isFocusable,
            primaryFocusable = primaryBtn.visibility == View.VISIBLE && primaryBtn.isFocusable,
            laterFocusable = laterBtn.visibility == View.VISIBLE && laterBtn.isFocusable,
        )
        val neighbors = TvUpdateFocusPolicy.horizontalNeighbors(order)
        applyFocusNeighbors(ignoreBtn, TvUpdateButton.IGNORE, neighbors)
        applyFocusNeighbors(laterBtn, TvUpdateButton.LATER, neighbors)
        applyFocusNeighbors(primaryBtn, TvUpdateButton.PRIMARY, neighbors)
    }

    private fun applyFocusNeighbors(
        view: TextView,
        button: TvUpdateButton,
        neighbors: Map<TvUpdateButton, TvUpdateFocusPolicy.Neighbors>,
    ) {
        val pair = neighbors[button]
        if (pair == null) {
            view.nextFocusLeftId = View.NO_ID
            view.nextFocusRightId = View.NO_ID
        } else {
            view.nextFocusLeftId = buttonId(pair.left)
            view.nextFocusRightId = buttonId(pair.right)
        }
    }

    private fun buttonId(button: TvUpdateButton): Int = when (button) {
        TvUpdateButton.IGNORE -> R.id.tv_update_ignore_btn
        TvUpdateButton.LATER -> R.id.tv_update_later_btn
        TvUpdateButton.PRIMARY -> R.id.tv_update_primary_btn
    }
}
