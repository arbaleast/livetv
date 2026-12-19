package com.livetv.android.ui.shared

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.databinding.ItemMobilePlayerDrawerHeaderBinding
import com.livetv.android.databinding.ItemMobilePlayerDrawerChannelBinding
import com.livetv.android.databinding.ItemPlayerDrawerChannelBinding
import com.livetv.android.databinding.ItemPlayerDrawerHeaderBinding
import com.livetv.android.domain.model.Channel
import com.livetv.android.util.ChannelTitlePolicy

/**
 * 播放页"频道列表"抽屉的适配器：分类标题 + 频道条目。
 *
 * 当前正在播放的频道会显示"播放中"标记（由纯模型 `ChannelDrawerModel` 决定）。
 */
class ChannelDrawerAdapter(
    rows: List<ChannelDrawerRow> = emptyList(),
    private val mobileStyle: Boolean = false,
    private val onChannelClick: (Channel) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var rows: List<ChannelDrawerRow> = rows

    /** 原地更新抽屉行数据，复用 ViewHolder 池，避免每次打开抽屉重建 Adapter。 */
    fun updateRows(newRows: List<ChannelDrawerRow>) {
        rows = newRows
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is ChannelDrawerRow.CategoryHeader -> TYPE_HEADER
        is ChannelDrawerRow.ChannelItem -> TYPE_CHANNEL
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_HEADER -> if (mobileStyle) {
                val binding = ItemMobilePlayerDrawerHeaderBinding.inflate(inflater, parent, false)
                HeaderViewHolder(binding.root, binding.drawerCategoryName)
            } else {
                val binding = ItemPlayerDrawerHeaderBinding.inflate(inflater, parent, false)
                HeaderViewHolder(binding.root, binding.drawerCategoryName)
            }

            else -> if (mobileStyle) {
                val binding = ItemMobilePlayerDrawerChannelBinding.inflate(inflater, parent, false)
                ChannelViewHolder(
                    binding.root,
                    binding.drawerChannelName,
                    binding.drawerChannelSubtitle,
                    binding.drawerChannelPlaying,
                    onChannelClick,
                )
            } else {
                val binding = ItemPlayerDrawerChannelBinding.inflate(inflater, parent, false)
                ChannelViewHolder(
                    binding.root,
                    binding.drawerChannelName,
                    null,
                    binding.drawerChannelPlaying,
                    onChannelClick,
                )
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is ChannelDrawerRow.CategoryHeader -> (holder as HeaderViewHolder).bind(row)
            is ChannelDrawerRow.ChannelItem -> (holder as ChannelViewHolder).bind(row)
        }
    }

    class HeaderViewHolder(
        root: View,
        private val categoryNameView: TextView,
    ) : RecyclerView.ViewHolder(root) {

        fun bind(header: ChannelDrawerRow.CategoryHeader) {
            categoryNameView.text = header.categoryName
        }
    }

    class ChannelViewHolder(
        root: View,
        private val nameView: TextView,
        private val subtitleView: TextView?,
        private val playingView: View,
        private val onChannelClick: (Channel) -> Unit,
    ) : RecyclerView.ViewHolder(root) {

        fun bind(item: ChannelDrawerRow.ChannelItem) {
            itemView.isSelected = item.isCurrent
            val (primary, subtitle) = ChannelTitlePolicy.splitStationAndSubtitle(item.channel.name)
            if (subtitleView != null) {
                nameView.text = primary
                nameView.typeface = Typeface.DEFAULT_BOLD
                if (subtitle.isNotEmpty()) {
                    subtitleView.text = subtitle
                    subtitleView.visibility = View.VISIBLE
                } else {
                    subtitleView.text = ""
                    subtitleView.visibility = View.GONE
                }
            } else {
                nameView.text = if (subtitle.isNotEmpty()) "$primary  $subtitle" else primary
                nameView.typeface = if (item.isCurrent) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            playingView.visibility =
                if (item.isCurrent) View.VISIBLE else View.GONE
            itemView.setOnClickListener { onChannelClick(item.channel) }
        }
    }

    companion object {
        const val TYPE_HEADER = 0
        const val TYPE_CHANNEL = 1
    }
}
