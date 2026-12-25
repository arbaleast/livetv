package com.livetv.android.ui.vod

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.livetv.android.R
import com.livetv.android.domain.vod.VodTraceEvent
import com.livetv.android.domain.vod.VodTraceEventTone
import com.livetv.android.domain.vod.VodTraceRecorder
import com.livetv.android.domain.vod.VodTraceSessionSnapshot
import com.livetv.android.domain.vod.classifyVodTraceEvent
import com.livetv.android.domain.vod.vodTraceReasonFieldName
import kotlin.math.min

/**
 * 双端共用的只读播放诊断面板。
 *
 * 所有展示内容只来自 [VodTraceRecorder] 的白名单快照；不读取播放地址、请求头或配置原文。
 * 面板不持有 Activity / View 引用，关闭即释放。
 */
object VodPlaybackDiagnosticsDialog {

    fun show(context: Context, onDismiss: (() -> Unit)? = null) {
        val resources = context.resources
        val root = LayoutInflater.from(context)
            .inflate(R.layout.dialog_vod_playback_diagnostics, null, false)
        val sessionsContainer = root.findViewById<LinearLayout>(R.id.vod_diag_sessions)
        val sessionsEmpty = root.findViewById<TextView>(R.id.vod_diag_sessions_empty)
        val timelineContainer = root.findViewById<LinearLayout>(R.id.vod_diag_timeline)
        val timelineEmpty = root.findViewById<TextView>(R.id.vod_diag_timeline_empty)
        val copyButton = root.findViewById<Button>(R.id.vod_diag_copy)
        val clearButton = root.findViewById<Button>(R.id.vod_diag_clear)
        val closeButton = root.findViewById<Button>(R.id.vod_diag_close)

        val gap = resources.getDimensionPixelSize(R.dimen.vod_diag_gap)
        val rowPadding = resources.getDimensionPixelSize(R.dimen.vod_diag_row_padding)
        val bodyTextSize = resources.getDimension(R.dimen.stage_text_body)
        val captionTextSize = resources.getDimension(R.dimen.stage_text_caption)
        val secondaryColor = context.getColor(R.color.stage_text_secondary)
        val primaryColor = context.getColor(R.color.stage_text_primary)
        val tertiaryColor = context.getColor(R.color.stage_text_tertiary)
        val okColor = context.getColor(R.color.vod_diag_ok)
        val timeoutColor = context.getColor(R.color.vod_diag_timeout)
        val droppedColor = context.getColor(R.color.vod_diag_dropped)
        val failedColor = context.getColor(R.color.vod_diag_failed)

        var selectedSessionId: String? = null
        var focusedRow: TextView? = null

        fun rowLayoutParams(): LinearLayout.LayoutParams =
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = gap }

        fun eventDetail(event: VodTraceEvent): String {
            val fields = ArrayList<String>()
            fields += "gen=${event.generation}"
            event.siteKey?.let { fields += "site=$it" }
            event.hostClass?.let { fields += "host=$it" }
            event.ipFamily?.let { fields += "ipFamily=$it" }
            event.dnsV4?.let { fields += "dnsV4=$it" }
            event.dnsV6?.let { fields += "dnsV6=$it" }
            event.ipTier?.let { fields += "ipTier=$it" }
            event.attempt?.let { fields += "attempt=$it" }
            event.httpCode?.let { fields += "http=$it" }
            event.errorClass?.let { fields += "error=$it" }
            event.droppedReason?.let { fields += "${vodTraceReasonFieldName(event)}=$it" }
            event.durationMs?.let { fields += "durationMs=$it" }
            event.redirect?.let { fields += "redirect=$it" }
            return fields.joinToString(" ")
        }

        fun eventStatus(event: VodTraceEvent): Pair<String, Int> =
            when (classifyVodTraceEvent(event)) {
                VodTraceEventTone.OK ->
                    context.getString(R.string.vod_diag_event_ok) to okColor
                VodTraceEventTone.TIMEOUT_RETRY ->
                    context.getString(R.string.vod_diag_event_timeout) to timeoutColor
                VodTraceEventTone.DROPPED ->
                    context.getString(R.string.vod_diag_event_dropped) to droppedColor
                VodTraceEventTone.FAILED ->
                    context.getString(R.string.vod_diag_event_failed) to failedColor
                VodTraceEventTone.NOTE ->
                    context.getString(R.string.vod_diag_event_note) to tertiaryColor
            }

