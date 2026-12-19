package com.livetv.android.ui.mobile

import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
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
            if (wideHero) {
                binding.homeHeroContainer.layoutParams.height = heightPx
            } else {
                binding.homeHeroContainer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                binding.homeHeroContainer.minimumHeight = heightPx
            }
            val (left, top, right, bottom) = insetsProvider()
            val horizontalPad = dp(context, 16)
            // 宽屏顶栏悬浮在 Activity：从完整顶栏底边下方 12dp 起排主体行。
            // top 已含顶栏测量高度，不再叠加 safeTop；同时限制在 120dp Hero 内，不挤掉下方网格。
            val contentTop = if (wideHero) {
                (top + dp(context, 12)).coerceAtMost(heightPx - dp(context, 48))
            } else {
                top
            }
            binding.homeHeroInfo.setPadding(
                left + horizontalPad,
                contentTop,
                right + horizontalPad,
                bottom,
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
            val (left, _, right, bottom) = insetsProvider()
            val horizontalPad = dp(binding.root.context, 6)
            binding.layoutCategoryRail.setPadding(
                left + horizontalPad,
                0,
                right + horizontalPad,
                bottom,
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

        fun bind(
            card: MobileRow.ChannelCard,
            isLastPlayed: Boolean = false,
            isFavorite: Boolean = false,
        ) {
            val channel = card.channel
            binding.root.isSelected = isLastPlayed
            binding.root.animate().cancel()
            binding.root.scaleX = 1f
            binding.root.scaleY = 1f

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

        /** 双色渐变只按频道固定生成一次；焦点只切换白描边与轻微缩放。 */
        private fun bindBrickAppearance(card: MobileRow.ChannelCard) {
            val root = binding.root
            val context = root.context
            val palette = paletteFor(card.channel.id, card.channel.name, card.categoryName)
            val brickBackground = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(palette.startColorArgb, palette.endColorArgb),
            ).apply {
                cornerRadius = context.resources.getDimension(R.dimen.stage_radius_md)
            }
            root.background = brickBackground

            val focusStrokeWidth =
                context.resources.getDimensionPixelSize(R.dimen.stage_focus_stroke_width)
            val focusColor = ContextCompat.getColor(context, R.color.cb_focus_outline)
            val focusScale = resolveFloatResource(context, R.dimen.cb_focus_scale)
            val pressScale = resolveFloatResource(context, R.dimen.cb_press_scale)
            var isPressed = false
            fun applyFocusState(focused: Boolean) {
                brickBackground.setStroke(
                    if (focused) focusStrokeWidth else 0,
                    focusColor,
                )
                root.animate().cancel()
                root.animate()
                    .scaleX(if (focused) focusScale else 1f)
                    .scaleY(if (focused) focusScale else 1f)
                    .setDuration(CARD_MOTION_MS)
                    .setInterpolator(AccelerateDecelerateInterpolator())
                    .start()
            }
            fun animateScale(scale: Float) {
                root.animate().cancel()
                root.animate()
                    .scaleX(scale)
                    .scaleY(scale)
                    .setDuration(CARD_MOTION_MS)
                    .setInterpolator(AccelerateDecelerateInterpolator())
                    .start()
            }

            if (root.hasFocus()) {
                applyFocusState(true)
            } else {
                brickBackground.setStroke(0, 0)
            }
            root.setOnFocusChangeListener { _, hasFocus ->
                applyFocusState(hasFocus)
                if (!isPressed) animateScale(if (hasFocus) focusScale else 1f)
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
