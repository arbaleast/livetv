package com.livetv.android.ui.mobile

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.livetv.android.R
import kotlin.math.roundToInt

/**
 * 手机端统一深炭弹窗组件库（单选 BottomSheet、居中二次确认卡片、居中表单输入卡片）。
 *
 * 与 `MobileUpdateDialog` 共享透明窗口 + 深炭圆角卡片视觉语言，替代零散的系统默认 `AlertDialog`。
 */
object MobileAppDialogs {

    /** 1. 单选列表 BottomSheet：顶部抓手条 + 标题 + 选中态高亮与勾选标记，点选即生效自动收起。 */
    fun showSingleChoiceSheet(
        context: Context,
        title: CharSequence,
        items: List<CharSequence>,
        selectedIndex: Int,
        onSelected: (Int) -> Unit,
    ): BottomSheetDialog {
        val dialog = BottomSheetDialog(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_mobile_bottom_sheet)
            setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 20))
        }
        // 顶部抓手条
        container.addView(
            View(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(context, 36), dp(context, 4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(context, 14)
                }
                setBackgroundResource(R.drawable.bg_mobile_dialog_btn_secondary)
            },
        )
        container.addView(
            TextView(context).apply {
                text = title
                setTextColor(ContextCompat.getColor(context, R.color.mobile_text_primary))
                textSize = 17f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(context, 4), 0, dp(context, 4), dp(context, 12))
            },
        )
        items.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            val row = LinearLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index > 0) topMargin = dp(context, 6)
                }
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(context, 48)
                setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
                setBackgroundResource(
                    if (selected) R.drawable.bg_mobile_dialog_btn_primary else R.drawable.bg_mobile_dialog_btn_secondary,
                )
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    onSelected(index)
                }
            }
            row.addView(
                TextView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    text = label
                    setTextColor(ContextCompat.getColor(context, R.color.mobile_text_primary))
                    textSize = 15f
                },
            )
            if (selected) {
                row.addView(
                    TextView(context).apply {
                        text = "✓"
                        setTextColor(ContextCompat.getColor(context, R.color.mobile_accent))
                        textSize = 16f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                    },
                )
            }
            container.addView(row)
        }
        dialog.setContentView(container)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
            ?.setBackgroundColor(Color.TRANSPARENT)
        dialog.show()
        return dialog
    }

    /** 2. 居中深炭二次确认卡片：标题 + 说明 + 底部等宽双胶囊按钮（取消 + 主/危险操作）。 */
    fun showConfirm(
        context: Context,
        title: CharSequence,
        message: CharSequence,
        positiveLabel: CharSequence,
        negativeLabel: CharSequence,
        destructive: Boolean = false,
        onConfirm: () -> Unit,
    ): Dialog {
        val dialog = createCenteredCardDialog(context)
        val card = buildCardContainer(context)
        card.addView(buildTitleView(context, title))
        card.addView(
            TextView(context).apply {
                text = message
                setTextColor(ContextCompat.getColor(context, R.color.mobile_text_secondary))
                textSize = 14f
                setLineSpacing(dp(context, 3).toFloat(), 1f)
                setPadding(0, dp(context, 10), 0, dp(context, 20))
            },
        )
        card.addView(
            buildActionRow(
                context = context,
                negativeLabel = negativeLabel,
                positiveLabel = positiveLabel,
                destructive = destructive,
                onNegative = { dialog.dismiss() },
                onPositive = {
                    dialog.dismiss()
                    onConfirm()
                },
            ),
        )
        setCardContent(context, dialog, card)
        dialog.show()
        return dialog
    }

    /** 3. 居中深炭表单输入卡片：支持可滚动内容区与提交前校验拦截（`onSubmit` 返回 true 才关闭）。 */
    fun showForm(
        context: Context,
        title: CharSequence,
        contentView: View,
        positiveLabel: CharSequence,
        negativeLabel: CharSequence,
        onSubmit: (Dialog) -> Boolean,
    ): Dialog {
        val dialog = createCenteredCardDialog(context)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val card = buildCardContainer(context)
        card.addView(buildTitleView(context, title))
        card.addView(
            ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                ).apply {
                    topMargin = dp(context, 10)
                    bottomMargin = dp(context, 18)
                }
                addView(contentView)
            },
        )
        card.addView(
            buildActionRow(
                context = context,
                negativeLabel = negativeLabel,
                positiveLabel = positiveLabel,
                destructive = false,
                onNegative = { dialog.dismiss() },
                onPositive = {
                    if (onSubmit(dialog)) dialog.dismiss()
                },
            ),
        )
        setCardContent(context, dialog, card)
        dialog.show()
        return dialog
    }

    /** 深色圆角输入框，替代系统默认下划线 EditText。 */
    fun createRoundedInput(
        context: Context,
        hint: CharSequence,
        initialText: CharSequence = "",
        inputType: Int,
    ): EditText = EditText(context).apply {
        this.hint = hint
        this.inputType = inputType
        setText(initialText)
        setTextColor(ContextCompat.getColor(context, R.color.mobile_text_primary))
        setHintTextColor(ContextCompat.getColor(context, R.color.mobile_text_secondary))
        setBackgroundResource(R.drawable.bg_mobile_dialog_input)
        setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        textSize = 14f
        isSingleLine = true
    }

    private fun createCenteredCardDialog(context: Context): Dialog = Dialog(context).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    }

    private fun buildCardContainer(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_mobile_dialog_card)
        setPadding(dp(context, 20), dp(context, 20), dp(context, 20), dp(context, 18))
    }

    private fun buildTitleView(context: Context, title: CharSequence): TextView = TextView(context).apply {
        text = title
        setTextColor(ContextCompat.getColor(context, R.color.mobile_text_primary))
        textSize = 17f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun buildActionRow(
        context: Context,
        negativeLabel: CharSequence,
        positiveLabel: CharSequence,
        destructive: Boolean,
        onNegative: () -> Unit,
        onPositive: () -> Unit,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(
            TextView(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(context, 42), 1f).apply {
                    marginEnd = dp(context, 10)
                }
                gravity = Gravity.CENTER
                text = negativeLabel
                textSize = 14f
                setTextColor(ContextCompat.getColor(context, R.color.mobile_text_primary))
                setBackgroundResource(R.drawable.bg_mobile_dialog_btn_secondary)
                isClickable = true
                isFocusable = true
                setOnClickListener { onNegative() }
            },
        )
        addView(
            TextView(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(context, 42), 1f)
                gravity = Gravity.CENTER
                text = positiveLabel
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(context, R.color.mobile_text_primary))
                setBackgroundResource(
                    if (destructive) R.drawable.bg_mobile_dialog_btn_danger else R.drawable.bg_mobile_dialog_btn_primary,
                )
                isClickable = true
                isFocusable = true
                setOnClickListener { onPositive() }
            },
        )
    }

    private fun setCardContent(context: Context, dialog: Dialog, card: View) {
        val marginH = dp(context, 24)
        val wrapper = FrameLayout(context).apply {
            setPadding(marginH, marginH, marginH, marginH)
            addView(
                card,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        dialog.setContentView(wrapper)
        val maxWidth = minOf(
            (context.resources.displayMetrics.widthPixels * 0.92f).roundToInt(),
            dp(context, 420),
        )
        dialog.window?.setLayout(maxWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()
}