        fun renderTimeline(session: VodTraceSessionSnapshot?) {
            timelineContainer.removeAllViews()
            if (session == null) {
                timelineEmpty.visibility = View.VISIBLE
                return
            }
            timelineEmpty.visibility = View.GONE
            for (event in session.events) {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = context.getDrawable(R.drawable.bg_vod_diag_row)
                    setPadding(rowPadding, rowPadding, rowPadding, rowPadding)
                    layoutParams = rowLayoutParams()
                    isFocusable = true
                    isClickable = false
                }
                val relativeMs = (event.timestampMs - session.startedAtMs).coerceAtLeast(0L)
                val (statusLabel, statusColor) = eventStatus(event)
                val header = TextView(context).apply {
                    text = buildString {
                        append(event.stage.name)
                        append(" · ")
                        append(statusLabel)
                        append(" · elapsedMs=")
                        append(relativeMs)
                    }
                    setTextColor(statusColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextSize)
                    setTypeface(typeface, Typeface.BOLD)
                }
                val detail = TextView(context).apply {
                    text = eventDetail(event)
                    setTextColor(secondaryColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, captionTextSize)
                    setPadding(0, gap, 0, 0)
                }
                card.addView(header)
                card.addView(detail)
                card.contentDescription = header.text
                timelineContainer.addView(card)
            }
        }

        fun renderSessions(focusSelected: Boolean = false) {
            val snapshots = VodTraceRecorder.snapshot().asReversed()
            if (snapshots.none { it.sessionId == selectedSessionId }) {
                selectedSessionId = snapshots.firstOrNull()?.sessionId
            }
            sessionsContainer.removeAllViews()
            sessionsEmpty.visibility = if (snapshots.isEmpty()) View.VISIBLE else View.GONE
            focusedRow = null
            for (session in snapshots) {
                val row = TextView(context).apply {
                    layoutParams = rowLayoutParams()
                    background = context.getDrawable(R.drawable.bg_vod_diag_row)
                    setPadding(rowPadding, rowPadding, rowPadding, rowPadding)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    isFocusable = true
                    isClickable = true
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextSize)
                    setTextColor(primaryColor)
                    val baseSummary = context.getString(
                        R.string.vod_diag_session_summary,
                        session.sessionId,
                        session.outcomeSummary,
                        session.totalDurationMs,
                        session.winningSiteKey,
                        session.generation,
                        session.events.size,
                    )
                    val cacheSummary = session.cacheMetrics.formatSummaryLine()
                    text = if (cacheSummary != null) "$baseSummary\n$cacheSummary" else baseSummary
                    contentDescription = text
                    isSelected = session.sessionId == selectedSessionId
                    setOnClickListener {
                        selectedSessionId = session.sessionId
                        renderSessions(focusSelected = true)
                    }
                }
                if (session.sessionId == selectedSessionId) {
                    focusedRow = row
                }
                sessionsContainer.addView(row)
            }
            renderTimeline(snapshots.firstOrNull { it.sessionId == selectedSessionId })
            if (focusSelected) {
                focusedRow?.post { focusedRow?.requestFocus() }
            } else if (focusedRow?.isFocused == true) {
                sessionsContainer.post {
                    focusedRow?.takeIf { it.isAttachedToWindow }?.requestFocus()
                }
            }
        }

        copyButton.setOnClickListener {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(
                ClipData.newPlainText(
                    context.getString(R.string.vod_diag_title),
                    VodTraceRecorder.formatSanitizedReport(),
                ),
            )
            Toast.makeText(context, R.string.vod_diag_copied, Toast.LENGTH_SHORT).show()
        }
        clearButton.setOnClickListener {
            VodTraceRecorder.clear()
            selectedSessionId = null
            renderSessions()
            Toast.makeText(context, R.string.vod_diag_cleared, Toast.LENGTH_SHORT).show()
        }
        copyButton.isAllCaps = false
        clearButton.isAllCaps = false
        closeButton.isAllCaps = false
        val dialog = AlertDialog.Builder(context)
            .setView(root)
            .create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        dialog.setCanceledOnTouchOutside(true)
        dialog.setOnDismissListener { onDismiss?.invoke() }
        closeButton.setOnClickListener { dialog.dismiss() }

        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)

        dialog.setOnShowListener {
            val metrics = resources.displayMetrics
            val margin = resources.getDimensionPixelSize(R.dimen.vod_diag_window_margin)
            val maxWidth = resources.getDimensionPixelSize(R.dimen.vod_diag_dialog_max_width)
            val maxHeight = resources.getDimensionPixelSize(R.dimen.vod_diag_dialog_max_height)
            val width = min(
                (metrics.widthPixels - margin * 2).coerceAtLeast(1),
                maxWidth,
            )
            val height = min(
                (metrics.heightPixels - margin * 2).coerceAtLeast(1),
                maxHeight,
            )
            dialog.window?.setLayout(width, height)
            renderSessions()
            root.post {
                (focusedRow ?: copyButton).requestFocus()
            }
        }
        dialog.show()
    }
}
