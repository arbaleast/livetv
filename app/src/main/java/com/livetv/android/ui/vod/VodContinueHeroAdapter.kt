package com.livetv.android.ui.vod

import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R
import com.livetv.android.databinding.ItemVodContinueHeroCardBinding
import com.livetv.android.domain.vod.VodContinueHeroPolicy
import com.livetv.android.domain.vod.VodContinueWatchingItem
import com.livetv.android.domain.vod.VodHeroBackdropKind
import com.livetv.android.domain.vod.VodWatchHistoryPolicy

/**
 * 手机竖屏影视首页「继续观看」Hero Carousel 适配器。
 *
 * 与历史列表页的 VodHistoryListAdapter 完全独立；通过 MaskableFrameLayout 的可见宽度占比
 * 驱动前景淡出，点击按主展开卡/窄卡分流，长按保留统一管理入口。
 */
class VodContinueHeroAdapter(
    private val posterLoader: VodPosterLoader = VodPosterLoader(),
    private val onClick: (VodContinueWatchingItem) -> Unit,
    private val onExpand: (Int) -> Unit,
    private val onLongClick: (VodContinueWatchingItem) -> Unit,
) : ListAdapter<VodContinueWatchingItem, VodContinueHeroAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        VodContinueBlurCache.ensureRegistered(parent.context)
        val binding = ItemVodContinueHeroCardBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return Holder(binding, posterLoader, onClick, onExpand, onLongClick)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        when {
            payloads.contains(PAYLOAD_PROGRESS) -> holder.bindProgress(getItem(position))
            payloads.contains(PAYLOAD_CONTENT) -> holder.bindContent(getItem(position))
            else -> holder.bind(getItem(position))
        }
    }

    override fun onViewRecycled(holder: Holder) {
        holder.recycle()
        super.onViewRecycled(holder)
    }

    fun release() {
        posterLoader.shutdown()
    }

    class Holder(
        private val binding: ItemVodContinueHeroCardBinding,
        private val posterLoader: VodPosterLoader,
        private val onClick: (VodContinueWatchingItem) -> Unit,
        private val onExpand: (Int) -> Unit,
        private val onLongClick: (VodContinueWatchingItem) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {
        private val card = binding.root
        private val backdrop: ImageView = binding.vodHeroBackdrop
        private val blurredBackdrop: ImageView = binding.vodHeroBlurredBackdrop
        private val backdropDim: View = binding.vodHeroBackdropDim
        private val scrim: View = binding.vodHeroScrim
        private val fallbackPoster: ImageView = binding.vodHeroFallbackPoster
        private val contentOverlay: View = binding.vodHeroContentOverlay
        private val titleLogo: ImageView = binding.vodHeroTitleLogo
        private val title: TextView = binding.vodHeroTitle
        private val meta: TextView = binding.vodHeroMeta
        private val progress: ProgressBar = binding.vodHeroProgress

        private var visibleRatio: Float = 0f
        private var boundKey: String? = null
        private var boundSiteKey: String? = null
        private var boundBackdropUrl: String? = null
        private var boundPosterUrl: String? = null
        private var boundLogoUrl: String? = null
        private var artworkGeneration: Long = 0L
        private var logoGeneration: Long = 0L

        init {
            card.setOnClickListener {
                val position = bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION) return@setOnClickListener
                val item = currentItem(position) ?: return@setOnClickListener
                if (VodContinueHeroPolicy.isExpandedCard(visibleRatio)) {
                    onClick(item)
                } else {
                    onExpand(position)
                }
            }
            card.setOnLongClickListener {
                val position = bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION) return@setOnLongClickListener true
                currentItem(position)?.let(onLongClick)
                true
            }
            card.setOnMaskChangedListener { maskRect: RectF ->
                applyMaskState(maskRect)
            }
        }

        private fun currentItem(position: Int): VodContinueWatchingItem? {
            val adapter = bindingAdapter as? VodContinueHeroAdapter ?: return null
            return if (position in 0 until adapter.itemCount) adapter.currentList[position] else null
        }

        fun bind(item: VodContinueWatchingItem) {
            val entry = item.entry
            val workKey = entry.workKey
            val siteKey = entry.originSiteKey ?: "tmdb"
            val sameWork = boundKey == workKey
            val sameArtwork = sameWork &&
                boundSiteKey == siteKey &&
                boundBackdropUrl == entry.backdropUrl &&
                boundPosterUrl == entry.posterUrl
            val sameLogo = sameWork &&
                boundSiteKey == siteKey &&
                boundLogoUrl == entry.titleLogoUrl

            if (!sameWork) {
                artworkGeneration += 1L
                logoGeneration += 1L
                visibleRatio = 0f
            } else {
                if (!sameArtwork) artworkGeneration += 1L
                if (!sameLogo) logoGeneration += 1L
            }
            val artworkGen = artworkGeneration
            val logoGen = logoGeneration

            if (!sameArtwork) resetArtwork()
            if (!sameLogo) resetTitleLogo()
            boundKey = workKey
            boundSiteKey = siteKey
            boundBackdropUrl = entry.backdropUrl
            boundPosterUrl = entry.posterUrl
            boundLogoUrl = entry.titleLogoUrl

            bindContent(item)
            if (!sameLogo) bindTitleLogo(item, logoGen)
            if (!sameArtwork) bindArtwork(item, entry.backdropUrl, entry.posterUrl, artworkGen)
            if (!sameWork || !sameArtwork) applyInitialMask(workKey, artworkGen)
        }

        private fun resetArtwork() {
            posterLoader.cancel(backdrop)
            posterLoader.cancel(blurredBackdrop)
            posterLoader.cancel(fallbackPoster)
            backdrop.setImageDrawable(null)
            blurredBackdrop.setImageDrawable(null)
            fallbackPoster.setImageResource(R.drawable.vod_poster_placeholder)
            blurredBackdrop.visibility = View.GONE
            backdropDim.visibility = View.GONE
            fallbackPoster.visibility = View.GONE
            setContentPaddingForPoster(false)
        }

        private fun resetTitleLogo() {
            posterLoader.cancel(titleLogo)
            titleLogo.setImageDrawable(null)
            titleLogo.visibility = View.GONE
            title.visibility = View.VISIBLE
        }

        /**
         * 布局完成时直接用真实可见区域初始化遮罩；仅未测量时延迟到下一帧，
         * 并校验 workKey 与 artwork generation，避免旧卡片回包或旧帧闪回。
         */
        private fun applyInitialMask(key: String, generation: Long) {
            if (card.width > 0 && card.height > 0) {
                val mask = card.maskRectF
                applyMaskState(
                    if (mask.width() > 0f) {
                        mask
                    } else {
                        RectF(0f, 0f, card.width.toFloat(), card.height.toFloat())
                    },
                )
            } else {
                card.post {
                    if (isCurrentArtwork(key, generation)) applyMaskState(card.maskRectF)
                }
            }
        }

        /** Payload 局部刷新：只更新文案/进度，不重置遮罩 alpha、translationX 或当前底图。 */
        fun bindProgress(item: VodContinueWatchingItem) {
            val display = VodWatchHistoryPolicy.displayEntry(item)
            val summary = VodWatchHistoryPolicy.breakpointSummary(display)
            meta.text = if (summary.isBlank()) "" else "▶ $summary"
            val validDuration = VodWatchHistoryPolicy.hasValidDuration(display)
            progress.visibility = if (validDuration) View.VISIBLE else View.GONE
            if (validDuration) {
                progress.progress = VodWatchHistoryPolicy.progressPercent(display)
            }
        }

        fun bindContent(item: VodContinueWatchingItem) {
            val display = VodWatchHistoryPolicy.displayEntry(item)
            title.text = VodWatchHistoryPolicy.displayTitle(display)
            bindProgress(item)
        }

        private fun bindTitleLogo(item: VodContinueWatchingItem, generation: Long) {
            val entry = item.entry
            val logoUrl = entry.titleLogoUrl
            if (logoUrl.isNullOrBlank()) return
            posterLoader.load(
                siteKey = entry.originSiteKey ?: "tmdb",
                url = logoUrl,
                view = titleLogo,
                targetWidthPx = card.resources.getDimensionPixelSize(R.dimen.vod_continue_hero_logo_max_width),
                targetHeightPx = card.resources.getDimensionPixelSize(R.dimen.vod_continue_hero_logo_max_height),
                onResult = { ok ->
                    if (!isCurrentLogo(entry.workKey, generation)) return@load
                    if (ok) {
                        titleLogo.visibility = View.VISIBLE
                        title.visibility = View.GONE
                    } else {
                        titleLogo.visibility = View.GONE
                        title.visibility = View.VISIBLE
                    }
                },
            )
        }

        private fun bindArtwork(
            item: VodContinueWatchingItem,
            backdropUrl: String?,
            posterUrl: String?,
            generation: Long,
        ) {
            val entry = item.entry
            val kind = VodContinueHeroPolicy.backdropKind(backdropUrl, posterUrl)
            when (kind) {
                VodHeroBackdropKind.BACKDROP -> {
                    backdrop.visibility = View.VISIBLE
                    setContentPaddingForPoster(false)
                    loadBackdrop(item, generation)
                }
                VodHeroBackdropKind.BLURRED_POSTER -> {
                    backdrop.visibility = View.GONE
                    setContentPaddingForPoster(true)
                    loadPosterFallback(item, generation)
                }
                VodHeroBackdropKind.NONE -> {
                    backdrop.visibility = View.GONE
                    fallbackPoster.visibility = View.GONE
                    blurredBackdrop.visibility = View.GONE
                    backdropDim.visibility = View.GONE
                    setContentPaddingForPoster(false)
                }
            }
        }

        private fun loadBackdrop(item: VodContinueWatchingItem, generation: Long) {
            val entry = item.entry
            val url = entry.backdropUrl ?: return
            val targetWidth = minOf(
                card.width.takeIf { it > 0 } ?: card.resources.displayMetrics.widthPixels,
                HERO_BACKDROP_TARGET_WIDTH_PX,
            )
            val targetHeight = minOf(
                card.height.takeIf { it > 0 }
                    ?: card.resources.getDimensionPixelSize(R.dimen.vod_continue_hero_card_height),
                HERO_BACKDROP_TARGET_HEIGHT_PX,
            )
            posterLoader.load(
                siteKey = entry.originSiteKey ?: "tmdb",
                url = url,
                view = backdrop,
                targetWidthPx = targetWidth,
                targetHeightPx = targetHeight,
                onResult = { ok ->
                    if (!isCurrentArtwork(entry.workKey, generation)) return@load
                    if (ok) {
                        backdrop.visibility = View.VISIBLE
                        fallbackPoster.visibility = View.GONE
                        blurredBackdrop.visibility = View.GONE
                        backdropDim.visibility = View.GONE
                        setContentPaddingForPoster(false)
                    } else {
                        backdrop.visibility = View.GONE
                        setContentPaddingForPoster(true)
                        loadPosterFallback(item, generation)
                    }
                },
            )
        }

        private fun loadPosterFallback(item: VodContinueWatchingItem, generation: Long) {
            val entry = item.entry
            val posterUrl = entry.posterUrl
            if (posterUrl.isNullOrBlank()) {
                fallbackPoster.visibility = View.GONE
                setContentPaddingForPoster(false)
                return
            }
            fallbackPoster.visibility = View.VISIBLE
            setContentPaddingForPoster(true)
            blurredBackdrop.visibility = View.GONE
            backdropDim.visibility = View.GONE
            val targetWidth = card.resources.getDimensionPixelSize(R.dimen.vod_continue_hero_poster_width)
            val targetHeight = card.resources.getDimensionPixelSize(R.dimen.vod_continue_hero_poster_height)
            posterLoader.load(
                siteKey = entry.originSiteKey ?: "tmdb",
                url = posterUrl,
                view = fallbackPoster,
                targetWidthPx = targetWidth,
                targetHeightPx = targetHeight,
                onResult = { ok ->
                    if (!isCurrentArtwork(entry.workKey, generation) || !ok) return@load
                    val bitmap = (fallbackPoster.drawable as? BitmapDrawable)?.bitmap
                        ?: return@load
                    val key = VodPosterCaches.get(card.context).cacheKey(
                        entry.originSiteKey ?: "tmdb",
                        posterUrl,
                    )
                    val cached = VodContinueBlurCache.get(key)
                    if (cached != null) {
                        showBlurredBackdrop(cached)
                    } else {
                        VodContinueBlurCache.request(key, bitmap) { blurred ->
                            if (isCurrentArtwork(entry.workKey, generation) && blurred != null) {
                                showBlurredBackdrop(blurred)
                            }
                        }
                    }
                },
            )
        }

        private fun showBlurredBackdrop(bitmap: android.graphics.Bitmap) {
            blurredBackdrop.setImageBitmap(bitmap)
            blurredBackdrop.visibility = View.VISIBLE
            backdropDim.visibility = View.VISIBLE
        }

        private fun isCurrentArtwork(key: String, generation: Long): Boolean =
            boundKey == key && artworkGeneration == generation

        private fun isCurrentLogo(key: String, generation: Long): Boolean =
            boundKey == key && logoGeneration == generation

        /**
         * 横版底图模式下释放右侧整行宽度；只有兜底竖版小海报可见时才避让海报与间距，
         * 避免胶囊因固定大 paddingEnd 在右侧留白的情况下仍被提前省略。
         */
        private fun setContentPaddingForPoster(reservePoster: Boolean) {
            val end = card.resources.getDimensionPixelSize(
                if (reservePoster) {
                    R.dimen.vod_continue_hero_content_padding_end_with_poster
                } else {
                    R.dimen.vod_continue_hero_content_padding_end
                },
            )
            contentOverlay.setPadding(
                contentOverlay.paddingLeft,
                contentOverlay.paddingTop,
                end,
                contentOverlay.paddingBottom,
            )
        }

        private fun applyMaskState(maskRect: RectF) {
            val width = card.width
            val ratio = if (width > 0) maskRect.width() / width else 0f
            visibleRatio = ratio.coerceIn(0f, 1f)
            val alpha = VodContinueHeroPolicy.overlayAlpha(visibleRatio)
            contentOverlay.alpha = alpha
            scrim.alpha = alpha
            backdropDim.alpha = alpha
            fallbackPoster.alpha = alpha
            contentOverlay.translationX = maskRect.left
        }

        fun recycle() {
            artworkGeneration += 1L
            logoGeneration += 1L
            boundKey = null
            boundSiteKey = null
            boundBackdropUrl = null
            boundPosterUrl = null
            boundLogoUrl = null
            posterLoader.cancel(backdrop)
            posterLoader.cancel(blurredBackdrop)
            posterLoader.cancel(fallbackPoster)
            posterLoader.cancel(titleLogo)
        }
    }

    companion object {
        private const val PAYLOAD_PROGRESS = "vod_continue_progress"
        private const val PAYLOAD_CONTENT = "vod_continue_content"
        private const val HERO_BACKDROP_TARGET_WIDTH_PX = 640
        private const val HERO_BACKDROP_TARGET_HEIGHT_PX = 360

        private val DIFF = object : DiffUtil.ItemCallback<VodContinueWatchingItem>() {
            override fun areItemsTheSame(
                oldItem: VodContinueWatchingItem,
                newItem: VodContinueWatchingItem,
            ): Boolean = oldItem.entry.workKey == newItem.entry.workKey

            override fun areContentsTheSame(
                oldItem: VodContinueWatchingItem,
                newItem: VodContinueWatchingItem,
            ): Boolean = oldItem == newItem

            override fun getChangePayload(
                oldItem: VodContinueWatchingItem,
                newItem: VodContinueWatchingItem,
            ): Any? {
                val oldEntry = oldItem.entry
                val newEntry = newItem.entry
                val sameIdentity = oldEntry.workKey == newEntry.workKey &&
                    oldEntry.posterUrl == newEntry.posterUrl &&
                    oldEntry.backdropUrl == newEntry.backdropUrl &&
                    oldEntry.titleLogoUrl == newEntry.titleLogoUrl &&
                    oldEntry.originSiteKey == newEntry.originSiteKey &&
                    oldEntry.mediaType == newEntry.mediaType &&
                    oldEntry.categoryId == newEntry.categoryId
                return when {
                    !sameIdentity -> null
                    oldEntry.title != newEntry.title -> PAYLOAD_CONTENT
                    else -> PAYLOAD_PROGRESS
                }
            }
        }
    }
}
