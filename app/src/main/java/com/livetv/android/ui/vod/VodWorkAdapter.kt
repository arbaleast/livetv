package com.livetv.android.ui.vod

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R
import com.livetv.android.databinding.ItemVodWorkBinding
import com.livetv.android.domain.vod.VodWorkSummary

/**
 * L1 作品卡片列表（ui/vod）。海报锁定 2:3 竖版比例并经 [VodPosterLoader] 隔离加载；
 * 纯片名、状态角标与弱化副信息分槽渲染，回收时取消离屏请求并恢复深炭占位图。
 */
class VodWorkAdapter(
    private val posterLoader: VodPosterLoader,
    private val onClick: (VodWorkSummary, ImageView) -> Unit,
) : ListAdapter<VodWorkSummary, VodWorkAdapter.WorkHolder>(Diff) {

    /** 卡片海报目标宽度（像素），由宿主按 3 列 / 5 列网格设置；高度按 2:3 推导，0 表示未设置。 */
    var posterTargetWidthPx: Int = 0
    /** 仅当前可见栏目允许发起海报请求，避免离屏栏目抢占低温取图队列。 */
    var postersEnabled: Boolean = true
    /** 滚动惯性期间为 true：海报只同步展示内存命中，未命中的磁盘/网络加载延后。 */
    var memoryOnlyPosterLoads: Boolean = false

    private object Diff : DiffUtil.ItemCallback<VodWorkSummary>() {
        override fun areItemsTheSame(oldItem: VodWorkSummary, newItem: VodWorkSummary): Boolean =
            oldItem.siteKey == newItem.siteKey && oldItem.workId == newItem.workId

        override fun areContentsTheSame(oldItem: VodWorkSummary, newItem: VodWorkSummary): Boolean =
            oldItem == newItem

        override fun getChangePayload(oldItem: VodWorkSummary, newItem: VodWorkSummary): Any? =
            vodWorkChangePayload(oldItem, newItem)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WorkHolder {
        val binding = ItemVodWorkBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return WorkHolder(binding)
    }

    override fun onBindViewHolder(holder: WorkHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(holder: WorkHolder, position: Int, payloads: MutableList<Any>) {
        if (isKnownVodWorkPayloadList(payloads)) {
            val work = getItem(position)
            if (payloads.any { it == PAYLOAD_REFRESH_METADATA }) holder.bindMetadata(work)
            if (payloads.any { it == VodWorkAdapter.PAYLOAD_REFRESH_POSTER }) holder.bindPoster(work)
        } else {
            holder.bind(getItem(position))
        }
    }

    override fun onViewRecycled(holder: WorkHolder) {
        posterLoader.reset(holder.binding.vodWorkPoster)
        holder.binding.vodWorkPoster.setImageResource(R.drawable.vod_poster_placeholder)
    }

    inner class WorkHolder(val binding: ItemVodWorkBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(work: VodWorkSummary) {
            bindMetadata(work)
            bindPoster(work)
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onClick(getItem(pos), binding.vodWorkPoster)
                }
            }
        }

        /** 仅更新标题、副标题与评分角标，不触碰海报绑定与图片加载。 */
        fun bindMetadata(work: VodWorkSummary) {
            binding.vodWorkTitle.text = work.title
            // 卡片仅展示单一主评分（TMDB 优先，缺失回退豆瓣，均缺失则隐藏占位）。
            val ratingBadge = work.primaryRatingText() ?: work.badgeText.takeIf { it.isNotBlank() }
            val hasBadge = !ratingBadge.isNullOrBlank()
            binding.vodWorkBadge.visibility = if (hasBadge) View.VISIBLE else View.GONE
            binding.vodWorkPosterScrim.visibility = if (hasBadge) View.VISIBLE else View.GONE
            binding.vodWorkBadge.text = ratingBadge.orEmpty()

            val hasSubtitle = work.subtitle.isNotBlank()
            binding.vodWorkSubtitle.visibility = if (hasSubtitle) View.VISIBLE else View.GONE
            binding.vodWorkSubtitle.text = work.subtitle
        }

        /** 仅刷新海报：不重绑文本、角标与点击监听，由复用策略决定跳过 / 保图 / 重置。 */
        fun bindPoster(work: VodWorkSummary) {
            val poster = binding.vodWorkPoster
            if (!postersEnabled) {
                posterLoader.reset(poster)
                poster.setImageResource(R.drawable.vod_poster_placeholder)
                return
            }
            val targetW = posterTargetWidthPx
            val targetH = targetW * 3 / 2
            val action = VodPosterReusePolicy.decide(
                state = posterLoader.targetState(poster),
                siteKey = work.siteKey,
                url = work.posterUrl,
                targetWidthPx = targetW,
                targetHeightPx = targetH,
            )
            if (action == VodPosterReuseAction.SKIP) return
            posterLoader.load(
                siteKey = work.siteKey,
                url = work.posterUrl,
                view = poster,
                targetWidthPx = targetW,
                targetHeightPx = targetH,
                keepExistingDrawable = action == VodPosterReuseAction.LOAD_KEEP_EXISTING,
                memoryOnly = memoryOnlyPosterLoads,
            )
        }
    }

    companion object {
        const val PAYLOAD_REFRESH_POSTER = "vod_refresh_poster"

        /** 仅携带海报局部刷新 payload 时才走轻量绑定，避免触发文本 / 监听全量重绑。 */
        internal fun isPosterRefreshOnly(payloads: List<Any>): Boolean =
            payloads.isNotEmpty() && payloads.all { it == PAYLOAD_REFRESH_POSTER }
    }
}

internal const val PAYLOAD_REFRESH_METADATA: String = "vod_refresh_metadata"

/**
 * 仅当作品身份与海报地址都未变化时，才允许走文本/角标局部刷新。
 * 海报地址变化必须返回 null 走完整 bind，确保海报重建不被跳过。
 */
internal fun vodWorkChangePayload(
    oldItem: VodWorkSummary,
    newItem: VodWorkSummary,
): String? {
    if (oldItem.siteKey != newItem.siteKey || oldItem.workId != newItem.workId) return null
    if (oldItem.posterUrl != newItem.posterUrl) return null
    return if (oldItem == newItem) null else PAYLOAD_REFRESH_METADATA
}

internal fun isKnownVodWorkPayloadList(payloads: List<Any>): Boolean =
    payloads.isNotEmpty() && payloads.all {
        it == VodWorkAdapter.PAYLOAD_REFRESH_POSTER || it == PAYLOAD_REFRESH_METADATA
    }
