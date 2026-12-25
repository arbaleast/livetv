package com.livetv.android.ui.vod

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R
import com.livetv.android.databinding.ItemVodSearchSuggestBinding
import com.livetv.android.domain.vod.ui.VodSearchSuggestItem

/** 搜索页本地输入联想列表适配器，不触发任何网络请求。 */
class VodSearchSuggestAdapter(
    private val onClick: (VodSearchSuggestItem) -> Unit,
) : RecyclerView.Adapter<VodSearchSuggestAdapter.Holder>() {

    private var items: List<VodSearchSuggestItem> = emptyList()

    fun submit(newItems: List<VodSearchSuggestItem>) {
        if (items == newItems) return
        items = newItems
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemVodSearchSuggestBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return Holder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], onClick)
    }

    class Holder(private val binding: ItemVodSearchSuggestBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: VodSearchSuggestItem, onClick: (VodSearchSuggestItem) -> Unit) {
            binding.vodSearchSuggestTitle.text = item.title
            binding.vodSearchSuggestLabel.text = item.label
            binding.vodSearchSuggestLabel.visibility =
                if (item.label.isEmpty()) View.GONE else View.VISIBLE
            binding.root.nextFocusUpId = R.id.vodSearchInput
            binding.root.contentDescription = if (item.label.isEmpty()) {
                item.title
            } else {
                "${item.title}，${item.label}"
            }
            binding.root.setOnClickListener { onClick(item) }
        }
    }
}
