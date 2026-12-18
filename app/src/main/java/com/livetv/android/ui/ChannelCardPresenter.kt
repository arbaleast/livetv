package com.livetv.android.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.core.content.ContextCompat
import androidx.leanback.widget.ImageCardView
import androidx.leanback.widget.Presenter
import com.livetv.android.R
import com.livetv.android.domain.model.Channel
import com.livetv.android.ui.mobile.MobileChannelList
import kotlin.math.roundToInt

/**
 * TV 端频道卡片 Presenter（Leanback）。
 *
 * 遵循 `docs/TV-INTERACTION.md` 第 3 节规范：
 * - 不缓存 Context，仅在 `onCreateViewHolder` 使用 `parent.context`；
 * - 使用轻量级自绘 Drawable 呈现频道简标与分类强调色，消除空白主图占位；
 * - `onUnbindViewHolder` 清理 `mainImage` 与 `badgeImage` 引用。
 */
class ChannelCardPresenter(
    private val categoryName: String = "",
    private var lastPlayedChannelId: String? = null,
) : Presenter() {

    /** 上次播放频道变化时原地更新，供宿主只重绑受影响卡片。 */
    fun updateLastPlayedChannelId(channelId: String?) {
        lastPlayedChannelId = channelId
    }

    private class TvChannelViewHolder(view: android.view.View) : Presenter.ViewHolder(view) {
        var isLastPlayed: Boolean = false
    }

    override fun onCreateViewHolder(parent: ViewGroup): ViewHolder {
        val density = parent.resources.displayMetrics.density
        val card = ImageCardView(parent.context).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            val width = (313 * density).roundToInt()
            val height = (176 * density).roundToInt()
            setMainImageDimensions(width, height)
            // 深色表面 + 焦点描边由自绘 drawable 提供，替换 Leanback 默认浅色卡片底
            background = ContextCompat.getDrawable(context, R.drawable.bg_tv_card_normal)
        }
        val holder = TvChannelViewHolder(card)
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
        // ViewHolder 复用：先归位焦点态，避免上一屏的放大/描边残留到新频道
        applyFocusState(card, card.isFocused, isLastPlayed)
        card.titleText = channel.name
        card.contentText = MobileChannelList.sanitizeSubtitle(channel).orEmpty()

        val accent = resolveAccentColor(card, categoryName)
        val badgeText = MobileChannelList.extractChannelBadge(channel.name)
        card.mainImage = ChannelCardDrawable(
            badgeText = badgeText,
            categoryLabel = categoryName,
            accentColor = accent,
            backgroundColor = ContextCompat.getColor(card.context, R.color.stage_surface),
            subtitleColor = ContextCompat.getColor(card.context, R.color.stage_text_secondary),
            playingColor = ContextCompat.getColor(card.context, R.color.stage_accent),
            isLastPlayed = isLastPlayed,
            density = card.resources.displayMetrics.density,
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
     * 焦点与上次播放态：白色 2dp 外框表示当前焦点，主蓝半透底与蓝点表示上次播放。
     * 焦点放大与回位使用 AccelerateDecelerateInterpolator，保持 120ms 时长不变。
     */
    private fun applyFocusState(card: ImageCardView, focused: Boolean, isLastPlayed: Boolean) {
        val backgroundRes = when {
            focused && isLastPlayed -> R.drawable.bg_tv_card_playing_focused
            focused -> R.drawable.bg_tv_card_focused
            isLastPlayed -> R.drawable.bg_tv_card_playing
            else -> R.drawable.bg_tv_card_normal
        }
        card.background = ContextCompat.getDrawable(card.context, backgroundRes)
        val scale = if (focused) focusScale(card.resources) else 1f
        card.animate()
            .scaleX(scale)
            .scaleY(scale)
            .setDuration(FOCUS_ANIM_MS)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .start()
    }

    /**
     * 从 float dimen 读取焦点缩放比例。
     *
     * `Resources.getFloat` 要 API 29，minSdk 28 下走 `getValue` + `TypedValue.float`，
     * 这样缩放比仍然收敛在 dimen 里，不在代码里散落魔法数。
     */
    private fun focusScale(resources: android.content.res.Resources): Float {
        val typed = android.util.TypedValue()
        resources.getValue(R.dimen.tv_card_focus_scale, typed, true)
        return typed.float
    }

    private fun resolveAccentColor(card: ImageCardView, category: String): Int {
        val typed = card.resources.obtainTypedArray(R.array.mobile_badge_accents)
        try {
            val defaultAccent = ContextCompat.getColor(card.context, R.color.stage_accent)
            if (typed.length() == 0) return defaultAccent
            val index = MobileChannelList.categoryAccentIndex(category)
            return typed.getColor(index % typed.length(), defaultAccent)
        } finally {
            typed.recycle()
        }
    }

    /**
     * 轻量级频道主图占位绘制：深色卡片底 + 分类强调色圆角徽章 + 居中频道简标。
     * 不分配任何 Bitmap，解绑置 null 即可回收。
     */
    private class ChannelCardDrawable(
        private val badgeText: String,
        private val categoryLabel: String,
        private val accentColor: Int,
        private val backgroundColor: Int,
        private val subtitleColor: Int,
        private val playingColor: Int,
        private val isLastPlayed: Boolean,
        private val density: Float,
    ) : Drawable() {

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = backgroundColor
            style = Paint.Style.FILL
        }
        private val pillFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = withAlpha(accentColor, 0.18f)
            style = Paint.Style.FILL
        }
        private val pillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = withAlpha(accentColor, 0.65f)
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * density
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            textSize = 26f * density
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
        }
        private val categoryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = subtitleColor
            textSize = 11f * density
            textAlign = Paint.Align.LEFT
        }
        private val playingDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = playingColor
            style = Paint.Style.FILL
        }
        private val badgeRect = RectF()

        override fun draw(canvas: Canvas) {
            val b = bounds
            canvas.drawRect(b, bgPaint)

            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val halfW = 46f * density
            val halfH = 28f * density
            badgeRect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
            val radius = 14f * density
            canvas.drawRoundRect(badgeRect, radius, radius, pillFillPaint)
            canvas.drawRoundRect(badgeRect, radius, radius, pillStrokePaint)

            val fm = badgeTextPaint.fontMetrics
            val textY = cy - (fm.ascent + fm.descent) / 2f
            canvas.drawText(badgeText, cx, textY, badgeTextPaint)

            if (categoryLabel.isNotBlank()) {
                canvas.drawText(categoryLabel, b.left + 14f * density, b.top + 22f * density, categoryTextPaint)
            }
            if (isLastPlayed) {
                val dotRadius = 4f * density
                val dotInset = 14f * density
                canvas.drawCircle(b.right - dotInset, b.top + dotInset, dotRadius, playingDotPaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            bgPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bgPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    companion object {

        /** 焦点放大/回位动画时长：短到不拖沓，长到能被感知。 */
        private const val FOCUS_ANIM_MS = 120L

        private fun withAlpha(color: Int, factor: Float): Int = Color.argb(
            (Color.alpha(color) * factor).toInt().coerceIn(0, 255),
            Color.red(color),
            Color.green(color),
            Color.blue(color),
        )
    }
}
