package com.livetv.android.ui.vod

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.databinding.ItemVodDrawerEpisodeBinding
import com.livetv.android.domain.vod.ui.VodSourceDrawerItem
import com.livetv.android.domain.vod.ui.VodSourceDrawerPolicy

/**
 * VOD L3 右侧悬浮暗玻璃「选源线路」抽屉适配器（直接复用 `ItemVodDrawerEpisodeBinding` 材质与触控行高）。
 */
class VodDrawerSourceAdapter(
    private val onSourceClick: (VodSourceDrawerItem) -> Unit,
) : RecyclerView.Adapter<VodDrawerSourceAdapter.SourceViewHolder>() {

    private sealed interface Row {
        data class Source(val item: VodSourceDrawerItem, val title: String) : Row
        data class Hint(val text: String) : Row
    }

    private var rows: List<Row> = emptyList()

    fun submit(
        items: List<VodSourceDrawerItem>,
        showingAllGroups: Boolean,
        isSearchingMore: Boolean,
    ) {
        val next = ArrayList<Row>(items.size + 1)
        items.forEach { item ->
            next += Row.Source(item, VodSourceDrawerPolicy.formatRowTitle(item, showingAllGroups))
        }
        when {
            isSearchingMore -> next += Row.Hint("正在检索更多线路…")
            items.isEmpty() -> next += Row.Hint("暂无其他线路")
        }
        rows = next
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SourceViewHolder {
        val binding = ItemVodDrawerEpisodeBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return SourceViewHolder(binding)
    }

    override fun onBindViewHolder(holder: SourceViewHolder, position: Int) {
        val binding = holder.binding
        when (val row = rows[position]) {
            is Row.Source -> {
                val item = row.item
                binding.vodDrawerEpisodeRoot.isEnabled = true
                binding.vodDrawerEpisodeRoot.isClickable = true
                binding.vodDrawerEpisodeRoot.isSelected = item.isCurrent
                binding.vodDrawerEpisodeRoot.alpha = if (item.isFailed && !item.isCurrent) 0.55f else 1f
                binding.vodDrawerEpisodeTitle.text = row.title
                when {
                    item.isCurrent -> {
                        binding.vodDrawerEpisodeStatus.text = "当前"
                        binding.vodDrawerEpisodeStatus.visibility = View.VISIBLE
                        binding.vodDrawerEpisodeDot.visibility = View.VISIBLE
                    }
                    item.isFailed -> {
                        binding.vodDrawerEpisodeStatus.text = "曾失败"
                        binding.vodDrawerEpisodeStatus.visibility = View.VISIBLE
                        binding.vodDrawerEpisodeDot.visibility = View.GONE
                    }
                    else -> {
                        binding.vodDrawerEpisodeStatus.visibility = View.GONE
                        binding.vodDrawerEpisodeDot.visibility = View.GONE
                    }
                }
                binding.vodDrawerEpisodeRoot.setOnClickListener {
                    onSourceClick(item)
                }
            }
            is Row.Hint -> {
                binding.vodDrawerEpisodeRoot.isEnabled = false
                binding.vodDrawerEpisodeRoot.isClickable = false
                binding.vodDrawerEpisodeRoot.isSelected = false
                binding.vodDrawerEpisodeRoot.alpha = 0.6f
                binding.vodDrawerEpisodeTitle.text = row.text
                binding.vodDrawerEpisodeStatus.visibility = View.GONE
                binding.vodDrawerEpisodeDot.visibility = View.GONE
                binding.vodDrawerEpisodeRoot.setOnClickListener(null)
            }
        }
    }

    override fun getItemCount(): Int = rows.size

    class SourceViewHolder(val binding: ItemVodDrawerEpisodeBinding) :
        RecyclerView.ViewHolder(binding.root)
}
