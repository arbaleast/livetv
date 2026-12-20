package com.livetv.android.ui.vod

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.databinding.ItemVodEpisodeBinding
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef

/**
 * L2 选集格列表（ui/vod）。当前选中态是进程内的视图事实，由宿主在切集后调用
 * [setSelected] 更新；Adapter 不持有播放会话，也不自行决定切集行为。
 */
class VodEpisodeAdapter(
    private val onClick: (VodEpisode) -> Unit,
) : ListAdapter<VodEpisode, VodEpisodeAdapter.EpisodeHolder>(Diff) {

    private var selectedRef: VodEpisodeRef? = null

    private object Diff : DiffUtil.ItemCallback<VodEpisode>() {
        override fun areItemsTheSame(oldItem: VodEpisode, newItem: VodEpisode): Boolean =
            oldItem.ref == newItem.ref

        override fun areContentsTheSame(oldItem: VodEpisode, newItem: VodEpisode): Boolean =
            oldItem == newItem
    }

    fun setSelected(ref: VodEpisodeRef?) {
        val previous = selectedRef
        selectedRef = ref
        if (previous != null && previous != ref) {
            notifyItemChanged(indexOfRef(previous))
        }
        if (ref != null) notifyItemChanged(indexOfRef(ref))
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

    override fun onBindViewHolder(holder: EpisodeHolder, position: Int) =
        holder.bind(getItem(position), getItem(position).ref == selectedRef)

    inner class EpisodeHolder(val binding: ItemVodEpisodeBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(episode: VodEpisode, selected: Boolean) {
            binding.vodEpisodeText.text = episode.title
            binding.vodEpisodeText.isSelected = selected
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(getItem(pos))
            }
        }
    }
}
