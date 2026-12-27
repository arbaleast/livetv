package com.livetv.android.domain.vod.ui

/**
 * 选源线路抽屉单条只读展示项（纯 Kotlin，不含裸 siteKey / URL / sid / nid）。
 */
data class VodSourceDrawerItem(
    val candidateKey: String,
    val sourceGroupLabel: String,
    val displayName: String,
    val isCurrent: Boolean,
    val isFailed: Boolean,
)

/** 选源线路抽屉只读快照。 */
data class VodSourceDrawerState(
    val items: List<VodSourceDrawerItem> = emptyList(),
    val isSearchingMore: Boolean = false,
)

/** 选源线路抽屉纯策略：片源分组筛选与行标题归一。 */
object VodSourceDrawerPolicy {

    const val ALL_GROUPS_LABEL: String = "全部"
    private val TECHNICAL_TOKEN_REGEX = Regex("(?i)(m3u8|mp4|flv|hls|https?://|sid-|nid-)")
    private val PURE_ASCII_CODE_REGEX = Regex("^[A-Za-z0-9._\\-\\s]+$")

    /** 精简片源分组胶囊名：去掉冗余「线路」后缀（如「稀饭线路」→「稀饭」）。 */
    fun normalizeSourceGroupLabel(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "播放源"
        val stripped = if (trimmed.endsWith("线路") && trimmed.length > 2) {
            trimmed.removeSuffix("线路").trim()
        } else {
            trimmed
        }
        return stripped.ifEmpty { "播放源" }
    }

    /** 清洗单条线路展示名：剥离重复站点前缀，并将 xlm3u8/dyttm3u8 等技术标识映射为中性中文名。 */
    fun sanitizeLineDisplayName(
        raw: String,
        sourceGroupLabel: String,
        fallbackIndex: Int = 1,
    ): String {
        val shortGroup = normalizeSourceGroupLabel(sourceGroupLabel)
        val fullGroup = "${shortGroup}线路"
        var cleaned = raw.trim()
        for (prefix in listOf("$fullGroup · ", "$shortGroup · ", fullGroup, shortGroup)) {
            if (cleaned.startsWith(prefix)) {
                cleaned = cleaned.removePrefix(prefix).trimStart(' ', '·', '-', '/', ':')
                break
            }
        }
        val idx = fallbackIndex.coerceAtLeast(1)
        if (cleaned.isEmpty() || isTechnicalLineName(cleaned)) {
            return "线路 $idx"
        }
        return cleaned
    }

    /** 判断线路名是否为开发态技术标识（如 xlm3u8、dyttm3u8、纯英文/数字缩写等）。 */
    fun isTechnicalLineName(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return true
        if (TECHNICAL_TOKEN_REGEX.containsMatchIn(trimmed)) return true
        return PURE_ASCII_CODE_REGEX.matches(trimmed)
    }

    /** 去重后的安全片源分组名列表（保持上游首次出现顺序）。 */
    fun sourceGroups(items: List<VodSourceDrawerItem>): List<String> =
        items.map { it.sourceGroupLabel.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    /** 返回去重后的安全片源标签栏（不含「全部」，只要有 >= 1 个片源即展示）。 */
    fun filterSegmentLabels(items: List<VodSourceDrawerItem>): List<String> =
        sourceGroups(items)

    /** 默认选中当前在播线路所属的片源索引；无可播项时默认第 0 个。 */
    fun defaultSelectedGroupIndex(items: List<VodSourceDrawerItem>): Int {
        val groups = sourceGroups(items)
        if (groups.isEmpty()) return 0
        val currentGroup = items.firstOrNull { it.isCurrent }?.sourceGroupLabel?.trim()
        val idx = if (currentGroup != null) groups.indexOf(currentGroup) else -1
        return if (idx >= 0) idx else 0
    }

    /** 按选中片源索引过滤条目（无「全部」标签，严格只展示该片源下的线路）。 */
    fun filterItems(
        items: List<VodSourceDrawerItem>,
        selectedSegmentIndex: Int,
    ): List<VodSourceDrawerItem> {
        val groups = sourceGroups(items)
        if (groups.isEmpty()) return emptyList()
        val safeIndex = selectedSegmentIndex.coerceIn(0, groups.lastIndex)
        val group = groups[safeIndex]
        return items.filter { it.sourceGroupLabel.trim() == group }
    }

    /** 格式化单行标题：按片源标签分栏展示，不重复拼接站点前缀。 */
    fun formatRowTitle(item: VodSourceDrawerItem, showingAllGroups: Boolean = false): String {
        val group = item.sourceGroupLabel.trim()
        val name = item.displayName.trim()
        if (name.isEmpty()) return "播放线路"
        if (!showingAllGroups || group.isEmpty()) return name
        return if (name.startsWith(group)) name else "$group · $name"
    }
}
