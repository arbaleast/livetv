package com.livetv.android.ui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.core.content.ContextCompat
import androidx.leanback.widget.BaseCardView
import androidx.leanback.widget.ImageCardView
import androidx.leanback.widget.Presenter
import com.livetv.android.R
import com.livetv.android.domain.model.Channel
import com.livetv.android.ui.mobile.MobileChannelList
import com.livetv.android.util.ChannelCardPalette
import com.livetv.android.util.ChannelTitlePolicy
import com.livetv.android.util.paletteFor
import kotlin.math.roundToInt

/**
 * TV 端频道卡片 Presenter（Leanback）。
 *
 * Phase 4A 视觉契约：
 * - 双色渐变由 [paletteFor] 确定性给出，绘制对象在 onCreateViewHolder 一次性创建，
 *   onBind 只更新颜色/文字，滚动时不再逐帧 new Paint/Shader/Drawable。
 * - 顶部 14% 白 → 底部 2% 白的微高光（[R.color.tv_card_glint_top] /
 *   [R.color.tv_card_glint_bottom]），高度走 [R.dimen.tv_card_glint_height]。
 * - 主标识为左下角大号粗体台号（[R.dimen.cb_tv_text_channel_number]），副标题柔和白
 *   （[R.dimen.cb_tv_text_subtitle]）；复用 MobileChannelList 的拆分逻辑得到紧凑
 *   `CCTV-1` / `CCTV-13`，台号走比例数字，不启用 tnum 表格数字。
 * - 四态：Normal / Playing-or-LastPlayed（右上克制红点）/ Focused（3dp 纯白外轮廓 +
 *   1.05 缩放）/ Playing+Focused。焦点回调、nextFocus、requestFocus 与切台逻辑不变。
 */
