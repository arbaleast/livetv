package com.livetv.android.ui.vod

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R
import com.livetv.android.databinding.ItemVodCatalogFooterBinding
import com.livetv.android.domain.vod.ui.VodCatalogFooterState
import com.livetv.android.domain.vod.ui.VodCatalogFooterStatus

/**
 * L1 分页 Footer 适配器（四态：IDLE 隐藏 / LOADING / ERROR 可重试 / EXHAUSTED）。
 *
 * 与 [VodWorkAdapter] 通过 ConcatAdapter 组合，作品卡片逻辑保持独立；
 * ERROR 点击透传精确失败页码，由控制器移除失败标记后按原页重试。
 */
class VodCatalogFooterAdapter(
    private val onRetry: (Int) -> Unit,
) : RecyclerView.Adapter<VodCatalogFooterAdapter.FooterHolder>() {

    var state: VodCatalogFooterState = VodCatalogFooterState()
        set(value) {
            if (field == value) return
            val oldCount = itemCount
            field = value
            val newCount = itemCount
            when {
                oldCount == 0 && newCount == 1 -> notifyItemInserted(0)
                oldCount == 1 && newCount == 0 -> notifyItemRemoved(0)
                oldCount == 1 && newCount == 1 -> notifyItemChanged(0)
            }
        }

    override fun getItemCount(): Int =
        if (state.status == VodCatalogFooterStatus.IDLE) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FooterHolder =
        FooterHolder(ItemVodCatalogFooterBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: FooterHolder, position: Int) {
        holder.bind(state, onRetry)
    }

    class FooterHolder(
        private val binding: ItemVodCatalogFooterBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(state: VodCatalogFooterState, onRetry: (Int) -> Unit) {
            val loading = state.status == VodCatalogFooterStatus.LOADING
            binding.vodCatalogFooterProgress.visibility = if (loading) View.VISIBLE else View.GONE
            binding.vodCatalogFooterText.text = when (state.status) {
                VodCatalogFooterStatus.IDLE -> ""
                VodCatalogFooterStatus.LOADING -> binding.root.context.getString(R.string.vod_catalog_footer_loading)
                VodCatalogFooterStatus.ERROR -> binding.root.context.getString(R.string.vod_catalog_footer_error)
                VodCatalogFooterStatus.EXHAUSTED -> binding.root.context.getString(R.string.vod_catalog_footer_exhausted)
            }
            val retryPage = if (state.status == VodCatalogFooterStatus.ERROR) state.failedPage else null
            binding.root.isClickable = retryPage != null
            binding.root.isFocusable = retryPage != null
            binding.root.setOnClickListener(
                if (retryPage != null) {
                    View.OnClickListener { onRetry(retryPage) }
                } else {
                    null
                },
            )
        }
    }
}
