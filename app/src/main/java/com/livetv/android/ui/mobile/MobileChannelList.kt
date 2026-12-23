package com.livetv.android.ui.mobile

import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.model.ChannelCategory
import com.livetv.android.util.ChannelTitlePolicy
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 手机端浏览列表的**纯数据模型**。
 *
 * 手机端用 `RecyclerView` + `GridLayoutManager` 展示频道：分类标题占满整行，
 * 频道卡片按网格排列。为了让这部分逻辑可被纯 JVM 单元测试覆盖，
 * 这里刻意**不引入任何 Android 类型**（无 `Context`、无 View）。
 */
sealed class MobileRow {

    /** Phase 3A 返工：首页 Hero 行跨满整行，与频道砖共用同一滚动容器。 */
    data class HomeHeroRow(val hero: MobileChannelList.HomeHero?) : MobileRow()

    /** Phase 3A 返工：顶部分类胶囊行跨满整行，随 Hero 一起滚动。 */
    data class CategoryRailRow(val items: List<MobileChannelList.RailItem>) : MobileRow()

    /** 分类标题行：跨满整行宽度。 */
    data class CategoryHeader(
        val categoryId: String,
        val categoryName: String,
        val channelCount: Int,
    ) : MobileRow()

    /** 频道卡片：占一格。 */
    data class ChannelCard(
        val channel: Channel,
        val categoryId: String = "",
        val categoryName: String = "",
    ) : MobileRow()

}

/**
 * 手机端列表的组装与网格列数计算（纯函数，无 Android 依赖）。
 */
object MobileChannelList {

    /**
     * 分类徽章可用的强调色数量。
     *
     * 颜色本身定义在 `res/values/colors.xml` 的 `mobile_badge_accents` 数组里，
     * 这里只负责**稳定地**把一个分类映射到其中一个下标。
     */
    const val BADGE_ACCENT_COUNT = 6

    /** 频道名里提取不出任何有效字符时的徽章兜底。 */
    const val FALLBACK_BADGE = "TV"

    /** 形如 `CCTV-13`、`CCTV1` 的"字母+数字"前缀，用于生成 `C1` / `C13` 这类徽章。 */
    private val ALPHANUMERIC_PREFIX = Regex("^[A-Za-z]+[-]?\\d+")

    /**
     * 把分类列表展开成"标题 + 卡片"的行序列。
     *
     * 保留分类顺序与分类内频道顺序；**空分类直接跳过**（不产生孤零零的标题）。
     */
    fun buildRows(categories: List<ChannelCategory>): List<MobileRow> {
        val rows = mutableListOf<MobileRow>()
        categories.forEach { category ->
            if (category.channels.isEmpty()) return@forEach
            rows += MobileRow.CategoryHeader(
                categoryId = category.id,
                categoryName = category.name,
                channelCount = category.channels.size,
            )
            category.channels.forEach { channel ->
                rows += MobileRow.ChannelCard(channel, category.id, category.name)
            }
        }
        return rows
    }

    /**
     * 按选中的分类过滤行序列。
     *
     * - `selectedCategoryId == null`：等价于 [buildRows]，返回**全部分组视图**（带分类标题）。
     * - 指定分类：只返回该分类的频道卡片，**不再重复渲染分类标题**（筛选态下标题已在顶部胶囊栏里）。
     *
     * 分类 id 匹配不到时返回空列表（而不是退回全部分组，避免"点了胶囊却看到别的内容"）。
     */
    fun filterRows(categories: List<ChannelCategory>, selectedCategoryId: String?): List<MobileRow> {
        if (selectedCategoryId == null) return buildRows(categories)
        val target = categories.firstOrNull { it.id == selectedCategoryId } ?: return emptyList()
        return target.channels.map { MobileRow.ChannelCard(it, target.id, target.name) }
    }

