package com.livetv.android.ui.vod

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R
import com.livetv.android.databinding.ItemVodEpisodeBinding
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodEpisodeSourceStatus
import com.livetv.android.domain.vod.ui.VodEpisodeStatusPresentation

/**
 * L2 选集格列表（ui/vod）。当前选中态与按季来源四态均通过局部 payload 刷新，
 * 避免整表闪烁或丢失焦点；全部四态均保持乐观可点击。
 */
class VodEpisodeAdapter(
    private val onClick: (VodEpisode) -> Unit,
) : ListAdapter<VodEpisode, VodEpisodeAdapter.EpisodeHolder>(Diff) {

    private var selectedRef: VodEpisodeRef? = null
    private var sourceStatuses: Map<Int, VodEpisodeSourceStatus> = emptyMap()

    private object Diff : DiffUtil.ItemCallback<VodEpisode>() {
        override fun areItemsTheSame(oldItem: VodEpisode, newItem: VodEpisode): Boolean =
            oldItem.ref == newItem.ref

        override fun areContentsTheSame(oldItem: VodEpisode, newItem: VodEpisode): Boolean =
            oldItem == newItem
    }

    fun setSelected(ref: VodEpisodeRef?) {
        val previous = selectedRef
        if (previous == ref) return
        selectedRef = ref
        if (previous != null) {
            val prevIdx = indexOfRef(previous)
            if (prevIdx in 0 until itemCount) notifyItemChanged(prevIdx)
        }
        if (ref != null) {
            val idx = indexOfRef(ref)
            if (idx in 0 until itemCount) notifyItemChanged(idx)
        }
    }

    /** 仅对来源状态发生变化的剧集项派发 payload 局部刷新，不重置滚动或焦点。 */
    fun updateSourceStatuses(statuses: Map<Int, VodEpisodeSourceStatus>) {
        val previous = sourceStatuses
        sourceStatuses = statuses
        for (i in 0 until itemCount) {
            val epNum = i + 1
            if (previous[epNum] != statuses[epNum]) {
                notifyItemChanged(i, PAYLOAD_SOURCE_STATUS)
            }
        }
    }

    private fun indexOfRef(ref: VodEpisodeRef): Int {
        for (i in 0 until itemCount) {
            if (getItem(i).ref == ref) return i
        }
        return RecyclerView.NO_POSITION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EpisodeHolder {
        val binding = ItemVodEpisodeBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return EpisodeHolder(binding)
    }

    override fun onBindViewHolder(holder: EpisodeHolder, position: Int) {
        val item = getItem(position)
        holder.bind(item, item.ref == selectedRef, sourceStatuses[position + 1])
    }

    override fun onBindViewHolder(holder: EpisodeHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_SOURCE_STATUS }) {
            holder.bindStatus(sourceStatuses[position + 1], getItem(position).ref == selectedRef)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    inner class EpisodeHolder(val binding: ItemVodEpisodeBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(episode: VodEpisode, selected: Boolean, status: VodEpisodeSourceStatus?) {
            binding.vodEpisodeRoot.isSelected = selected
            binding.vodEpisodeRoot.isEnabled = VodEpisodeStatusPresentation.isClickable(status)
            binding.vodEpisodeRoot.isClickable = true
            binding.vodEpisodeText.text = episode.title
            bindStatus(status, selected)
            binding.vodEpisodeRoot.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(getItem(pos))
            }
        }

        fun bindStatus(status: VodEpisodeSourceStatus?, selected: Boolean) {
            val label = VodEpisodeStatusPresentation.labelFor(status)
            if (label == null) {
                binding.vodEpisodeStatus.visibility = View.GONE
                return
            }
            binding.vodEpisodeStatus.visibility = View.VISIBLE
            binding.vodEpisodeStatus.text = label
            val colorRes = when {
                selected -> R.color.cb_inverse_text
                status == VodEpisodeSourceStatus.AVAILABLE -> R.color.cb_on_dark_text
                status == VodEpisodeSourceStatus.NO_MATCH -> R.color.cb_drawer_text_tertiary
                else -> R.color.cb_drawer_text_secondary
            }
            binding.vodEpisodeStatus.setTextColor(ContextCompat.getColor(binding.root.context, colorRes))
        }
    }

    companion object {
        private const val PAYLOAD_SOURCE_STATUS = "payload_source_status"
    }
}
