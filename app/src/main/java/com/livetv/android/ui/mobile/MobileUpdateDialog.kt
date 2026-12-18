package com.livetv.android.ui.mobile

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AlertDialog
import com.livetv.android.R
import com.livetv.android.data.update.AppUpdateCoordinator
import com.livetv.android.data.update.AppUpdateManifest
import java.io.File
import java.util.Locale

/**
 * 手机端触控升级弹窗：支持普通/强制更新、下载进度与多镜像重试反馈。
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

    fun show() {
        if (dialog?.isShowing == true) return
        val density = context.resources.displayMetrics.density
        val pad = (20 * density).toInt()

        val sizeMb = manifest.sizeBytes / (1024.0 * 1024.0)
        val sizeLabel = context.getString(
            R.string.update_dialog_size,
            String.format(Locale.US, "%.1f MB", sizeMb),
        )
        val changelogText = manifest.changelog.ifBlank {
            context.getString(R.string.update_dialog_changelog_empty)
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * density).toInt(), pad, (4 * density).toInt())
        }

        val sizeView = TextView(context).apply {
            text = sizeLabel
            textSize = 13f
            setTextColor(ContextCompat.getColor(context, R.color.palette_text_white_b3))
        }
        container.addView(sizeView)

        val logView = TextView(context).apply {
            text = changelogText
            textSize = 14f
            setTextColor(ContextCompat.getColor(context, R.color.palette_text_white))
            setPadding(0, (10 * density).toInt(), 0, (12 * density).toInt())
        }
        val scroll = ScrollView(context).apply {
            addView(logView)
        }
        container.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                height = (140 * density).toInt().coerceAtMost(LinearLayout.LayoutParams.WRAP_CONTENT)
            },
        )

        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        container.addView(progressBar)

        statusText = TextView(context).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.palette_text_white_cc))
            setPadding(0, (6 * density).toInt(), 0, 0)
            visibility = View.GONE
        }
        container.addView(statusText)

        val title = context.getString(
            if (manifest.forceUpdate) R.string.update_dialog_title_force else R.string.update_dialog_title,
            manifest.versionName,
        )

        val builder = AlertDialog.Builder(context)
            .setTitle(title)
            .setView(container)
            .setCancelable(!manifest.forceUpdate)
            .setPositiveButton(R.string.update_action_now, null)

        if (manifest.forceUpdate) {
            builder.setNegativeButton(R.string.update_action_exit_app) { _, _ ->
                onCancelDownload()
                onExitApp()
            }
        } else {
            builder.setNegativeButton(R.string.update_action_later) { d, _ ->
                onCancelDownload()
                d.dismiss()
            }
            builder.setNeutralButton(R.string.update_action_ignore) { d, _ ->
                onIgnoreVersion(manifest.versionCode)
                d.dismiss()
            }
        }

        val created = builder.create()
        created.setOnShowListener {
            created.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                onStartDownload()
            }
        }
        created.show()
        dialog = created
    }

    fun renderState(state: AppUpdateCoordinator.State) {
        val dlg = dialog ?: return
        if (!dlg.isShowing) return
        val positiveBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
        val negativeBtn = dlg.getButton(AlertDialog.BUTTON_NEGATIVE)
        val neutralBtn = dlg.getButton(AlertDialog.BUTTON_NEUTRAL)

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
                positiveBtn?.isEnabled = false
                neutralBtn?.visibility = View.GONE
                if (!manifest.forceUpdate) {
                    negativeBtn?.text = context.getString(R.string.update_action_cancel_download)
                    negativeBtn?.setOnClickListener {
                        onCancelDownload()
                        dlg.dismiss()
                    }
                }
            }

            is AppUpdateCoordinator.State.ReadyToInstall -> {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = 100
                statusText.visibility = View.VISIBLE
                statusText.text = context.getString(R.string.update_ready_install)
                dlg.dismiss()
                onReadyToInstall(state.apkFile)
            }

            is AppUpdateCoordinator.State.Failed -> {
                progressBar.visibility = View.GONE
                statusText.visibility = View.VISIBLE
                statusText.text = state.reason
                positiveBtn?.isEnabled = true
                positiveBtn?.text = context.getString(R.string.update_action_retry)
            }

            AppUpdateCoordinator.State.Idle -> {
                progressBar.visibility = View.GONE
                statusText.visibility = View.GONE
                positiveBtn?.isEnabled = true
                positiveBtn?.text = context.getString(R.string.update_action_now)
            }

            else -> Unit
        }
    }

    fun dismiss() {
        runCatching { dialog?.dismiss() }
        dialog = null
    }
}
