package com.livetv.android.ui.mobile

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R
import com.livetv.android.databinding.ItemMobileCategoryHeaderBinding
import com.livetv.android.databinding.ItemMobileChannelBinding
import com.livetv.android.databinding.ItemMobileHomeCategoriesBinding
import com.livetv.android.databinding.ItemMobileHomeHeroBinding
import com.livetv.android.domain.model.Channel
import com.livetv.android.util.ChannelCardPalette
import com.livetv.android.util.ChannelTitlePolicy
import com.livetv.android.util.paletteFor
import kotlin.math.roundToInt

/**
 * 手机端首页适配器：Hero、分类胶囊与频道砖都在同一个 RecyclerView 滚动流里。
 *
 * Hero 与分类胶囊作为全宽行，频道砖占一格；物理窗口边缘保持全幅，
 * WindowInsets 安全区由 [updateContentInsets] 只施加到内容层。
 */
class MobileChannelAdapter(
    rows: List<MobileRow>,
    private val heroHeightDp: Int,
    private val wideHero: Boolean,
    private val onHeroClick: () -> Unit,
    private val onCategoryClick: (String?) -> Unit,
    private val onChannelClick: (Channel) -> Unit,
    /** 上次播放的频道 id：用于给卡片加"最近播放"柔和亮边与光点。 */
    private var lastPlayedChannelId: String? = null,
    /** 已收藏的频道 id 集合：用于展示卡片星标。 */
    private var favoriteChannelIds: Set<String> = emptySet(),
    /** 长按卡片回调（用于快速收藏/取消收藏）。 */
    private val onChannelLongClick: ((Channel) -> Unit)? = null,
    /** D-Pad UP 回调：传入当前卡片适配器位置，仅当确实消费事件（顶部首行跳转顶栏）时返回 `true`。 */
    private val onDpadUp: ((Int) -> Boolean)? = null,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var rows: List<MobileRow> = rows

    private var contentLeftPx = 0
    private var contentTopPx = 0
    private var contentRightPx = 0
    private var contentBottomPx = 0

    /** 原地更新行数据，避免重建 Adapter 导致 ViewHolder 复用池失效。 */
    fun updateRows(newRows: List<MobileRow>) {
        rows = newRows
        notifyDataSetChanged()
    }

    /** 从播放页返回时只重绑 Hero 文案；光晕由 Activity 的根层背板独立刷新。 */
    fun refreshHeroFrame() {
        val position = rows.indexOfFirst { it is MobileRow.HomeHeroRow }
        if (position >= 0) notifyItemChanged(position)
    }

    /** 安全区只影响行内容，不影响 Hero 的全幅背景。 */
    fun updateContentInsets(left: Int, top: Int, right: Int, bottom: Int) {
        if (contentLeftPx == left && contentTopPx == top &&
            contentRightPx == right && contentBottomPx == bottom
        ) return
        contentLeftPx = left
        contentTopPx = top
        contentRightPx = right
        contentBottomPx = bottom
        notifyDataSetChanged()
    }

    /** 更新"上次播放"高亮（仅局部刷新受影响的卡片，避免整表闪烁）。 */
    fun setLastPlayedChannelId(channelId: String?) {
        if (lastPlayedChannelId == channelId) return
        val previous = lastPlayedChannelId
        lastPlayedChannelId = channelId
        rows.forEachIndexed { index, row ->
            if (row is MobileRow.ChannelCard &&
                (row.channel.id == previous || row.channel.id == channelId)
            ) {
                notifyItemChanged(index)
            }
        }
    }

    /** 更新本地收藏集合（仅局部刷新收藏态发生变化的卡片）。 */
    fun setFavoriteChannelIds(ids: Set<String>) {
        if (favoriteChannelIds == ids) return
        val changed = (favoriteChannelIds - ids) + (ids - favoriteChannelIds)
        favoriteChannelIds = ids
        rows.forEachIndexed { index, row ->
            if (row is MobileRow.ChannelCard && row.channel.id in changed) {
                notifyItemChanged(index)
            }
        }
    }

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is MobileRow.HomeHeroRow -> TYPE_HOME_HERO
        is MobileRow.CategoryRailRow -> TYPE_CATEGORY_RAIL
        is MobileRow.CategoryHeader -> TYPE_HEADER
        is MobileRow.ChannelCard -> TYPE_CHANNEL
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HOME_HERO -> HomeHeroViewHolder(
                binding = ItemMobileHomeHeroBinding.inflate(inflater, parent, false),
                heroHeightDp = heroHeightDp,
                wideHero = wideHero,
                onHeroClick = onHeroClick,
                insetsProvider = { contentInsets() },
            )

            TYPE_CATEGORY_RAIL -> CategoryRailViewHolder(
                binding = ItemMobileHomeCategoriesBinding.inflate(inflater, parent, false),
                onCategoryClick = onCategoryClick,
                insetsProvider = { contentInsets() },
            )

            TYPE_HEADER -> HeaderViewHolder(
                ItemMobileCategoryHeaderBinding.inflate(inflater, parent, false),
            )

            else -> ChannelViewHolder(
                binding = ItemMobileChannelBinding.inflate(inflater, parent, false),
                onChannelClick = onChannelClick,
                onChannelLongClick = onChannelLongClick,
                onDpadUp = onDpadUp,
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is MobileRow.HomeHeroRow -> (holder as HomeHeroViewHolder).bind(row.hero)
            is MobileRow.CategoryRailRow -> (holder as CategoryRailViewHolder).bind(row.items)
            is MobileRow.CategoryHeader -> (holder as HeaderViewHolder).bind(row)
            is MobileRow.ChannelCard -> (holder as ChannelViewHolder).bind(
                card = row,
                isLastPlayed = row.channel.id == lastPlayedChannelId,
                isFavorite = row.channel.id in favoriteChannelIds,
            )
        }
    }

    private fun contentInsets(): IntArray =
        intArrayOf(contentLeftPx, contentTopPx, contentRightPx, contentBottomPx)

    /** Hero 行只承载文案与入口；全幅氛围光晕在 Activity 根层背板统一绘制。 */
    class HomeHeroViewHolder(
        private val binding: ItemMobileHomeHeroBinding,
        private val heroHeightDp: Int,
        private val wideHero: Boolean,
        private val onHeroClick: () -> Unit,
        private val insetsProvider: () -> IntArray,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(hero: MobileChannelList.HomeHero?) {
            val context = binding.root.context
            val heightPx = (heroHeightDp * context.resources.displayMetrics.density).toInt()
            // 横竖屏均使用 WRAP_CONTENT + minimumHeight，既保持紧凑高度又不裁切 34sp Display 主标题。
            binding.homeHeroContainer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
            binding.homeHeroContainer.minimumHeight = heightPx
            val (left, top, right, _) = insetsProvider()
            val horizontalPad = dp(context, 16)
            // 宽屏顶栏悬浮在 Activity：从完整顶栏底边下方 12dp 起排主体行。
            // top 已含顶栏测量高度，不再叠加 safeTop；底部留白走独立语义间距，不叠加底部手势条安全区。
            val contentTop = if (wideHero) {
                (top + dp(context, 12)).coerceAtMost(heightPx - dp(context, 48))
            } else {
                top
            }
            val contentBottom = if (wideHero) {
                context.resources.getDimensionPixelSize(R.dimen.mobile_home_hero_wide_bottom_padding)
            } else {
                dp(context, 18)
            }
            binding.homeHeroInfo.setPadding(
                left + horizontalPad,
                contentTop,
                right + horizontalPad,
                contentBottom,
            )
            if (hero == null) {
                binding.homeHeroBadge.setText(R.string.mobile_home_hero_badge_start)
                binding.homeHeroTitle.setText(R.string.mobile_continue_empty)
                binding.homeHeroSubtitle.setText(R.string.mobile_home_hero_empty_subtitle)
                binding.homeHeroSubtitle.visibility = View.VISIBLE
                binding.homeHeroWatch.isEnabled = false
                binding.homeHeroWatch.alpha = DISABLED_ALPHA
                binding.homeHeroWatch.setOnClickListener(null)
                binding.homeHeroContainer.setOnClickListener(null)
                return
            }

            binding.homeHeroBadge.setText(
                if (hero.hasHistory) R.string.mobile_home_hero_badge_continue
                else R.string.mobile_home_hero_badge_start,
            )
            binding.homeHeroTitle.text = ChannelTitlePolicy.normalizeHyphen(hero.title)
            val subtitle = ChannelTitlePolicy.normalizeHyphen(hero.subtitle.trim())
            val title = ChannelTitlePolicy.normalizeHyphen(hero.title.trim())
            val showSubtitle = subtitle.isNotEmpty() && subtitle != title &&
                subtitle != ChannelTitlePolicy.normalizeHyphen(hero.targetChannel.name.trim())
            binding.homeHeroSubtitle.text = if (showSubtitle) subtitle else ""
            binding.homeHeroSubtitle.visibility = if (showSubtitle) View.VISIBLE else View.GONE
            binding.homeHeroWatch.isEnabled = true
            binding.homeHeroWatch.alpha = 1f
            binding.homeHeroWatch.setOnClickListener { onHeroClick() }
            binding.homeHeroContainer.setOnClickListener { onHeroClick() }

        }
    }

    /** 分类胶囊行：胶囊只负责筛选，不切流；触达区 48dp 由 item 布局保证。 */
    class CategoryRailViewHolder(
        private val binding: ItemMobileHomeCategoriesBinding,
        private val onCategoryClick: (String?) -> Unit,
        private val insetsProvider: () -> IntArray,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val railAdapter = MobileCategoryRailAdapter(
            items = emptyList(),
            horizontal = true,
            onCategoryClick = onCategoryClick,
        )

        init {
            binding.rvCategories.layoutManager =
                LinearLayoutManager(binding.root.context, RecyclerView.HORIZONTAL, false)
            binding.rvCategories.adapter = railAdapter
            binding.rvCategories.setHasFixedSize(false)
            binding.rvCategories.itemAnimator = null
        }

        fun bind(items: List<MobileChannelList.RailItem>) {
            val (left, _, right, _) = insetsProvider()
            val horizontalPad = dp(binding.root.context, 6)
            // 分类条自身不叠加底部手势条安全区（安全区已由 rv_channels.paddingBottom 统一承担），
            // 避免分类条与首排卡片之间凭空多出 24dp 空白。
            binding.layoutCategoryRail.setPadding(
                left + horizontalPad,
                0,
                right + horizontalPad,
                0,
            )
            railAdapter.updateItems(items)
        }
    }

    class HeaderViewHolder(
        private val binding: ItemMobileCategoryHeaderBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(header: MobileRow.CategoryHeader) {
            binding.categoryName.text = header.categoryName
            binding.categoryCount.text =
                binding.root.context.getString(R.string.mobile_category_count, header.channelCount)
        }
    }

    class ChannelViewHolder(
        private val binding: ItemMobileChannelBinding,
        private val onChannelClick: (Channel) -> Unit,
        private val onChannelLongClick: ((Channel) -> Unit)? = null,
        private val onDpadUp: ((Int) -> Boolean)? = null,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val focusScale: Float
        private val pressScale: Float
        private val brickDrawable: ChannelBrickDrawable
        private var isPressed = false

        init {
            val root = binding.root
            val context = root.context
            val res = context.resources
            focusScale = resolveFloatResource(context, R.dimen.cb_focus_scale)
            pressScale = resolveFloatResource(context, R.dimen.cb_press_scale)
            brickDrawable = ChannelBrickDrawable(
                cornerRadiusPx = res.getDimension(R.dimen.stage_radius_md),
                rimStrokeWidthPx = res.getDimension(R.dimen.stage_stroke_thin),
                rimTopColor = ContextCompat.getColor(context, R.color.cb_card_glint_top),
                rimBottomColor = ContextCompat.getColor(context, R.color.cb_card_glint_bottom),
                focusStrokeWidthPx = res.getDimension(R.dimen.stage_focus_stroke_width),
                focusStrokeColor = ContextCompat.getColor(context, R.color.cb_focus_outline),
            )
            root.background = brickDrawable
            root.foreground = null
            root.setOnFocusChangeListener { _, hasFocus ->
                applyFocusState(hasFocus, animate = !isPressed)
            }
            root.setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        isPressed = true
                        animateScale(pressScale)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        isPressed = false
                        animateScale(if (view.hasFocus()) focusScale else 1f)
                    }
                }
                false
            }
        }

        fun bind(
            card: MobileRow.ChannelCard,
            isLastPlayed: Boolean = false,
            isFavorite: Boolean = false,
        ) {
            val channel = card.channel
            isPressed = false
            binding.root.isSelected = isLastPlayed
            binding.root.animate().cancel()
            val targetScale = if (binding.root.hasFocus()) focusScale else 1f
            binding.root.scaleX = targetScale
            binding.root.scaleY = targetScale

            // 主标题为频道编号/完整台名，副标题为后缀名称或精简分类文案。
            val typography = MobileChannelList.resolveCardTypography(channel, card.categoryName)
            binding.channelName.text = ChannelTitlePolicy.normalizeHyphen(typography.title)
            binding.channelDescription.text = typography.subtitle
            binding.channelDescription.visibility =
                if (typography.subtitle.isBlank()) View.GONE else View.VISIBLE
            binding.channelPlayingDot.visibility = if (isLastPlayed) View.VISIBLE else View.GONE
            binding.channelFavoriteMark.visibility = if (isFavorite) View.VISIBLE else View.GONE

            bindBrickAppearance(card = card)

            val context = binding.root.context
            var contentDescription = channel.name
            if (isFavorite) {
                contentDescription = context.getString(R.string.mobile_channel_desc_favorite, contentDescription)
            }
            if (isLastPlayed) {
                contentDescription = context.getString(R.string.mobile_channel_desc_last_played, contentDescription)
            }
            binding.root.contentDescription = contentDescription
            binding.root.setOnKeyListener { _, keyCode, event ->
                if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP &&
                    event.action == android.view.KeyEvent.ACTION_DOWN &&
                    onDpadUp != null
                ) {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) onDpadUp.invoke(pos) else false
                } else {
                    false
                }
            }
            binding.root.setOnClickListener { onChannelClick(channel) }
            binding.root.setOnLongClickListener {
                onChannelLongClick?.let { callback ->
                    callback.invoke(channel)
                    true
                } ?: false
            }
        }

        /** 复用单一绘制对象原地更新双色渐变与聚焦状态，零逐帧分配且圆角外侧 0 灰角。 */
        private fun bindBrickAppearance(card: MobileRow.ChannelCard) {
            val palette = paletteFor(card.channel.id, card.channel.name, card.categoryName)
            brickDrawable.update(palette = palette, focused = binding.root.hasFocus())
        }

        private fun applyFocusState(focused: Boolean, animate: Boolean) {
            brickDrawable.setFocused(focused)
            if (animate) {
                animateScale(if (focused) focusScale else 1f)
            }
        }

        private fun animateScale(scale: Float) {
            binding.root.animate().cancel()
            binding.root.animate()
                .scaleX(scale)
                .scaleY(scale)
                .setDuration(CARD_MOTION_MS)
                .setInterpolator(AccelerateDecelerateInterpolator())
                .start()
        }
    }

    /**
     * 频道砖复用绘制对象：双色渐变圆角底 + 严格贴合圆角的顶部渐变微高光描边 + 聚焦纯白外轮廓。
     *
     * 所有绘制对象与 RectF 仅在构造时分配一次，Shader 仅在 bounds 变化时重建，
     * draw 与 onBind 期间零分配；圆角外侧保持全透明，纯黑画布下无 90° 灰角残留。
     */
    private class ChannelBrickDrawable(
        private val cornerRadiusPx: Float,
        private val rimStrokeWidthPx: Float,
        private val rimTopColor: Int,
        private val rimBottomColor: Int,
        private val focusStrokeWidthPx: Float,
        focusStrokeColor: Int,
    ) : Drawable() {

        private val gradientColors = intArrayOf(0, 0)
        private val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            gradientType = GradientDrawable.LINEAR_GRADIENT
            orientation = GradientDrawable.Orientation.TL_BR
            cornerRadius = cornerRadiusPx
            setColors(gradientColors)
        }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = rimStrokeWidthPx
        }
        private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = focusStrokeWidthPx
            color = focusStrokeColor
        }
        private val rimRect = RectF()
        private val focusRect = RectF()
        private var rimTopY = Float.NaN
        private var rimBottomY = Float.NaN
        private var focused = false

        fun update(palette: ChannelCardPalette, focused: Boolean) {
            gradientColors[0] = palette.startColorArgb
            gradientColors[1] = palette.endColorArgb
            base.setColors(gradientColors)
            this.focused = focused
            invalidateSelf()
        }

        fun setFocused(focused: Boolean) {
            if (this.focused == focused) return
            this.focused = focused
            invalidateSelf()
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            base.setBounds(bounds)
            val rimHalf = rimStrokeWidthPx * 0.5f
            rimRect.set(
                bounds.left + rimHalf,
                bounds.top + rimHalf,
                bounds.right - rimHalf,
                bounds.bottom - rimHalf,
            )
            val focusHalf = focusStrokeWidthPx * 0.5f
            focusRect.set(
                bounds.left + focusHalf,
                bounds.top + focusHalf,
                bounds.right - focusHalf,
                bounds.bottom - focusHalf,
            )
            val top = bounds.top.toFloat()
            val bottom = bounds.bottom.toFloat()
            if (top != rimTopY || bottom != rimBottomY) {
                rimTopY = top
                rimBottomY = bottom
                rimPaint.shader = if (bottom > top) {
                    LinearGradient(
                        0f, top, 0f, bottom,
                        rimTopColor, rimBottomColor,
                        Shader.TileMode.CLAMP,
                    )
                } else {
                    null
                }
            }
        }

        override fun draw(canvas: Canvas) {
            base.draw(canvas)
            if (rimRect.width() > 0f && rimRect.height() > 0f) {
                val rimRadius = (cornerRadiusPx - rimStrokeWidthPx * 0.5f).coerceAtLeast(0f)
                canvas.drawRoundRect(rimRect, rimRadius, rimRadius, rimPaint)
            }
            if (focused && focusRect.width() > 0f && focusRect.height() > 0f) {
                val focusRadius = (cornerRadiusPx - focusStrokeWidthPx * 0.5f).coerceAtLeast(0f)
                canvas.drawRoundRect(focusRect, focusRadius, focusRadius, focusPaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            base.alpha = alpha
            rimPaint.alpha = alpha
            focusPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            base.colorFilter = colorFilter
            rimPaint.colorFilter = colorFilter
            focusPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        const val TYPE_HOME_HERO = 2
        const val TYPE_CATEGORY_RAIL = 3
        const val TYPE_HEADER = 0
        const val TYPE_CHANNEL = 1
        private const val CARD_MOTION_MS = 120L
        private const val DISABLED_ALPHA = 0.5f

        private fun dp(context: android.content.Context, value: Int): Int =
            (value * context.resources.displayMetrics.density).roundToInt()

        private fun resolveFloatResource(context: android.content.Context, resId: Int): Float {
            val value = TypedValue()
            context.resources.getValue(resId, value, true)
            return if (value.type == TypedValue.TYPE_FLOAT) value.float else 1.05f
        }
    }
}