class ChannelCardPresenter(
    private val categoryName: String = "",
    private var lastPlayedChannelId: String? = null,
) : Presenter() {

    /** 上次播放频道变化时原地更新，供宿主只重绑受影响卡片。 */
    fun updateLastPlayedChannelId(channelId: String?) {
        lastPlayedChannelId = channelId
    }

    /** 绘制对象随 ViewHolder 长期存活，onBind 只做属性更新。 */
    private class TvChannelViewHolder(
        view: android.view.View,
        val art: ChannelCardArtDrawable,
    ) : Presenter.ViewHolder(view) {
        var isLastPlayed: Boolean = false
    }

    override fun onCreateViewHolder(parent: ViewGroup): ViewHolder {
        val density = parent.resources.displayMetrics.density
        val res = parent.resources
        val ctx = parent.context

        val art = ChannelCardArtDrawable(
            glintTopColor = ContextCompat.getColor(ctx, R.color.tv_card_glint_top),
            glintBottomColor = ContextCompat.getColor(ctx, R.color.tv_card_glint_bottom),
            numberColor = ContextCompat.getColor(ctx, R.color.tv_focus_outline),
            subtitleColor = ContextCompat.getColor(ctx, R.color.tv_text_secondary),
            liveDotColor = ContextCompat.getColor(ctx, R.color.tv_live_dot),
            numberTextSize = res.getDimension(R.dimen.cb_tv_text_channel_number),
            subtitleTextSize = res.getDimension(R.dimen.cb_tv_text_subtitle),
            cornerRadiusPx = res.getDimension(R.dimen.tv_card_corner_radius),
            glintStrokeWidthPx = res.getDimension(R.dimen.tv_card_glint_height),
            density = density,
        )

        val card = ImageCardView(ctx).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            cardType = BaseCardView.CARD_TYPE_MAIN_ONLY
            clipChildren = false
            clipToPadding = false
            val width = (313 * density).roundToInt()
            val height = (176 * density).roundToInt()
            setMainImageDimensions(width, height)
            background = null
            foreground = ContextCompat.getDrawable(context, R.drawable.bg_tv_card_normal)
        }

        val holder = TvChannelViewHolder(card, art)
        card.setOnFocusChangeListener { view, hasFocus ->
            applyFocusState(view as ImageCardView, hasFocus, holder.isLastPlayed)
        }
        return holder
    }

    override fun onBindViewHolder(viewHolder: ViewHolder, item: Any?) {
        val holder = viewHolder as TvChannelViewHolder
        val channel = item as Channel
        val card = holder.view as ImageCardView

        val isLastPlayed = channel.id == lastPlayedChannelId
        holder.isLastPlayed = isLastPlayed
        applyFocusState(card, card.isFocused, isLastPlayed)

        // 频道标题拆分逻辑与手机端共用；normalizeHyphen 保证 CCTV-1 / CCTV-13 紧凑一致。
        val typography = MobileChannelList.resolveCardTypography(channel, categoryName)
        val stationCode = ChannelTitlePolicy.normalizeHyphen(typography.title)
        val subtitle = ChannelTitlePolicy.normalizeHyphen(typography.subtitle)

        card.contentDescription = if (subtitle.isNotEmpty()) "$stationCode $subtitle" else stationCode
        card.mainImage = holder.art
        holder.art.update(
            // 复用 ChannelCardPalette.paletteFor(channelId, displayName, category) 的确定性双色渐变
            palette = paletteFor(channel.id, channel.name, categoryName),
            numberText = stationCode,
            subtitleText = subtitle,
            playing = isLastPlayed,
        )
    }

    override fun onUnbindViewHolder(viewHolder: ViewHolder) {
        val card = viewHolder.view as ImageCardView
        card.animate().cancel()
        card.scaleX = 1f
        card.scaleY = 1f
        card.badgeImage = null
        card.mainImage = null
    }

    /**
     * 焦点与上次播放态：3dp 纯白外框表示当前焦点，右上红点表示上次播放。
     * 焦点放大与回位沿用既有 AccelerateDecelerateInterpolator 与 120ms 时长。
     */
    private fun applyFocusState(card: ImageCardView, focused: Boolean, isLastPlayed: Boolean) {
        val backgroundRes = when {
            focused && isLastPlayed -> R.drawable.bg_tv_card_playing_focused
            focused -> R.drawable.bg_tv_card_focused
            isLastPlayed -> R.drawable.bg_tv_card_playing
            else -> R.drawable.bg_tv_card_normal
        }
        card.background = null
        card.foreground = ContextCompat.getDrawable(card.context, backgroundRes)

        val scale = if (focused) focusScale(card.resources) else 1f
        card.animate().cancel()
        card.animate()
            .scaleX(scale)
            .scaleY(scale)
            .setDuration(FOCUS_ANIM_MS)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .start()
    }

    /**
     * 从 float dimen 读取焦点缩放比例，保持 @dimen/tv_card_focus_scale 为唯一来源。
     * Resources.getFloat 需 API 29，minSdk 28 下走 getValue + TypedValue.float。
     */
    private fun focusScale(resources: android.content.res.Resources): Float {
        val typed = android.util.TypedValue()
        resources.getValue(R.dimen.tv_card_focus_scale, typed, true)
        return typed.float
    }

    companion object {
        /** 焦点放大/回位动画时长：短到不拖沓，长到能被感知。 */
        private const val FOCUS_ANIM_MS = 120L
    }

    /**
     * 一次分配、反复复用的频道砖绘制对象。
     *
     * [base] 的渐变端点数组原地更新后调用 setColors，不产生新的 int[]；
     * glint Shader 只在 bounds 变化时重建；文字度量在构造时缓存，draw 期间零分配。
     */
    private class ChannelCardArtDrawable(
        private val glintTopColor: Int,
        private val glintBottomColor: Int,
        numberColor: Int,
        subtitleColor: Int,
        liveDotColor: Int,
        numberTextSize: Float,
        subtitleTextSize: Float,
        private val cornerRadiusPx: Float,
        private val glintStrokeWidthPx: Float,
        private val density: Float,
    ) : Drawable() {

        private val gradientColors = intArrayOf(subtitleColor, subtitleColor)
        private val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            gradientType = GradientDrawable.LINEAR_GRADIENT
            orientation = GradientDrawable.Orientation.TL_BR
            cornerRadius = cornerRadiusPx
            setColors(gradientColors)
        }

        private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = glintStrokeWidthPx
        }
        private val glintRect = RectF()
        private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = numberColor
            textSize = numberTextSize
            // 主台号大号粗体；Canvas 文字默认比例数字，不启用 tnum 表格数字特性。
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.LEFT
        }
        private val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = subtitleColor
            textSize = subtitleTextSize
            textAlign = Paint.Align.LEFT
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = liveDotColor
            style = Paint.Style.FILL
        }

        private val numberAscent: Float
        private val numberDescent: Float
        private val subtitleDescent: Float

        init {
            val numberMetrics = numberPaint.fontMetrics
            numberAscent = numberMetrics.ascent
            numberDescent = numberMetrics.descent
            subtitleDescent = subtitlePaint.fontMetrics.descent
        }

        private var numberText: String = ""
        private var subtitleText: String = ""
        private var playing: Boolean = false
        private var glintTopY = Float.NaN
        private var glintBottomY = Float.NaN

        fun update(
            palette: ChannelCardPalette,
            numberText: String,
            subtitleText: String,
            playing: Boolean,
        ) {
            gradientColors[0] = palette.startColorArgb
            gradientColors[1] = palette.endColorArgb
            base.setColors(gradientColors)
            this.numberText = numberText
            this.subtitleText = subtitleText
            this.playing = playing
            invalidateSelf()
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            base.setBounds(bounds)
            val halfStroke = glintStrokeWidthPx * 0.5f
            glintRect.set(
                bounds.left + halfStroke,
                bounds.top + halfStroke,
                bounds.right - halfStroke,
                bounds.bottom - halfStroke,
            )
            val top = bounds.top.toFloat()
            val bottom = bounds.bottom.toFloat()
            if (top != glintTopY || bottom != glintBottomY) {
                glintTopY = top
                glintBottomY = bottom
                glintPaint.shader = if (bottom > top) {
                    LinearGradient(
                        0f, top, 0f, bottom,
                        glintTopColor, glintBottomColor,
                        Shader.TileMode.CLAMP,
                    )
                } else {
                    null
                }
            }
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            base.draw(canvas)

            if (glintRect.width() > 0f && glintRect.height() > 0f) {
                val rimRadius = (cornerRadiusPx - glintStrokeWidthPx * 0.5f).coerceAtLeast(0f)
                canvas.drawRoundRect(glintRect, rimRadius, rimRadius, glintPaint)
            }

            val inset = 14f * density
            if (playing) {
                canvas.drawCircle(b.right - inset, b.top + inset, 4f * density, dotPaint)
            }

            val numberBaseline = b.bottom - inset - numberDescent
            val numberTop = numberBaseline + numberAscent
            val subtitleBaseline = numberTop - 6f * density - subtitleDescent
            val maxWidth = (b.width() - inset * 2f).coerceAtLeast(0f)

            if (subtitleText.isNotEmpty()) {
                val count = subtitlePaint.breakText(subtitleText, true, maxWidth, null)
                if (count > 0) {
                    canvas.drawText(subtitleText, 0, count, b.left + inset, subtitleBaseline, subtitlePaint)
                }
            }
            if (numberText.isNotEmpty()) {
                val count = numberPaint.breakText(numberText, true, maxWidth, null)
                if (count > 0) {
                    canvas.drawText(numberText, 0, count, b.left + inset, numberBaseline, numberPaint)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            base.alpha = alpha
            glintPaint.alpha = alpha
            numberPaint.alpha = alpha
            subtitlePaint.alpha = alpha
            dotPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            base.colorFilter = colorFilter
            glintPaint.colorFilter = colorFilter
            numberPaint.colorFilter = colorFilter
            subtitlePaint.colorFilter = colorFilter
            dotPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
