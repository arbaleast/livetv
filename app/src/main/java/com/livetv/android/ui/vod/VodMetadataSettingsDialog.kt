package com.livetv.android.ui.vod

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.livetv.android.R
import com.livetv.android.data.vod.DoubanHealthCheckResult
import com.livetv.android.data.vod.DoubanOfflineMapFailureReason
import com.livetv.android.data.vod.DoubanOfflineMapUpdateResult
import com.livetv.android.data.vod.DoubanTransportMode
import com.livetv.android.data.vod.OfflineMapMetadata
import com.livetv.android.data.vod.VodMetadataConfigStore
import com.livetv.android.ui.shared.PlayerUiPreferences
import com.livetv.android.ui.shared.playerloading.LoadingCharacterStyle
import java.time.Instant
import java.time.ZoneOffset
import kotlin.math.roundToInt

/**
 * 双端共用的轻量设置弹窗（Mobile 顶栏设置钮 & TV 工具行共用）：点播元数据配置与加载动图样式切换。
 *
 * - Token 与自定义反代默认均为空，不预置任何个人域名或凭据；
 * - 自定义反代经 [VodMetadataConfigStore.sanitizeBaseUrl]（`VodUrlSafetyPolicy`）校验，
 *   仅允许合法公网 HTTPS，非法时阻止保存并给出明确提示；
 * - 「加载动图样式」点击后立即写入 [PlayerUiPreferences] 并跨重启保留，直播与点播共用；
 * - 保存或清除后立即回调 [onConfigChanged] 刷新首页点播入口显隐，无需冷启 App。
 */
object VodMetadataSettingsDialog {

    fun show(context: Context, onConfigChanged: () -> Unit) {
        val store = VodHostWiring.metadataConfigStore(context)
        val density = context.resources.displayMetrics.density
        val padH = (20 * density).roundToInt()
        val padV = (12 * density).roundToInt()
        val gap = (10 * density).roundToInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
        }

