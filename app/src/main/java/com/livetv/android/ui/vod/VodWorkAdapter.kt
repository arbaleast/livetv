package com.livetv.android.ui.vod

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R
import com.livetv.android.databinding.ItemVodWorkBinding
import com.livetv.android.domain.vod.VodWorkSummary

/**
 * L1 作品卡片列表（ui/vod）。海报经 [VodPosterLoader] 隔离加载并在回收时取消；
 * 只在点击时把作品摘要交给宿主， Adapter 自身不持有网络或业务状态。
 */
class VodWorkAdapter(
    private val posterLoader: VodPosterLoader,
    private val onClick: (VodWorkSummary) -> Unit,
) : ListAdapter<VodWorkSummary, VodWorkAdapter.WorkHolder>(Diff) {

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
            posterLoader.load(work.posterUrl, binding.vodWorkPoster)
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(getItem(pos))
            }
        }
    }
}
