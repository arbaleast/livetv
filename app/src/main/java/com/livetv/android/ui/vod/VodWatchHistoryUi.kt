package com.livetv.android.ui.vod

import android.content.Context
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.livetv.android.R
import com.livetv.android.domain.vod.VodContinueWatchingItem
import com.livetv.android.domain.vod.VodHistoryDayBucket
import com.livetv.android.domain.vod.VodWatchHistoryEntry
import com.livetv.android.domain.vod.VodWatchHistoryPolicy

class VodContinueWatchingAdapter(
    private val onClick: (VodContinueWatchingItem) -> Unit,
    private val onLongClick: (VodContinueWatchingItem) -> Unit,
) : RecyclerView.Adapter<VodContinueWatchingAdapter.Holder>() {

    private val posterLoader = VodPosterLoader()
    private var items: List<VodContinueWatchingItem> = emptyList()

    fun submit(list: List<VodContinueWatchingItem>) {
        items = list
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_vod_continue_card, parent, false)
        val width = (parent.resources.displayMetrics.widthPixels * 0.62f).toInt()
        val height = dp(parent.context, 70)
        view.layoutParams = RecyclerView.LayoutParams(width, height).apply {
            marginEnd = dp(parent.context, 10)
        }
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    fun release() {
        posterLoader.shutdown()
    }

    inner class Holder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val poster: ImageView = itemView.findViewById(R.id.vodContinuePoster)
        private val title: TextView = itemView.findViewById(R.id.vodContinueTitle)
        private val subtitle: TextView = itemView.findViewById(R.id.vodContinueSubtitle)
        private val progress: ProgressBar = itemView.findViewById(R.id.vodContinueProgress)

        init {
            itemView.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) onClick(items[position])
            }
            itemView.setOnLongClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    onLongClick(items[position])
                    true
                } else {
                    false
                }
            }
        }

        fun bind(item: VodContinueWatchingItem) {
            val entry = VodWatchHistoryPolicy.displayEntry(item)
            title.text = VodWatchHistoryPolicy.displayTitle(entry)
            subtitle.text = VodWatchHistoryPolicy.breakpointSummary(entry)
            val hasDuration = (entry.durationMs ?: 0L) > 0L
            progress.visibility = if (hasDuration) View.VISIBLE else View.GONE
            if (hasDuration) {
                progress.progress = VodWatchHistoryPolicy.progressPercent(entry)
            }
            posterLoader.load(
                siteKey = entry.originSiteKey ?: "tmdb",
                url = entry.posterUrl.orEmpty(),
                view = poster,
                targetWidthPx = dp(itemView.context, 38),
                targetHeightPx = dp(itemView.context, 57),
            )
        }
    }

    private fun dp(context: Context, value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        context.resources.displayMetrics,
    ).toInt()
}

sealed interface VodHistoryListRow {
    data class Header(val bucket: VodHistoryDayBucket) : VodHistoryListRow
    data class Entry(val entry: VodWatchHistoryEntry) : VodHistoryListRow
}

class VodHistoryListAdapter(
    private val onClick: (VodWatchHistoryEntry) -> Unit,
    private val onMoreClick: (VodWatchHistoryEntry, View) -> Unit,
    private val onLongClick: (VodWatchHistoryEntry) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val posterLoader = VodPosterLoader()
    private var rows: List<VodHistoryListRow> = emptyList()

    fun submit(list: List<VodHistoryListRow>) {
        rows = list
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is VodHistoryListRow.Header -> TYPE_HEADER
        is VodHistoryListRow.Entry -> TYPE_ENTRY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderHolder(inflater.inflate(R.layout.item_vod_history_header, parent, false))
        } else {
            EntryHolder(inflater.inflate(R.layout.item_vod_history_row, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is VodHistoryListRow.Header -> (holder as HeaderHolder).bind(row.bucket)
            is VodHistoryListRow.Entry -> (holder as EntryHolder).bind(row.entry)
        }
    }

    override fun getItemCount(): Int = rows.size

    fun release() {
        posterLoader.shutdown()
    }

    private class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val title: TextView = view.findViewById(R.id.vodHistoryHeader)

        fun bind(bucket: VodHistoryDayBucket) {
            val context = itemView.context
            title.setText(
                when (bucket) {
                    VodHistoryDayBucket.TODAY -> R.string.vod_history_today
                    VodHistoryDayBucket.YESTERDAY -> R.string.vod_history_yesterday
                    VodHistoryDayBucket.EARLIER -> R.string.vod_history_earlier
                },
            )
            title.setTextColor(ContextCompat.getColor(context, R.color.mobile_text_secondary))
        }
    }

    private inner class EntryHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val poster: ImageView = view.findViewById(R.id.vodHistoryPoster)
        private val progress: ProgressBar = view.findViewById(R.id.vodHistoryProgress)
        private val title: TextView = view.findViewById(R.id.vodHistoryTitle)
        private val summary: TextView = view.findViewById(R.id.vodHistorySummary)
        private val aux: TextView = view.findViewById(R.id.vodHistoryAux)
        private val more: TextView = view.findViewById(R.id.vodHistoryMore)

        init {
            itemView.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    (rows.getOrNull(position) as? VodHistoryListRow.Entry)?.let { onClick(it.entry) }
                }
            }
            itemView.setOnLongClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    (rows.getOrNull(position) as? VodHistoryListRow.Entry)?.let {
                        onLongClick(it.entry)
                        return@setOnLongClickListener true
                    }
                }
                false
            }
            more.setOnClickListener { anchor ->
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    (rows.getOrNull(position) as? VodHistoryListRow.Entry)?.let { onMoreClick(it.entry, anchor) }
                }
            }
        }

        fun bind(entry: VodWatchHistoryEntry) {
            val context = itemView.context
            title.text = VodWatchHistoryPolicy.displayTitle(entry)
            summary.text = VodWatchHistoryPolicy.breakpointSummary(entry)
            val source = VodWatchHistoryPolicy.sourceDisplayName(entry.originSiteKey)
            val exact = VodWatchHistoryPolicy.exactTimeText(entry)
            aux.text = if (source != null) "$exact · $source" else exact
            val hasDuration = (entry.durationMs ?: 0L) > 0L
            progress.visibility = if (hasDuration) View.VISIBLE else View.GONE
            if (hasDuration) {
                progress.progress = VodWatchHistoryPolicy.progressPercent(entry)
            }
            posterLoader.load(
                siteKey = entry.originSiteKey ?: "tmdb",
                url = entry.posterUrl.orEmpty(),
                view = poster,
                targetWidthPx = dp(context, 60),
                targetHeightPx = dp(context, 90),
            )
        }
    }

    private fun dp(context: Context, value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        context.resources.displayMetrics,
    ).toInt()

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_ENTRY = 1
    }
}
