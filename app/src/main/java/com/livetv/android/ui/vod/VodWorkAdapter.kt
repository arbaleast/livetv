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
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): WorkHolder {
        val binding = ItemVodWorkBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return WorkHolder(binding)
    }

    override fun onBindViewHolder(holder: WorkHolder, position: Int) =
        holder.bind(getItem(position))

    override fun onViewRecycled(holder: WorkHolder) {
        posterLoader.cancel(holder.binding.vodWorkPoster)
        holder.binding.vodWorkPoster.setImageResource(R.drawable.vod_poster_placeholder)
    }

    inner class WorkHolder(val binding: ItemVodWorkBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(work: VodWorkSummary) {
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

            val targetW = posterTargetWidthPx
            if (postersEnabled) {
                posterLoader.load(
                    siteKey = work.siteKey,
                    url = work.posterUrl,
                    view = binding.vodWorkPoster,
                    targetWidthPx = targetW,
                    targetHeightPx = targetW * 3 / 2,
                    memoryOnly = memoryOnlyPosterLoads,
                )
            } else {
                posterLoader.cancel(binding.vodWorkPoster)
                binding.vodWorkPoster.setImageResource(R.drawable.vod_poster_placeholder)
            }
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onClick(getItem(pos), binding.vodWorkPoster)
                }
            }
        }
    }
}
