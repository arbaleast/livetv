package com.livetv.android.ui.vod

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.livetv.android.R
import com.livetv.android.data.vod.VodMetadataConfigStore
import com.livetv.android.ui.shared.PlayerUiPreferences
import com.livetv.android.ui.shared.playerloading.LoadingCharacterStyle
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
            background = context.getDrawable(R.drawable.bg_vod_diag_button)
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

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.vod_settings_title)
            .setView(container)
            .setPositiveButton(R.string.vod_settings_save, null)
            .setNeutralButton(R.string.vod_settings_clear) { _, _ ->
                store.clear()
                Toast.makeText(context, R.string.vod_settings_cleared, Toast.LENGTH_SHORT).show()
                onConfigChanged()
            }
            .setNegativeButton(R.string.vod_settings_cancel, null)
            .create()

        diagnosticsButton.setOnClickListener {
            VodPlaybackDiagnosticsDialog.show(context) {
                diagnosticsButton.post {
                    if (dialog.isShowing) diagnosticsButton.requestFocus()
                }
            }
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

                store.setTmdbReadAccessToken(rawToken.ifEmpty { null })
                store.setCustomApiBaseUrl(rawProxy.ifEmpty { null })
                // 清空独立图片基址覆盖，使图片 URL 始终随反代基址或官方基址一致路由。
                store.setCustomImageBaseUrl(null)
                Toast.makeText(context, R.string.vod_settings_saved, Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                onConfigChanged()
            }
        }
        dialog.show()
    }
}