    /**
     * 校验当前选中的分类 id 在新的分类列表里是否仍然有效。
     *
     * 刷新或切换订阅源后，旧分类可能不再存在或变空；若直接保留旧 id 会落入“总频道非空但列表为空”的假空态。
     * 此时自动回退到 `null`（全部）。
     */
    fun resolveSelectedCategoryId(
        categories: List<ChannelCategory>,
        selectedCategoryId: String?,
    ): String? {
        if (selectedCategoryId == null) return null
        val exists = categories.any { it.id == selectedCategoryId && it.channels.isNotEmpty() }
        return if (exists) selectedCategoryId else null
    }

    /**
     * 根据可用宽度（dp）计算网格列数：**不再写死阈值**，而是按"单卡最小期望宽度"除出来。
     *
     * - 单卡最小宽度 [MIN_CARD_WIDTH_DP] = 190dp（横屏常见 780–900dp 可用宽度 → 4 列）；
     * - 可用宽度 `<` [MIN_TWO_COLUMN_WIDTH_DP]（360dp）时**降为 1 列**：
     *   360dp 竖屏再扣掉左右 padding 只剩约 340dp，强行 2 列会让每张卡片窄到 ~165dp，
     *   频道名被徽章/序号挤成十几个像素，属于不可读的"挤压崩坏"；
     * - 其余宽度下限 2 列、上限 [MAX_SPAN_COUNT] 列（避免超宽屏出现"细条"卡片）。
     *
     * 宽度非法（`<= 0`，尚未完成测量）时按最保守的 1 列处理，避免先渲染出被挤压的 2 列再抖动。
     */
    fun gridSpanCount(screenWidthDp: Int): Int {
        if (screenWidthDp <= 0) return 1
        if (screenWidthDp < MIN_TWO_COLUMN_WIDTH_DP) return 1
        return (screenWidthDp / MIN_CARD_WIDTH_DP).coerceIn(2, MAX_SPAN_COUNT)
    }

    /** 单卡最小期望宽度（dp），用于列数计算。 */
    const val MIN_CARD_WIDTH_DP = 190

    /** 仍可容纳两张可读卡片的最小可用宽度（dp）；低于该宽度改为单列。 */
    const val MIN_TWO_COLUMN_WIDTH_DP = 360

    /** 网格列数上限。 */
    const val MAX_SPAN_COUNT = 5

    /** 像素 → dp。`density` 非正数时退回原始像素，避免除零。 */
    fun pxToDp(px: Int, density: Float): Int {
        if (density <= 0f) return px
        return (px / density).toInt()
    }

    /**
     * 从频道名生成 1～3 字的徽章简标。
     *
     * - `CCTV-1 综合` → `C1`
     * - `CCTV-13 新闻` → `C13`
     * - `综合新闻` → `综合`
     * - `湖南卫视` → `湖南`
     * - `ESPN HD` → `ES`
     * - 取不出任何有效字符 → `TV`（兜底，避免卡片上出现空方块）
     */
    fun extractChannelBadge(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return FALLBACK_BADGE

        ALPHANUMERIC_PREFIX.find(trimmed)?.let { match ->
            val token = match.value
            val letters = token.takeWhile { it.isLetter() }
            val digits = token.dropWhile { it.isLetter() }.filter { it.isDigit() }
            val badge = letters.take(1).uppercase(Locale.US) + digits
            if (badge.isNotEmpty()) return badge
        }

        val cjk = trimmed.filter { it.code in 0x4E00..0x9FFF }
        if (cjk.isNotEmpty()) return cjk.take(2)

        val latin = trimmed.filter { it.isLetter() }
        if (latin.isNotEmpty()) return latin.take(2).uppercase(Locale.US)

        return FALLBACK_BADGE
    }

    /**
     * 把分类名稳定地映射到 [BADGE_ACCENT_COUNT] 个强调色之一。
     *
     * 同一分类**永远**得到同一个颜色（与它在列表里的位置、分类总数无关）。
     * 采用"位置上加权的码点和"，而不是 FNV/Long 散列：短的中文分类名在 64 位散列下
     * 极易撞到同一个桶（`新闻` 与 `体育` 实测撞成同一色），加权和能把它们区分开。
     */
    fun categoryAccentIndex(categoryName: String): Int {
        if (categoryName.isEmpty()) return 0
        var weighted = 0L
        categoryName.forEachIndexed { position, char ->
            weighted += char.code.toLong() * (position + 1)
        }
        val remainder = weighted % BADGE_ACCENT_COUNT
        return ((remainder + BADGE_ACCENT_COUNT) % BADGE_ACCENT_COUNT).toInt()
    }

