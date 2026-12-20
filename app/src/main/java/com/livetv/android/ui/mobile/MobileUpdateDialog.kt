package com.livetv.android.ui.mobile

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.livetv.android.R
import com.livetv.android.data.update.AppUpdateCoordinator
import com.livetv.android.data.update.AppUpdateManifest
import java.io.File
import java.util.Locale

/**
 * 手机端触控升级弹窗：深炭卡片底、浅灰正文、中性进度条与反色主按钮。
 * 自定义视图替代系统按钮，避免 AlertDialog 默认蓝按钮与蓝进度；字号与颜色全部来自资源 Token。
 * 升级下载、忽略、取消、安装与退出回调保持原契约不变。
 */
internal class MobileUpdateDialog(
    private val context: Context,
    private val manifest: AppUpdateManifest,
    private val onStartDownload: () -> Unit,
    private val onCancelDownload: () -> Unit,
    private val onIgnoreVersion: (Int) -> Unit,
    private val onReadyToInstall: (File) -> Unit,
    private val onExitApp: () -> Unit,
) {

    private var dialog: AlertDialog? = null
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var positiveButton: TextView
    private lateinit var negativeButton: TextView
    private lateinit var neutralButton: TextView

    fun show() {
        if (dialog?.isShowing == true) return

        val view = LayoutInflater.from(context).inflate(R.layout.dialog_mobile_update, null, false)
        progressBar = view.findViewById(R.id.mobile_update_progress)
        statusText = view.findViewById(R.id.mobile_update_status)
        positiveButton = view.findViewById(R.id.mobile_update_primary)
        negativeButton = view.findViewById(R.id.mobile_update_negative)
        neutralButton = view.findViewById(R.id.mobile_update_neutral)

        val sizeMb = manifest.sizeBytes / (1024.0 * 1024.0)
        view.findViewById<TextView>(R.id.mobile_update_title).text = context.getString(
            if (manifest.forceUpdate) R.string.update_dialog_title_force else R.string.update_dialog_title,
            manifest.versionName,
        )
        view.findViewById<TextView>(R.id.mobile_update_size).text = context.getString(
            R.string.update_dialog_size,
            String.format(Locale.US, "%.1f MB", sizeMb),
        )
        view.findViewById<TextView>(R.id.mobile_update_changelog).text =
            manifest.changelog.ifBlank { context.getString(R.string.update_dialog_changelog_empty) }

        positiveButton.setText(R.string.update_action_now)
        positiveButton.setOnClickListener { onStartDownload() }

        negativeButton.setText(
            if (manifest.forceUpdate) R.string.update_action_exit_app else R.string.update_action_later
        )
        negativeButton.setOnClickListener {
            onCancelDownload()
            if (manifest.forceUpdate) onExitApp() else dismiss()
        }

        neutralButton.visibility = if (manifest.forceUpdate) View.GONE else View.VISIBLE
        neutralButton.setText(R.string.update_action_ignore)
        neutralButton.setOnClickListener {
            onIgnoreVersion(manifest.versionCode)
            dismiss()
        }

        val created = AlertDialog.Builder(context)
            .setView(view)
            .setCancelable(!manifest.forceUpdate)
            .create()
        created.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog = created
        created.show()
    }

    fun renderState(state: AppUpdateCoordinator.State) {
        val dlg = dialog ?: return
        if (!dlg.isShowing) return

        when (state) {
            is AppUpdateCoordinator.State.Downloading -> {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = state.progressPercent
                statusText.visibility = View.VISIBLE
                statusText.text = context.getString(
                    R.string.update_downloading_progress,
                    state.progressPercent,
                    state.mirrorIndex + 1,
                    state.mirrorCount,
                )
                positiveButton.isEnabled = false
                neutralButton.visibility = View.GONE
                if (!manifest.forceUpdate) {
                    negativeButton.setText(R.string.update_action_cancel_download)
                    negativeButton.setOnClickListener {
                        onCancelDownload()
                        dismiss()
                    }
                }
            }
            is AppUpdateCoordinator.State.ReadyToInstall -> {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = 100
                statusText.visibility = View.VISIBLE
                statusText.setText(R.string.update_ready_install)
                dismiss()
                onReadyToInstall(state.apkFile)
            }
            is AppUpdateCoordinator.State.Failed -> {
                progressBar.visibility = View.GONE
                statusText.visibility = View.VISIBLE
                statusText.text = state.reason
                positiveButton.isEnabled = true
                positiveButton.setText(R.string.update_action_retry)
            }
            AppUpdateCoordinator.State.Idle -> {
                progressBar.visibility = View.GONE
                statusText.visibility = View.GONE
                positiveButton.isEnabled = true
                positiveButton.setText(R.string.update_action_now)
            }
            else -> Unit
        }
    }

    fun dismiss() {
        runCatching { dialog?.dismiss() }
        dialog = null
    }
}