        val tokenLabel = TextView(context).apply {
            text = context.getString(R.string.vod_settings_token_label)
        }
        val tokenInput = EditText(context).apply {
            hint = context.getString(R.string.vod_settings_token_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            transformationMethod = PasswordTransformationMethod.getInstance()
            setText(store.getTmdbReadAccessToken().orEmpty())
        }

        val proxyLabel = TextView(context).apply {
            text = context.getString(R.string.vod_settings_proxy_label)
            setPadding(0, gap, 0, 0)
        }
        val proxyInput = EditText(context).apply {
            hint = context.getString(R.string.vod_settings_proxy_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(store.getCustomApiBaseUrl().orEmpty())
        }

        container.addView(tokenLabel)
        container.addView(tokenInput)
        container.addView(proxyLabel)
        container.addView(proxyInput)

        val doubanModeLabel = TextView(context).apply {
            text = context.getString(R.string.vod_settings_douban_mode_label)
            setPadding(0, gap, 0, 0)
        }
        var selectedDoubanMode = store.getDoubanTransportMode()
        val doubanOptionTextColor = context.getColorStateList(R.color.vod_diag_button_text)
        val doubanOptionMinHeight =
            context.resources.getDimensionPixelSize(R.dimen.vod_diag_button_min_height)

        fun doubanActionButton(labelRes: Int, marginStartPx: Int = 0): Button =
            Button(context).apply {
                setText(labelRes)
                isAllCaps = false
                setTextColor(doubanOptionTextColor)
                setTextSize(
                    TypedValue.COMPLEX_UNIT_PX,
                    resources.getDimension(R.dimen.stage_text_body),
                )
                background = ContextCompat.getDrawable(context, R.drawable.bg_vod_diag_button)
                minHeight = doubanOptionMinHeight
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, doubanOptionMinHeight, 1f).apply {
                    leftMargin = marginStartPx
                }
            }

        val doubanModeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gap / 2, 0, 0)
        }
        val doubanModeButtons = mutableListOf<Pair<DoubanTransportMode, Button>>()
        listOf(
            DoubanTransportMode.OFF to R.string.vod_settings_douban_mode_off,
            DoubanTransportMode.DIRECT to R.string.vod_settings_douban_mode_direct,
            DoubanTransportMode.PROXY to R.string.vod_settings_douban_mode_proxy,
        ).forEachIndexed { index, (mode, labelRes) ->
            val button = Button(context).apply {
                setText(labelRes)
                isAllCaps = false
                setTextColor(doubanOptionTextColor)
                setTextSize(
                    TypedValue.COMPLEX_UNIT_PX,
                    resources.getDimension(R.dimen.stage_text_body),
                )
                background = ContextCompat.getDrawable(context, R.drawable.bg_loading_style_option)
                minHeight = doubanOptionMinHeight
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, doubanOptionMinHeight, 1f).apply {
                    leftMargin = if (index == 0) 0 else gap / 2
                }
            }
            doubanModeButtons += mode to button
            doubanModeRow.addView(button)
        }

        val doubanDirectContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val doubanDirectHint = TextView(context).apply {
            text = context.getString(R.string.vod_settings_douban_direct_hint)
            setPadding(0, gap / 2, 0, 0)
        }
        val doubanCookieLabel = TextView(context).apply {
            text = context.getString(R.string.vod_settings_douban_cookie_label)
            setPadding(0, gap, 0, 0)
        }
        val doubanCookieInput = EditText(context).apply {
            hint = context.getString(R.string.vod_settings_douban_cookie_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            transformationMethod = PasswordTransformationMethod.getInstance()
            setText(store.getDoubanDirectCookie())
        }
        val doubanCookieNotice = TextView(context).apply {
            text = context.getString(R.string.vod_settings_douban_cookie_notice)
            setPadding(0, gap / 3, 0, 0)
        }
        doubanDirectContainer.addView(doubanDirectHint)
        doubanDirectContainer.addView(doubanCookieLabel)
        doubanDirectContainer.addView(doubanCookieInput)
        doubanDirectContainer.addView(doubanCookieNotice)

        val doubanProxyContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val doubanLabel = TextView(context).apply {
            text = context.getString(R.string.vod_settings_douban_label)
            setPadding(0, gap, 0, 0)
        }
        val doubanBaseInput = EditText(context).apply {
            hint = context.getString(R.string.vod_settings_douban_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setText(store.getDoubanProxyBaseUrl())
        }
        val doubanTokenLabel = TextView(context).apply {
            text = context.getString(R.string.vod_settings_douban_token_label)
            setPadding(0, gap, 0, 0)
        }
        val doubanTokenInput = EditText(context).apply {
            hint = context.getString(R.string.vod_settings_douban_token_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
            transformationMethod = PasswordTransformationMethod.getInstance()
            setText(store.getDoubanProxyToken())
        }
        val doubanTestButton = doubanActionButton(R.string.vod_settings_douban_test).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = gap }
        }
        val doubanStatus = TextView(context).apply {
            text = context.getString(R.string.vod_settings_douban_unconfigured)
            setPadding(0, gap / 2, 0, 0)
        }
        doubanProxyContainer.addView(doubanLabel)
        doubanProxyContainer.addView(doubanBaseInput)
        doubanProxyContainer.addView(doubanTokenLabel)
        doubanProxyContainer.addView(doubanTokenInput)
        doubanProxyContainer.addView(doubanTestButton)
        doubanProxyContainer.addView(doubanStatus)

        val doubanOfflineContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val doubanOfflineLabel = TextView(context).apply {
            text = context.getString(R.string.vod_settings_offline_map_label)
            setPadding(0, gap, 0, 0)
        }
        val doubanOfflineStatus = TextView(context).apply {
            text = context.getString(R.string.vod_settings_offline_map_loading)
            setPadding(0, gap / 2, 0, 0)
        }
        val doubanOfflineButtonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gap / 2, 0, 0)
        }
        val doubanOfflineUpdateButton =
            doubanActionButton(R.string.vod_settings_offline_map_update)
        val doubanOfflineClearButton =
            doubanActionButton(R.string.vod_settings_offline_map_clearing, gap / 2)
        doubanOfflineButtonRow.addView(doubanOfflineUpdateButton)
        doubanOfflineButtonRow.addView(doubanOfflineClearButton)
        doubanOfflineContainer.addView(doubanOfflineLabel)
        doubanOfflineContainer.addView(doubanOfflineStatus)
        doubanOfflineContainer.addView(doubanOfflineButtonRow)

        container.addView(doubanModeLabel)
        container.addView(doubanModeRow)
        container.addView(doubanDirectContainer)
        container.addView(doubanProxyContainer)
        container.addView(doubanOfflineContainer)

        fun applyDoubanModeVisibility() {
            doubanModeButtons.forEach { (mode, view) ->
                view.isSelected = mode == selectedDoubanMode
            }
            doubanDirectContainer.visibility =
                if (selectedDoubanMode == DoubanTransportMode.DIRECT) ViewGroup.VISIBLE
                else ViewGroup.GONE
            doubanProxyContainer.visibility =
                if (selectedDoubanMode == DoubanTransportMode.PROXY) ViewGroup.VISIBLE
                else ViewGroup.GONE
            doubanOfflineContainer.visibility =
                if (selectedDoubanMode == DoubanTransportMode.OFF) ViewGroup.GONE
                else ViewGroup.VISIBLE
        }

        doubanModeButtons.forEach { (mode, button) ->
            button.setOnClickListener {
                selectedDoubanMode = mode
                applyDoubanModeVisibility()
            }
        }
        applyDoubanModeVisibility()

        val styleLabel = TextView(context).apply {
            text = context.getString(R.string.loading_style_title)
            setPadding(0, gap, 0, 0)
        }
        val styleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gap / 2, 0, 0)
        }
        var selectedStyle = PlayerUiPreferences.getLoadingCharacterStyle(context)
        val optionTextColor = context.getColorStateList(R.color.vod_diag_button_text)
        val optionMinHeight = context.resources.getDimensionPixelSize(R.dimen.vod_diag_button_min_height)
        val optionButtons = mutableListOf<Pair<LoadingCharacterStyle, Button>>()
        listOf(
            LoadingCharacterStyle.MAID to R.string.loading_style_maid,
            LoadingCharacterStyle.HOODIE to R.string.loading_style_hoodie,
        ).forEach { (style, labelRes) ->
            val button = Button(context).apply {
                setText(labelRes)
                isAllCaps = false
                setTextColor(optionTextColor)
                setTextSize(
                    TypedValue.COMPLEX_UNIT_PX,
                    resources.getDimension(R.dimen.stage_text_body),
                )
                setBackgroundResource(R.drawable.bg_loading_style_option)
                minHeight = optionMinHeight
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, optionMinHeight, 1f)
                setOnClickListener {
                    selectedStyle = style
                    PlayerUiPreferences.setLoadingCharacterStyle(context, style)
                    optionButtons.forEach { (candidate, view) ->
                        view.isSelected = candidate == selectedStyle
                    }
                }
            }
            optionButtons += style to button
            styleRow.addView(button)
        }
        optionButtons.forEach { (candidate, view) -> view.isSelected = candidate == selectedStyle }
        container.addView(styleLabel)
        container.addView(styleRow)

        val diagnosticsButton = Button(context).apply {
            setText(R.string.vod_settings_diagnostics)
            isAllCaps = false
            background = ContextCompat.getDrawable(context, R.drawable.bg_vod_diag_button)
            setTextColor(context.getColorStateList(R.color.vod_diag_button_text))
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.stage_text_body),
            )
            minHeight = resources.getDimensionPixelSize(R.dimen.vod_diag_button_min_height)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = resources.getDimensionPixelSize(R.dimen.vod_diag_section_gap)
            }
        }
        container.addView(diagnosticsButton)

        val scroll = ScrollView(context).apply { addView(container) }
        val previousFocus = (context as? android.app.Activity)?.currentFocus
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.vod_settings_title)
            .setView(scroll)
            .setPositiveButton(R.string.vod_settings_save, null)
            .setNeutralButton(R.string.vod_settings_clear) { _, _ ->
                store.clear()
                Toast.makeText(context, R.string.vod_settings_cleared, Toast.LENGTH_SHORT).show()
                onConfigChanged()
            }
            .setNegativeButton(R.string.vod_settings_cancel, null)
            .create()
        dialog.setOnDismissListener {
            previousFocus?.takeIf { it.isAttachedToWindow }?.requestFocus()
        }

        diagnosticsButton.setOnClickListener {
            VodPlaybackDiagnosticsDialog.show(context) {
                diagnosticsButton.post {
                    if (dialog.isShowing) diagnosticsButton.requestFocus()
                }
            }
        }

        val mainHandler = Handler(Looper.getMainLooper())

        doubanTestButton.setOnClickListener {
            val rawBase = doubanBaseInput.text?.toString()?.trim().orEmpty()
            val rawToken = doubanTokenInput.text?.toString()?.trim().orEmpty()
            if (rawBase.isNotEmpty() &&
                VodMetadataConfigStore.sanitizeDoubanProxyBaseUrl(rawBase) == null
            ) {
                val err = context.getString(R.string.vod_settings_douban_invalid_url)
                doubanBaseInput.error = err
                doubanStatus.text = err
                return@setOnClickListener
            }
            doubanTestButton.isEnabled = false
            doubanStatus.text = context.getString(R.string.vod_settings_douban_testing)
            Thread {
                val result = VodHostWiring.checkDoubanProxyHealth(
                    context = context.applicationContext,
                    baseUrl = rawBase.ifEmpty { null },
                    token = rawToken.ifEmpty { null },
                )
                mainHandler.post {
                    if (dialog.isShowing) {
                        doubanTestButton.isEnabled = true
                        doubanStatus.text = doubanHealthText(context, result)
                    }
                }
            }.start()
        }

        fun refreshDoubanOfflineStatus() {
            doubanOfflineStatus.text =
                context.getString(R.string.vod_settings_offline_map_loading)
            Thread {
                val metadata = VodHostWiring.doubanOfflineIdMap(context.applicationContext)
                    .metadata()
                mainHandler.post {
                    if (dialog.isShowing) {
                        doubanOfflineStatus.text =
                            doubanOfflineStatusText(context, metadata)
                    }
                }
            }.start()
        }
        refreshDoubanOfflineStatus()

        doubanOfflineUpdateButton.setOnClickListener {
            doubanOfflineUpdateButton.isEnabled = false
            doubanOfflineClearButton.isEnabled = false
            doubanOfflineStatus.text =
                context.getString(R.string.vod_settings_offline_map_updating)
            Thread {
                val result = VodHostWiring.doubanOfflineMapUpdater(context.applicationContext)
                    .update()
                mainHandler.post {
                    if (dialog.isShowing) {
                        doubanOfflineUpdateButton.isEnabled = true
                        doubanOfflineClearButton.isEnabled = true
                        doubanOfflineStatus.text =
                            doubanOfflineUpdateResultText(context, result)
                    }
                }
            }.start()
        }

        doubanOfflineClearButton.setOnClickListener {
            doubanOfflineUpdateButton.isEnabled = false
            doubanOfflineClearButton.isEnabled = false
            Thread {
                val cleared = VodHostWiring.doubanOfflineIdMap(context.applicationContext)
                    .clear()
                mainHandler.post {
                    if (dialog.isShowing) {
                        doubanOfflineUpdateButton.isEnabled = true
                        doubanOfflineClearButton.isEnabled = true
                        doubanOfflineStatus.text = doubanOfflineStatusText(context, null)
                        Toast.makeText(
                            context,
                            if (cleared) R.string.vod_settings_offline_map_cleared
                            else R.string.vod_settings_offline_map_clear_failed,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }.start()
        }

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawToken = tokenInput.text?.toString()?.trim().orEmpty()
                val rawProxy = proxyInput.text?.toString()?.trim().orEmpty()

                if (rawProxy.isNotEmpty() && VodMetadataConfigStore.sanitizeBaseUrl(rawProxy) == null) {
                    val err = context.getString(R.string.vod_settings_invalid_proxy)
                    proxyInput.error = err
                    Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val rawDoubanBase = doubanBaseInput.text?.toString()?.trim().orEmpty()
                if (selectedDoubanMode == DoubanTransportMode.PROXY) {
                    if (rawDoubanBase.isEmpty()) {
                        val err = context.getString(R.string.vod_settings_douban_proxy_required)
                        doubanBaseInput.error = err
                        Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    if (VodMetadataConfigStore.sanitizeDoubanProxyBaseUrl(rawDoubanBase) == null) {
                        val err = context.getString(R.string.vod_settings_douban_invalid_url)
                        doubanBaseInput.error = err
                        Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                }

                store.setTmdbReadAccessToken(rawToken.ifEmpty { null })
                store.setCustomApiBaseUrl(rawProxy.ifEmpty { null })
                // 清空独立图片基址覆盖，使图片 URL 始终随反代基址或官方基址一致路由。
                store.setCustomImageBaseUrl(null)
                when (selectedDoubanMode) {
                    DoubanTransportMode.OFF -> {
                        store.setDoubanTransportMode(DoubanTransportMode.OFF)
                    }
                    DoubanTransportMode.DIRECT -> {
                        store.setDoubanDirectCookie(
                            doubanCookieInput.text?.toString()?.trim().orEmpty()
                                .ifEmpty { null },
                        )
                        store.setDoubanTransportMode(DoubanTransportMode.DIRECT)
                    }
                    DoubanTransportMode.PROXY -> {
                        store.setDoubanProxyBaseUrl(rawDoubanBase.ifEmpty { null })
                        store.setDoubanProxyToken(
                            doubanTokenInput.text?.toString()?.trim().orEmpty()
                                .ifEmpty { null },
                        )
                        store.setDoubanTransportMode(DoubanTransportMode.PROXY)
                    }
                }
                Toast.makeText(context, R.string.vod_settings_saved, Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onConfigChanged()
            }
        }
        dialog.show()
    }

    private fun doubanOfflineStatusText(
        context: Context,
        metadata: OfflineMapMetadata?,
    ): String {
        if (metadata == null) return context.getString(R.string.vod_settings_offline_map_none)
        val date = runCatching {
            Instant.ofEpochSecond(metadata.builtAtSec)
                .atZone(ZoneOffset.UTC)
                .toLocalDate()
                .toString()
        }.getOrDefault("-")
        return context.getString(
            R.string.vod_settings_offline_map_installed,
            metadata.recordCount,
            date,
        )
    }

    private fun doubanOfflineUpdateResultText(
        context: Context,
        result: DoubanOfflineMapUpdateResult,
    ): String = when (result) {
        is DoubanOfflineMapUpdateResult.Success -> context.getString(
            R.string.vod_settings_offline_map_update_done,
            result.metadata.recordCount,
        )
        is DoubanOfflineMapUpdateResult.AlreadyUpToDate -> context.getString(
            R.string.vod_settings_offline_map_up_to_date,
            result.metadata.recordCount,
        )
        is DoubanOfflineMapUpdateResult.Failure -> context.getString(
            R.string.vod_settings_offline_map_update_failed,
            doubanOfflineFailureLabel(context, result.reason),
        )
    }

    private fun doubanOfflineFailureLabel(
        context: Context,
        reason: DoubanOfflineMapFailureReason,
    ): String = context.getString(
        when (reason) {
            DoubanOfflineMapFailureReason.INVALID_URL ->
                R.string.vod_settings_offline_map_failure_invalid_url
            DoubanOfflineMapFailureReason.INVALID_MANIFEST ->
                R.string.vod_settings_offline_map_failure_invalid_manifest
            DoubanOfflineMapFailureReason.DOWNLOAD_FAILED ->
                R.string.vod_settings_offline_map_failure_download
            DoubanOfflineMapFailureReason.TOO_LARGE ->
                R.string.vod_settings_offline_map_failure_too_large
            DoubanOfflineMapFailureReason.SIZE_MISMATCH ->
                R.string.vod_settings_offline_map_failure_size
            DoubanOfflineMapFailureReason.CHECKSUM_MISMATCH ->
                R.string.vod_settings_offline_map_failure_checksum
            DoubanOfflineMapFailureReason.INVALID_MAP ->
                R.string.vod_settings_offline_map_failure_invalid_map
            DoubanOfflineMapFailureReason.IO_ERROR ->
                R.string.vod_settings_offline_map_failure_io
        },
    )

    private fun doubanHealthText(context: Context, result: DoubanHealthCheckResult): String =
        when (result) {
            is DoubanHealthCheckResult.Healthy ->
                context.getString(R.string.vod_settings_douban_health_ok, result.elapsedMs)
            is DoubanHealthCheckResult.AuthFailed ->
                context.getString(
                    R.string.vod_settings_douban_health_auth,
                    result.httpCode,
                    result.elapsedMs,
                )
            is DoubanHealthCheckResult.Unreachable ->
                when {
                    result.httpCode != null -> context.getString(
                        R.string.vod_settings_douban_health_unreachable_code,
                        result.httpCode,
                    )
                    result.elapsedMs != null -> context.getString(
                        R.string.vod_settings_douban_health_unreachable_elapsed,
                        result.elapsedMs,
                    )
                    else -> context.getString(R.string.vod_settings_douban_health_unreachable)
                }
            DoubanHealthCheckResult.InvalidUrl ->
                context.getString(R.string.vod_settings_douban_invalid_url)
        }
}