    /**
     * 频道序号格式化为两位数（`01`、`02`…），超过 99 时自然变长。
     */
    fun formatChannelIndex(index: Int): String =
        String.format(Locale.US, "%02d", index.coerceAtLeast(0))

    /**
     * 频道副标题（**绝不暴露技术字段**）。
     *
     * 返回 `null` 表示"没有值得展示的辅助信息"，调用方应隐藏副标题行并让主标题垂直居中。
     *
     * 展示优先级：
     * 1. 有效的节目简介 / EPG 文案；
     * 2. 否则隐藏（**不再回退到 URL 文件名或频道 ID**）。
     *
     * 判定为"技术字段"的情形：纯 ASCII 的 slug/ID（`cctv13`、`mgtv:287`、`news_1`）、
     * 含 `://` 的地址、纯数字编号。
     */
    fun sanitizeSubtitle(channel: Channel): String? {
        val description = channel.description.trim()
        if (description.isEmpty()) return null
        // 副标题与频道名完全相同属于冗余信息（MGTV 目录里 currentProgram 常等于频道名）
        if (description.equals(channel.name.trim(), ignoreCase = true)) return null
        return description.takeIf { !isTechnicalText(it) }
    }

    /** 判断一段文本是否是用户不该看到的内部技术标识。 */
    fun isTechnicalText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed.contains("://")) return true
        if (trimmed.startsWith("mgtv:")) return true
        // 纯 ASCII 的 slug / ID：字母数字加 _ - . : 组合，且不含空格
        if (ASCII_SLUG.matches(trimmed)) return true
        // 纯数字（频道编号之类）
        if (trimmed.all { it.isDigit() }) return true
        return false
    }

    /** 纯 ASCII slug/ID 形态（允许下划线、连字符、点、冒号）。 */
    private val ASCII_SLUG = Regex("^[A-Za-z0-9_.:\\-]+$")                
    /** 左侧分类导航栏的一行：`id == null` 表示"全部"。 */
    data class RailItem(
        val id: String?,
        val name: String,
        val count: Int,
        val selected: Boolean,
    )

    /**
     * 组装左侧分类导航项：第一项固定为"全部"（总数），之后每个**非空**分类一项。
     * 与右侧内容使用同一份分类数据，保证角标数量与网格一致。
     */
    fun buildRailItems(
        categories: List<ChannelCategory>,
        selectedCategoryId: String?,
    ): List<RailItem> {
        val items = mutableListOf<RailItem>()
        val total = categories.sumOf { it.channels.size }
        items += RailItem(
            id = null,
            name = ALL_CATEGORY_NAME,
            count = total,
            selected = selectedCategoryId == null,
        )
        categories.forEach { category ->
            if (category.channels.isEmpty()) return@forEach
            items += RailItem(
                id = category.id,
                name = category.name,
                count = category.channels.size,
                selected = category.id == selectedCategoryId,
            )
        }
        return items
    }

    /** "全部"导航项的名称。 */
    const val ALL_CATEGORY_NAME = "全部"

    /** 本地收藏虚拟分组 ID 与名称。 */
    const val FAVORITE_CATEGORY_ID = com.livetv.android.ui.shared.FAVORITE_CATEGORY_ID
    const val FAVORITE_CATEGORY_NAME = "收藏"

    /**
     * 若存在命中的已收藏频道，则在分类列表最前插入虚拟「收藏」分组（按频道 id 去重）；
     * 若无收藏或收藏均不在当前目录中，则原样返回分类列表。
     */
    fun prependFavoritesCategory(
        categories: List<ChannelCategory>,
        favoriteIds: Set<String>,
    ): List<ChannelCategory> {
        if (favoriteIds.isEmpty()) return categories
        val seenIds = HashSet<String>()
        val favorites = mutableListOf<Channel>()
        categories.forEach { category ->
            category.channels.forEach { channel ->
                if (channel.id in favoriteIds && seenIds.add(channel.id)) {
                    favorites += channel
                }
            }
        }
        if (favorites.isEmpty()) return categories
        return listOf(
            ChannelCategory(
                id = FAVORITE_CATEGORY_ID,
                name = FAVORITE_CATEGORY_NAME,
                channels = favorites,
            ),
        ) + categories
    }

    /**
     * 按关键词搜索频道（忽略大小写匹配频道名、有效简介或分类名），按频道 id 去重返回平铺卡片列表。
     * 空白查询返回空列表（调用方应回退到正常分类筛选）。
     */
    fun searchRows(
        categories: List<ChannelCategory>,
        query: String,
    ): List<MobileRow> {
        val keyword = query.trim()
        if (keyword.isEmpty()) return emptyList()
        val seenIds = HashSet<String>()
        val rows = mutableListOf<MobileRow>()
        categories.forEach { category ->
            val categoryMatches = category.name.contains(keyword, ignoreCase = true)
            category.channels.forEach { channel ->
                val nameMatches = channel.name.contains(keyword, ignoreCase = true)
                val descMatches = sanitizeSubtitle(channel)?.contains(keyword, ignoreCase = true) == true
                if ((nameMatches || descMatches || categoryMatches) && seenIds.add(channel.id)) {
                    rows += MobileRow.ChannelCard(channel, category.id, category.name)
                }
            }
        }
        return rows
    }

    // ---------------- 方案 B：继续观看主卡 + 2x2 分类胶囊 + 3 列频道墙（纯函数） ----------------

    const val LABEL_CONTINUE_WATCHING = "继续观看"
    const val LABEL_START_WATCHING = "开始观看"

    /** 宽屏频道墙固定 3 列。 */
    const val HOME_WALL_SPAN_COUNT = 3

    /** 「继续观看」主卡的展示状态：无历史记录时降级为「开始观看」，目录为空时 [targetChannel] 为 null。 */
    data class ContinueWatchingState(
        val hasHistory: Boolean,
        val badgeLabel: String,
        val targetChannel: Channel?,
        val primaryTitle: String,
        val secondarySubtitle: String,
    )

    /**
     * 按最近观看频道 id 解析「继续观看」主卡；命中历史时展示该频道全称，
     * 否则回退目录首个频道作为「开始观看」推荐（不造假数据）。
     */
    fun resolveContinueWatching(
        categories: List<ChannelCategory>,
        lastPlayedChannelId: String?,
    ): ContinueWatchingState {
        val id = lastPlayedChannelId?.trim().orEmpty()
        if (id.isNotEmpty()) {
            for (category in categories) {
                val hit = category.channels.firstOrNull { it.id == id }
                if (hit != null) {
                    return ContinueWatchingState(
                        hasHistory = true,
                        badgeLabel = LABEL_CONTINUE_WATCHING,
                        targetChannel = hit,
                        primaryTitle = hit.name,
                        secondarySubtitle = category.name,
                    )
                }
            }
        }
        val fallbackCategory = categories.firstOrNull { it.channels.isNotEmpty() }
        val fallback = fallbackCategory?.channels?.firstOrNull()
        return ContinueWatchingState(
            hasHistory = false,
            badgeLabel = LABEL_START_WATCHING,
            targetChannel = fallback,
            primaryTitle = fallback?.name.orEmpty(),
            secondarySubtitle = fallbackCategory?.name.orEmpty(),
        )
    }

    /**
     * 首页分类胶囊：固定输出 `全部`、`收藏`（无收藏时数量为 0，仍可选中以展示友好空态）、
     * 之后依次为各非空大类（央视 / 卫视·芒果 / 其他）。
     */
    fun buildHomeCategoryCapsules(
        categories: List<ChannelCategory>,
        favoriteIds: Set<String>,
        selectedCategoryId: String?,
    ): List<RailItem> {
        val distinct = categories.flatMap { it.channels }.distinctBy { it.id }
        val items = mutableListOf<RailItem>()
        items += RailItem(
            id = null,
            name = ALL_CATEGORY_NAME,
            count = distinct.size,
            selected = selectedCategoryId == null,
        )
        items += RailItem(
            id = FAVORITE_CATEGORY_ID,
            name = FAVORITE_CATEGORY_NAME,
            count = distinct.count { it.id in favoriteIds },
            selected = selectedCategoryId == FAVORITE_CATEGORY_ID,
        )
        categories.forEach { category ->
            if (category.channels.isEmpty()) return@forEach
            items += RailItem(
                id = category.id,
                name = category.name,
                count = category.channels.size,
                selected = category.id == selectedCategoryId,
            )
        }
        return items
    }

    /** 宽屏首页的选中分类校验：「收藏」即使为空也保持选中（用于展示空态），其余沿用 [resolveSelectedCategoryId]。 */
    fun resolveHomeCategorySelection(
        categories: List<ChannelCategory>,
        selectedCategoryId: String?,
    ): String? =
        if (selectedCategoryId == FAVORITE_CATEGORY_ID) {
            FAVORITE_CATEGORY_ID
        } else {
            resolveSelectedCategoryId(categories, selectedCategoryId)
        }

    /** 频道卡片双行排版：短台号/简称 + 定位副标题。 */
    data class CardTypography(val title: String, val subtitle: String)

    private val STATION_CODE_PREFIX = Regex("^([A-Za-z]+-\\d+[A-Za-z+]*)\\s+(.+)$")

    /**
     * `CCTV-4 中文国际` → (`CCTV-4`, `中文国际`)；不含台号的名称（如 `湖南经视`）
     * 主标题保持全称、副标题回落到所属分类名，避免单行拥挤被截断。
     */
    fun resolveCardTypography(channel: Channel, categoryName: String): CardTypography {
        val name = ChannelTitlePolicy.normalizeHyphen(channel.name.trim())
        val match = STATION_CODE_PREFIX.find(name)
        if (match != null) {
            return CardTypography(
                title = ChannelTitlePolicy.normalizeHyphen(match.groupValues[1]),
                subtitle = ChannelTitlePolicy.normalizeHyphen(match.groupValues[2].trim()),
            )
        }
        return CardTypography(title = name, subtitle = categoryName.trim())
    }

    /** 宽屏平铺频道墙：`null` = 全部（去重平铺）、收藏 = 命中收藏 id、其余 = 指定大类。 */
    fun buildWallRows(
        categories: List<ChannelCategory>,
        favoriteIds: Set<String>,
        selectedCategoryId: String?,
    ): List<MobileRow.ChannelCard> {
        val seen = HashSet<String>()
        val rows = mutableListOf<MobileRow.ChannelCard>()
        for (category in categories) {
            if (selectedCategoryId != null &&
                selectedCategoryId != FAVORITE_CATEGORY_ID &&
                category.id != selectedCategoryId
            ) {
                continue
            }
            for (channel in category.channels) {
                if (selectedCategoryId == FAVORITE_CATEGORY_ID && channel.id !in favoriteIds) continue
                if (seen.add(channel.id)) {
                    rows += MobileRow.ChannelCard(channel, category.id, category.name)
                }
            }
        }
        return rows
    }

    /** 宽屏首页频道墙列数（固定 3 列）。 */
    @Suppress("UNUSED_PARAMETER")
    fun resolveHomeWallSpanCount(screenWidthDp: Int): Int = HOME_WALL_SPAN_COUNT

    /**
     * 5B 手机首页列数：窄屏 2 列、w600dp 宽屏 4 列，只按可用宽度决定，不看屏幕方向。
     * 留空或非法宽度按窄屏的 2 列兜底，避免首次测量抖动成 1 列。
     */
    fun homeGridSpanCount(screenWidthDp: Int): Int =
        if (screenWidthDp >= LEFT_RAIL_MIN_WIDTH_DP) 4 else 2

    /** 频道网格列间距（dp）：窄屏 10dp、宽屏 12dp，行列一致。 */
    fun homeGridSpacingDp(screenWidthDp: Int): Int =
        if (screenWidthDp >= LEFT_RAIL_MIN_WIDTH_DP) 12 else 10

    /**
     * 首页频道砖等宽列内缩：按 GridLayoutManager 分配的等宽 slot 计算，
     * 左右安全区不对称时也能保证每列卡片真实宽度一致。
     *
     * `totalPerCol` 是每列 slot 相对卡片的总扣减量；列 0 吃掉完整左安全区，
     * 后续列用 `gap - 上一列 right` 递推，末列 right 落回右安全区。
     */
    fun homeGridColumnInsets(
        spanIndex: Int,
        spanCount: Int,
        leftEdge: Int,
        rightEdge: Int,
        gap: Int,
    ): Pair<Int, Int> {
        require(spanCount > 0) { "spanCount must be positive" }
        require(spanIndex in 0 until spanCount) { "spanIndex must be in [0, spanCount)" }
        require(gap >= 0) { "gap must not be negative" }
        val totalPerCol =
            ((leftEdge + rightEdge + (spanCount - 1) * gap).toDouble() / spanCount).roundToInt()
        var left = leftEdge
        var right = totalPerCol - leftEdge
        for (col in 1..spanIndex) {
            left = gap - right
            right = totalPerCol - left
        }
        // 整数舍入可能让末列差 1px；右安全区以真实边界为准。
        if (spanIndex == spanCount - 1) right = rightEdge
        return left to right
    }

    /** Hero 高度（dp）：窄屏约 42% 屏高，宽屏约 38% 屏高（144..240dp）以保 20:9 横屏首排 4 卡完整露出。 */
    fun homeHeroHeightDp(screenHeightDp: Int, wide: Boolean): Int {
        if (screenHeightDp <= 0) return if (wide) 148 else 320
        return if (wide) {
            (screenHeightDp * 0.38f).roundToInt().coerceIn(144, 240)
        } else {
            (screenHeightDp * 0.42f).roundToInt().coerceIn(176, 480)
        }
    }

    /**
     * 5B 首页行序列：Hero 与分类胶囊作为两个全宽行进入同一 RecyclerView，
     * 后面接 2/4 列平铺频道砖。Hero 只使用内存 EPG 已有节目，不发起请求。
     */
    @Suppress("UNUSED_PARAMETER")
    fun buildHomeRows(
        categories: List<ChannelCategory>,
        favoriteIds: Set<String>,
        selectedCategoryId: String?,
        lastPlayedChannelId: String?,
        wide: Boolean = false,
        currentProgramOf: (Channel) -> String? = { null },
        includeCategoryRail: Boolean = true,
    ): List<MobileRow> {
        val hero = resolveHomeHero(
            categories = categories,
            selectedCategoryId = selectedCategoryId,
            favoriteIds = favoriteIds,
            lastPlayedChannelId = lastPlayedChannelId,
            currentProgramOf = currentProgramOf,
        )
        val railItems = buildHomeCategoryCapsules(categories, favoriteIds, selectedCategoryId)
        return buildList {
            add(MobileRow.HomeHeroRow(hero))
            if (includeCategoryRail) add(MobileRow.CategoryRailRow(railItems))
            addAll(buildWallRows(categories, favoriteIds, selectedCategoryId))
        }
    }

    const val HERO_BADGE_CONTINUE = "继续观看"
    const val HERO_BADGE_START = "推荐观看"

    /** 5B 首页 Hero 的展示模型：真实频道 + 内存 EPG 当前节目，零网络请求。 */
    data class HomeHero(
        val targetChannel: Channel,
        val categoryName: String,
        val hasHistory: Boolean,
        val badgeLabel: String,
        val title: String,
        val subtitle: String,
        val currentProgram: String? = null,
    )

    /**
     * 解析首页 Hero：优先当前筛选范围内上次播放的频道；没有历史时取该范围首个频道，
     * 徽章相应显示“继续观看”或“开始观看”。无任何频道时返回 null，由 UI 走空态。
     *
     * [currentProgramOf] 只能读取调用方已有的内存 EPG；没有缓存时副标题回落到真实分类名。
     */
    fun resolveHomeHero(
        categories: List<ChannelCategory>,
        selectedCategoryId: String?,
        favoriteIds: Set<String>,
        lastPlayedChannelId: String?,
        currentProgramOf: (Channel) -> String? = { null },
    ): HomeHero? {
        val seen = HashSet<String>()
        val candidates = mutableListOf<Pair<Channel, String>>()
        for (category in categories) {
            if (selectedCategoryId != null &&
                selectedCategoryId != FAVORITE_CATEGORY_ID &&
                category.id != selectedCategoryId
            ) {
                continue
            }
            for (channel in category.channels) {
                if (selectedCategoryId == FAVORITE_CATEGORY_ID && channel.id !in favoriteIds) continue
                if (seen.add(channel.id)) candidates += channel to category.name
            }
        }
        if (candidates.isEmpty()) return null

        val lastPlayed = lastPlayedChannelId?.trim().orEmpty()
        val lastIndex = if (lastPlayed.isEmpty()) {
            -1
        } else {
            candidates.indexOfFirst { it.first.id == lastPlayed }
        }
        val chosen = candidates[if (lastIndex >= 0) lastIndex else 0]
        val hasHistory = lastIndex >= 0
        val categoryName = chosen.second.trim()
        val typography = resolveCardTypography(chosen.first, categoryName)
        val currentProgram = currentProgramOf(chosen.first)?.trim().takeUnless { it.isNullOrEmpty() }
        return HomeHero(
            targetChannel = chosen.first,
            categoryName = categoryName,
            hasHistory = hasHistory,
            badgeLabel = if (hasHistory) HERO_BADGE_CONTINUE else HERO_BADGE_START,
            title = ChannelTitlePolicy.normalizeHyphen(typography.title),
            subtitle = ChannelTitlePolicy.formatHeroSubtitle(typography.subtitle, currentProgram),
            currentProgram = currentProgram,
        )
    }

    /** 启用左侧分类导航栏的最小屏幕宽度（dp）；小于该宽度时降级为顶部横向分类条，避免挤压手机竖屏网格。 */
    const val LEFT_RAIL_MIN_WIDTH_DP = 600

    /** 手机/平板浏览页的分类导航形态。 */
    enum class NavigationMode {
        /** 紧凑竖屏：顶部横向分类条，网格占满整屏宽度。 */
        TOP_BAR,

        /** 宽屏 / 横屏：左侧纵向分类栏 + 右侧多列网格。 */
        LEFT_RAIL,
    }

    /** 按窗口宽度（dp）决定分类导航形态。 */
    fun resolveNavigationMode(screenWidthDp: Int): NavigationMode =
        if (screenWidthDp >= LEFT_RAIL_MIN_WIDTH_DP) {
            NavigationMode.LEFT_RAIL
        } else {
            NavigationMode.TOP_BAR
        }

    /**
     * 判断给定下标的频道卡片是否位于网格的**首个可聚焦行**。
     *
     * 用于 D-Pad UP 拦截：只有在首个可聚焦行按上键时才展开顶栏并移交焦点，
     * 其余行必须返回 `false` 交还 `GridLayoutManager` 正常向上移动。
     */
    fun isInTopGridRow(rows: List<MobileRow>, position: Int, spanCount: Int): Boolean {
        if (spanCount <= 0 || position !in rows.indices) return false
        if (rows[position] !is MobileRow.ChannelCard) return false
        val firstCardIndex = rows.indexOfFirst { it is MobileRow.ChannelCard }
        if (firstCardIndex < 0 || position < firstCardIndex) return false
        if (position - firstCardIndex >= spanCount) return false
        for (index in firstCardIndex until position) {
            if (rows[index] is MobileRow.CategoryHeader) return false
        }
        return true
    }
}
