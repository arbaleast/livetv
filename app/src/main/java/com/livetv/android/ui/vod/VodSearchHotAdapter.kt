package com.livetv.android.ui.vod

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.databinding.ItemVodSearchHotBinding
import com.livetv.android.domain.vod.ui.VodSearchHotDiscoveryPolicy
import com.livetv.android.domain.vod.ui.VodSearchHotEntry
import com.livetv.android.domain.vod.ui.VodSearchHotItem

/** 搜索页热门影视纯文本排行适配器，点击词条直接回填并提交搜索。 */
class VodSearchHotAdapter(
    private val onClick: (VodSearchHotItem) -> Unit,
) : RecyclerView.Adapter<VodSearchHotAdapter.Holder>() {

    private var items: List<VodSearchHotEntry<VodSearchHotItem>> = emptyList()
    private var upFocusId: Int = View.NO_ID

    fun submit(entries: List<VodSearchHotEntry<VodSearchHotItem>>, upFocusId: Int) {
        this.items = entries
        this.upFocusId = upFocusId
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemVodSearchHotBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return Holder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], upFocusId, onClick)
    }

    class Holder(private val binding: ItemVodSearchHotBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(
            entry: VodSearchHotEntry<VodSearchHotItem>,
            upFocusId: Int,
            onClick: (VodSearchHotItem) -> Unit,
        ) {
            val title = entry.value.title
            binding.vodSearchHotRank.text = entry.rank.toString()
            binding.vodSearchHotTitle.text = title
            binding.vodSearchHotSubtitle.text = entry.value.subtitle
            binding.vodSearchHotSubtitle.visibility =
                if (entry.value.subtitle.isEmpty()) View.GONE else View.VISIBLE
            binding.root.nextFocusUpId = upFocusId
            binding.root.contentDescription = listOf(title, entry.value.subtitle)
                .filter { it.isNotEmpty() }
                .joinToString("，")
            binding.root.setOnClickListener { onClick(entry.value) }
        }
    }
}
