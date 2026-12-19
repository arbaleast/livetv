package com.livetv.android.ui.shared

import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.model.ChannelCategory

/**
 * 播放页"频道列表"抽屉的**纯数据模型**。
 *
 * 抽屉按分类分组列出全部频道，并标记当前正在播放的那一个。
 * 同样刻意**不引入任何 Android 类型**，便于纯 JVM 单元测试覆盖。
 */
sealed class ChannelDrawerRow {

    /** 分类标题。 */
    data class CategoryHeader(
        val categoryId: String,
        val categoryName: String,
    ) : ChannelDrawerRow()

    /** 一个可点击的频道条目。 */
    data class ChannelItem(
        val channel: Channel,
        val isCurrent: Boolean,
        val categoryName: String = "",
    ) : ChannelDrawerRow()
}

/**
 * 选台抽屉顶部的分组筛选胶囊项：`categoryId == null` 表示「全部」。
 */
data class ChannelDrawerFilterChip(
    val categoryId: String?,
    val label: String,
    val selected: Boolean,
)

/**
 * 手机端悬浮换台侧边栏固定三段控制器的单项状态（全部 / 央视 / 卫视·芒果）。
 */
data class ChannelDrawerSegment(
    val categoryId: String?,
    val label: String,
    val selected: Boolean,
    val enabled: Boolean,
)

/**
 * 抽屉行序列与分组筛选的组装逻辑（纯函数）。
 */
object ChannelDrawerModel {

    const val DEFAULT_ALL_LABEL = "全部"

    /**
     * 生成手机端抽屉顶部的分组筛选胶囊列表：
     * 先经 [ChannelCategoryPolicy.merge] 归并大类，「全部」置顶、自动跳过空大类；
     * 若 `selectedCategoryId` 已不在有效分组中，自动回退选中「全部」。
     */
    fun buildFilterChips(
        categories: List<ChannelCategory>,
        selectedCategoryId: String?,
        allLabel: String = DEFAULT_ALL_LABEL,
    ): List<ChannelDrawerFilterChip> {
        val merged = ChannelCategoryPolicy.merge(categories)
        val effectiveSelectedId = selectedCategoryId?.takeIf { id -> merged.any { it.id == id } }
        val chips = ArrayList<ChannelDrawerFilterChip>(merged.size + 1)
        chips += ChannelDrawerFilterChip(
            categoryId = null,
            label = allLabel,
            selected = effectiveSelectedId == null,
        )
        merged.forEach { category ->
            chips += ChannelDrawerFilterChip(
                categoryId = category.id,
                label = category.name,
                selected = category.id == effectiveSelectedId,
            )
        }
        return chips
    }

    /**
     * 手机端悬浮换台侧边栏固定三段分类（全部 / 央视 / 卫视·芒果）：
     *
     * - 「其他」（自定义 M3U 等）归入「全部」展示，不单列第 4 段；
     * - 某分类无频道时仍保留物理位置并置 `enabled = false`（禁用态）；
     * - 若 `selectedCategoryId` 对应分类当前不可用或为「其他」/未知值，自动回退选中「全部」；
     * - 完全空目录时仅「全部」保持可用与选中态。
     */
    fun buildFixedThreeSegments(
        categories: List<ChannelCategory>,
        selectedCategoryId: String?,
        allLabel: String = DEFAULT_ALL_LABEL,
    ): List<ChannelDrawerSegment> {
        val merged = ChannelCategoryPolicy.merge(categories)
        val hasCctv = merged.any { it.id == ChannelCategoryPolicy.ID_CCTV && it.channels.isNotEmpty() }
        val hasSatellite = merged.any { it.id == ChannelCategoryPolicy.ID_SATELLITE && it.channels.isNotEmpty() }
        val effectiveSelectedId = when (selectedCategoryId) {
            ChannelCategoryPolicy.ID_CCTV -> if (hasCctv) ChannelCategoryPolicy.ID_CCTV else null
            ChannelCategoryPolicy.ID_SATELLITE -> if (hasSatellite) ChannelCategoryPolicy.ID_SATELLITE else null
            else -> null
        }
        return listOf(
            ChannelDrawerSegment(
                categoryId = null,
                label = allLabel,
                selected = effectiveSelectedId == null,
                enabled = true,
            ),
            ChannelDrawerSegment(
                categoryId = ChannelCategoryPolicy.ID_CCTV,
                label = ChannelCategoryPolicy.NAME_CCTV,
                selected = effectiveSelectedId == ChannelCategoryPolicy.ID_CCTV,
                enabled = hasCctv,
            ),
            ChannelDrawerSegment(
                categoryId = ChannelCategoryPolicy.ID_SATELLITE,
                label = ChannelCategoryPolicy.NAME_SATELLITE,
                selected = effectiveSelectedId == ChannelCategoryPolicy.ID_SATELLITE,
                enabled = hasSatellite,
            ),
        )
    }

    /**
     * 按合并大类与选中分组过滤手机端抽屉行：
     * - `selectedCategoryId == null` 或分组不存在时，返回全部合并大类（带大类分组头）；
     * - 命中单个合并大类时，直接返回该大类下的频道条目，并保留当前播放频道高亮。
     */
    fun buildFilteredRows(
        categories: List<ChannelCategory>,
        currentChannelId: String?,
        selectedCategoryId: String?,
    ): List<ChannelDrawerRow> {
        val merged = ChannelCategoryPolicy.merge(categories)
        val target = selectedCategoryId?.let { id ->
            merged.firstOrNull { it.id == id && it.channels.isNotEmpty() }
        } ?: return buildRows(merged, currentChannelId)

        return target.channels.map { channel ->
            ChannelDrawerRow.ChannelItem(
                channel = channel,
                isCurrent = currentChannelId != null && channel.id == currentChannelId,
                categoryName = target.name,
            )
        }
    }

    /**
     * 按分类顺序展开成抽屉的行序列。
     *
     * - 空分类直接跳过；
     * - `currentChannelId` 命中的频道标记 `isCurrent = true`；
     * - 其余频道 `isCurrent = false`。
     */
    fun buildRows(
        categories: List<ChannelCategory>,
        currentChannelId: String?,
    ): List<ChannelDrawerRow> {
        val rows = mutableListOf<ChannelDrawerRow>()
        categories.forEach { category ->
            if (category.channels.isEmpty()) return@forEach
            rows += ChannelDrawerRow.CategoryHeader(category.id, category.name)
            category.channels.forEach { channel ->
                rows += ChannelDrawerRow.ChannelItem(
                    channel = channel,
                    isCurrent = currentChannelId != null && channel.id == currentChannelId,
                    categoryName = category.name,
                )
            }
        }
        return rows
    }

    /**
     * 当前播放频道在抽屉中的行下标；没有命中时返回 -1。
     *
     * 用于打开抽屉后自动滚动定位到当前频道。
     */
    fun currentRowIndex(rows: List<ChannelDrawerRow>): Int =
        rows.indexOfFirst { it is ChannelDrawerRow.ChannelItem && it.isCurrent }

    /**
     * 当前播放频道在"仅频道条目"序列中的下标；没有命中时返回 -1。
     */
    fun currentChannelIndex(rows: List<ChannelDrawerRow>): Int =
        rows.filterIsInstance<ChannelDrawerRow.ChannelItem>()
            .indexOfFirst { it.isCurrent }
}
