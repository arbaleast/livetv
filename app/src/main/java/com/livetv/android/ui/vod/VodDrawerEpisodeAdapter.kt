package com.livetv.android.ui.vod

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.databinding.ItemVodDrawerEpisodeBinding

/** 选集抽屉单列轻量展示项（不耦合领域实体）。 */
data class VodDrawerEpisodeItem(
    val episodeIndex: Int,
    val title: String,
    val isCurrent: Boolean,
)

/**
 * VOD L3 右侧悬浮暗玻璃选集抽屉适配器（对齐直播选台材质，单列 >=48dp 触控行）。
 */
class VodDrawerEpisodeAdapter(
    private val onEpisodeClick: (Int) -> Unit,
) : RecyclerView.Adapter<VodDrawerEpisodeAdapter.EpisodeViewHolder>() {

    private var items: List<VodDrawerEpisodeItem> = emptyList()

    fun submitItems(newItems: List<VodDrawerEpisodeItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EpisodeViewHolder {
        val binding = ItemVodDrawerEpisodeBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return EpisodeViewHolder(binding)
    }

    override fun onBindViewHolder(holder: EpisodeViewHolder, position: Int) {
        val item = items[position]
        holder.binding.vodDrawerEpisodeRoot.isSelected = item.isCurrent
        holder.binding.vodDrawerEpisodeTitle.text = item.title
        holder.binding.vodDrawerEpisodeStatus.visibility = if (item.isCurrent) View.VISIBLE else View.GONE
        holder.binding.vodDrawerEpisodeDot.visibility = if (item.isCurrent) View.VISIBLE else View.GONE
        holder.binding.vodDrawerEpisodeRoot.setOnClickListener {
            onEpisodeClick(item.episodeIndex)
        }
    }

    override fun getItemCount(): Int = items.size

    class EpisodeViewHolder(val binding: ItemVodDrawerEpisodeBinding) :
        RecyclerView.ViewHolder(binding.root)
}
