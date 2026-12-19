package com.livetv.android.util

import java.util.Locale

/**
 * Cinematic Broadcast 频道砖语义分组。
 *
 * 纯 Kotlin 策略层，不依赖 Android 资源或图片；颜色以 ARGB Int 常量表示，
 * 后续由 TV 首页在 Phase 4A 自行决定如何绘制渐变。
 *
 * 公开枚举名与 [paletteFor] 签名保持不变：group 仍表达语义分类，
 * 细分色相由内部 [Shade] 决定，从而在同一个语义组内也能区分相邻台。
 */
enum class ChannelCardGroup {
    VARIETY_GALA,
    SPORTS,
    CINEMA,
    SATELLITE,
    NEWS,
    CULTURE,
    DEFAULT,
}

/** 双色渐变端点；`startColorArgb` 为左上起始色，`endColorArgb` 为右下结束色。 */
data class ChannelCardPalette(
    val group: ChannelCardGroup,
    val startColorArgb: Int,
    val endColorArgb: Int,
)

private val CCTV_NUMBER_GROUPS = mapOf(
    1 to ChannelCardGroup.VARIETY_GALA,
    2 to ChannelCardGroup.NEWS,
    3 to ChannelCardGroup.VARIETY_GALA,
    4 to ChannelCardGroup.NEWS,
    5 to ChannelCardGroup.SPORTS,
    6 to ChannelCardGroup.CINEMA,
    7 to ChannelCardGroup.CULTURE,
    8 to ChannelCardGroup.CINEMA,
    9 to ChannelCardGroup.CULTURE,
    10 to ChannelCardGroup.CULTURE,
    11 to ChannelCardGroup.CULTURE,
    12 to ChannelCardGroup.CULTURE,
    13 to ChannelCardGroup.NEWS,
    14 to ChannelCardGroup.CULTURE,
    15 to ChannelCardGroup.CULTURE,
    16 to ChannelCardGroup.SPORTS,
    17 to ChannelCardGroup.CULTURE,
)

private val ID_GROUPS = mapOf(
    "cctv1" to ChannelCardGroup.VARIETY_GALA,
    "cctv2" to ChannelCardGroup.NEWS,
    "cctv3" to ChannelCardGroup.VARIETY_GALA,
    "cctv4" to ChannelCardGroup.NEWS,
    "cctv4k" to ChannelCardGroup.VARIETY_GALA,
    "cctv5" to ChannelCardGroup.SPORTS,
    "cctv5plus" to ChannelCardGroup.SPORTS,
    "cctv6" to ChannelCardGroup.CINEMA,
    "cctv7" to ChannelCardGroup.CULTURE,
    "cctv8" to ChannelCardGroup.CINEMA,
    "cctv8k" to ChannelCardGroup.VARIETY_GALA,
    "cctv9" to ChannelCardGroup.CULTURE,
    "cctv10" to ChannelCardGroup.CULTURE,
    "cctv11" to ChannelCardGroup.CULTURE,
    "cctv12" to ChannelCardGroup.CULTURE,
    "cctv13" to ChannelCardGroup.NEWS,
    "cctv14" to ChannelCardGroup.CULTURE,
    "cctv15" to ChannelCardGroup.CULTURE,
    "cctv16" to ChannelCardGroup.SPORTS,
    "cctv17" to ChannelCardGroup.CULTURE,
)

/**
 * 细分色相。全部为低饱和深色渐变，终点接近中性黑，纯白台名文字可稳定读清；
 * 同组内不同 Shade 的色相/明度差异足够让相邻台在首页并排时可区分。
 */
private enum class Shade {
    WINE_RED,       // 综合：深酒红
    PLUM_PURPLE,    // 综艺：深梅紫
    INDIGO_BLUE,    // 财经：深靛蓝
    STEEL_CYAN,     // 新闻：钢青蓝
    INTERNATIONAL,  // 中文国际：独立深蓝
    UHD_WINE,       // 4K：更亮的深酒红
    UHD_PLUM,       // 8K：更亮的深梅紫
    SEA_TEAL,       // 体育：深海青
    AMBER,          // 电影：暖琥珀
    BRONZE,         // 电视剧 / 深古铜
    TURQUOISE,      // 纪录 / 科教 / 农业 / 戏曲 / 少儿：沉稳松石绿
    GRAY_CYAN,      // 同类文化频道的灰青变体，用于与松石绿相邻区分
    TERRACOTTA,     // 卫视 / 地方台：暖陶红
    DARK_AMBER,     // 卫视 / 地方台：暖暗琥珀
    SLATE_BLUE,     // 卫视 / 地方台：深石板蓝
    GRAPHITE,       // 中性兜底
}

private val SHADES = mapOf(
    Shade.WINE_RED to Pair(0xFF7A1631.toInt(), 0xFF18181B.toInt()),
    Shade.PLUM_PURPLE to Pair(0xFF5C1E56.toInt(), 0xFF19131C.toInt()),
    Shade.INDIGO_BLUE to Pair(0xFF3A2E6E.toInt(), 0xFF161526.toInt()),
    Shade.STEEL_CYAN to Pair(0xFF2B6070.toInt(), 0xFF121C21.toInt()),
    Shade.INTERNATIONAL to Pair(0xFF2C5480.toInt(), 0xFF141A24.toInt()),
    Shade.UHD_WINE to Pair(0xFF9A2442.toInt(), 0xFF1C1218.toInt()),
    Shade.UHD_PLUM to Pair(0xFF86305A.toInt(), 0xFF1A1220.toInt()),
    Shade.SEA_TEAL to Pair(0xFF0F525C.toInt(), 0xFF0A2E34.toInt()),
    Shade.AMBER to Pair(0xFF8C4B0C.toInt(), 0xFF211610.toInt()),
    Shade.BRONZE to Pair(0xFF6E5320.toInt(), 0xFF1E1A12.toInt()),
    Shade.TURQUOISE to Pair(0xFF0E4F47.toInt(), 0xFF141B1B.toInt()),
    Shade.GRAY_CYAN to Pair(0xFF33534F.toInt(), 0xFF191E1D.toInt()),
    Shade.TERRACOTTA to Pair(0xFFC25236.toInt(), 0xFF26252B.toInt()),
    Shade.DARK_AMBER to Pair(0xFF8A5A20.toInt(), 0xFF221A12.toInt()),
    Shade.SLATE_BLUE to Pair(0xFF354A63.toInt(), 0xFF151B24.toInt()),
    Shade.GRAPHITE to Pair(0xFF2C2C30.toInt(), 0xFF161618.toInt()),
)

/** 已知 ID 的细分色相；优先级与 [ID_GROUPS] 一致，仍是最高。 */
private val SHADE_BY_ID = mapOf(
    "cctv1" to Shade.WINE_RED,
    "cctv2" to Shade.INDIGO_BLUE,
    "cctv3" to Shade.PLUM_PURPLE,
    "cctv4" to Shade.INTERNATIONAL,
    "cctv4k" to Shade.UHD_WINE,
    "cctv5" to Shade.SEA_TEAL,
    "cctv5plus" to Shade.SEA_TEAL,
    "cctv6" to Shade.AMBER,
    "cctv7" to Shade.GRAY_CYAN,
    "cctv8" to Shade.BRONZE,
    "cctv8k" to Shade.UHD_PLUM,
    "cctv9" to Shade.TURQUOISE,
    "cctv10" to Shade.GRAY_CYAN,
    "cctv11" to Shade.TURQUOISE,
    "cctv12" to Shade.GRAY_CYAN,
    "cctv13" to Shade.STEEL_CYAN,
    "cctv14" to Shade.TURQUOISE,
    "cctv15" to Shade.GRAY_CYAN,
    "cctv16" to Shade.SEA_TEAL,
    "cctv17" to Shade.TURQUOISE,
)

/** 无稳定 ID 时，从显示名里的 CCTV 编号解析同样的细分色相。 */
private val SHADE_BY_CCTV_NUMBER = mapOf(
    1 to Shade.WINE_RED,
    2 to Shade.INDIGO_BLUE,
    3 to Shade.PLUM_PURPLE,
    4 to Shade.INTERNATIONAL,
    5 to Shade.SEA_TEAL,
    6 to Shade.AMBER,
    7 to Shade.GRAY_CYAN,
    8 to Shade.BRONZE,
    9 to Shade.TURQUOISE,
    10 to Shade.GRAY_CYAN,
    11 to Shade.TURQUOISE,
    12 to Shade.GRAY_CYAN,
    13 to Shade.STEEL_CYAN,
    14 to Shade.TURQUOISE,
    15 to Shade.GRAY_CYAN,
    16 to Shade.SEA_TEAL,
    17 to Shade.TURQUOISE,
)

/** 组内兜底：编号/名称/关键词都未命中时的代表色。 */
private val DEFAULT_SHADE_BY_GROUP = mapOf(
    ChannelCardGroup.VARIETY_GALA to Shade.WINE_RED,
    ChannelCardGroup.SPORTS to Shade.SEA_TEAL,
    ChannelCardGroup.CINEMA to Shade.AMBER,
    ChannelCardGroup.SATELLITE to Shade.TERRACOTTA,
    ChannelCardGroup.NEWS to Shade.STEEL_CYAN,
    ChannelCardGroup.CULTURE to Shade.TURQUOISE,
    ChannelCardGroup.DEFAULT to Shade.GRAPHITE,
)

/** 卫视 / 地方台按名称稳定哈希落到的多个组合。 */
private val SATELLITE_SHADES = listOf(
    Shade.TERRACOTTA,
    Shade.DARK_AMBER,
    Shade.BRONZE,
    Shade.SLATE_BLUE,
)

private val NUMERIC_ID = Regex("^\\d+$")
private val NUMERIC_PLUS_ID = Regex("^\\d+plus$")
private val CCTV_NUMBER_NAME = Regex("""CCTV[-\s]?([0-9]{1,2})\b""")
private val WHITESPACE = Regex("\\s+")

/** 只剥离独立、明确表示清晰度的词尾，绝不剥离 `4K`、`8K` 或 `+`。 */
private val DISPLAY_SUFFIXES = setOf("HD", "FHD", "高清", "超清", "超高清")

/**
 * 按稳定 ID → 规范化显示名 → category 关键词 → 中性兜底的优先级解析频道砖渐变。
 *
 * 入参可为空串或 null category；任何未知输入都稳定落到 [ChannelCardGroup.DEFAULT]，不抛异常。
 */
fun paletteFor(channelId: String, displayName: String, category: String?): ChannelCardPalette {
    val group = resolveGroup(channelId, displayName, category)
    val shade = resolveShade(channelId, displayName, category, group)
    val (start, end) = SHADES.getValue(shade)
    return ChannelCardPalette(group, start, end)
}

private fun resolveGroup(
    channelId: String,
    displayName: String,
    category: String?,
): ChannelCardGroup =
    fromChannelId(channelId)
        ?: fromDisplayName(displayName)
        ?: fromCategory(category)
        ?: ChannelCardGroup.DEFAULT

/** ID 规范化逻辑只保留一份，供分组与细分色相共同使用。 */
private fun canonicalId(raw: String): String? {
    val trimmed = raw.trim().lowercase(Locale.ROOT)
    if (trimmed.isEmpty()) return null
    val stripped = when {
        trimmed.startsWith("cctv:") -> trimmed.removePrefix("cctv:")
        trimmed.startsWith("mgtv:") -> trimmed.removePrefix("mgtv:")
        else -> trimmed
    }.replace(":", "")
    if (stripped.isEmpty()) return null

    val plusNormalized = stripped.replace("+", "plus")
    return when {
        NUMERIC_PLUS_ID.matches(plusNormalized) -> "cctv${plusNormalized.dropLast(4)}plus"
        NUMERIC_ID.matches(plusNormalized) -> "cctv$plusNormalized"
        else -> plusNormalized
    }
}

private fun fromChannelId(raw: String): ChannelCardGroup? = canonicalId(raw)?.let { ID_GROUPS[it] }

private fun normalizeDisplayName(raw: String): String {
    val tokens = raw.trim().replace(WHITESPACE, " ").uppercase(Locale.ROOT)
        .split(" ")
        .filter { it.isNotEmpty() }
        .toMutableList()
    while (tokens.size > 1 && tokens.last() in DISPLAY_SUFFIXES) {
        tokens.removeAt(tokens.lastIndex)
    }
    return tokens.joinToString(" ")
}

private fun fromDisplayName(raw: String): ChannelCardGroup? {
    val name = normalizeDisplayName(raw)
    if (name.isEmpty()) return null

    when {
        name.contains("CCTV-5+") || name.contains("CCTV5+") -> return ChannelCardGroup.SPORTS
        name.contains("CCTV-4K") || name.contains("CCTV4K") ||
            name.contains("CCTV-8K") || name.contains("CCTV8K") ->
            return ChannelCardGroup.VARIETY_GALA
    }

    CCTV_NUMBER_NAME.find(name)?.let { match ->
        val number = match.groupValues[1].toIntOrNull() ?: return@let
        CCTV_NUMBER_GROUPS[number]?.let { return it }
    }

    return when {
        name.contains("卫视") || name.contains("芒果") || name.contains("金鹰") ->
            ChannelCardGroup.SATELLITE
        name.contains("体育") || name.contains("奥运") || name.contains("奥林匹克") ||
            name.contains("NBA") || name.contains("足球") || name.contains("篮球") ->
            ChannelCardGroup.SPORTS
        name.contains("电影") || name.contains("剧场") || name.contains("影视") ||
            name.contains("电视剧") ->
            ChannelCardGroup.CINEMA
        name.contains("纪录") || name.contains("科教") || name.contains("戏曲") ||
            name.contains("社会与法") || name.contains("少儿") || name.contains("音乐") ||
            name.contains("农业") || name.contains("军事") ->
            ChannelCardGroup.CULTURE
        name.contains("新闻") || name.contains("财经") || name.contains("国际") ->
            ChannelCardGroup.NEWS
        name.contains("综艺") || name.contains("晚会") || name.contains("综合") ||
            name.contains("文艺") ->
            ChannelCardGroup.VARIETY_GALA
        else -> null
    }
}

/**
 * category 兜底先看主段（如 `综合·新闻` 的“综合”），再退回整串关键词。
 * 编号与显示名均未命中时才走到这里；未命中则交由调用方落到默认组。
 */
private fun fromCategory(raw: String?): ChannelCardGroup? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val primary = value.split('·', '/', '、').firstOrNull { it.isNotBlank() }?.trim() ?: value
    return groupFromCategoryToken(primary) ?: groupFromCategoryToken(value)
}

private fun groupFromCategoryToken(token: String): ChannelCardGroup? = when {
    token.contains("体育") -> ChannelCardGroup.SPORTS
    token.contains("影视") || token.contains("电影") || token.contains("剧场") ->
        ChannelCardGroup.CINEMA
    token.contains("纪录") || token.contains("科教") || token.contains("社会") ||
        token.contains("戏曲") || token.contains("少儿") || token.contains("音乐") ||
        token.contains("农业") || token.contains("军事") ->
        ChannelCardGroup.CULTURE
    token.contains("新闻") || token.contains("财经") || token.contains("国际") ->
        ChannelCardGroup.NEWS
    token.contains("综艺") || token.contains("晚会") || token.contains("综合") ||
        token.contains("文艺") ->
        ChannelCardGroup.VARIETY_GALA
    token.contains("卫视") || token.contains("芒果") || token.contains("金鹰") ->
        ChannelCardGroup.SATELLITE
    else -> null
}

/**
 * 细分色相解析始终跟随 [resolveGroup] 的优先级：ID → 显示名 → category → 组内兜底，
 * 因此“已知 ID 优先于冲突的显示名/分类”“4K/8K 边界”“5+”“空输入兜底”等行为完全不变。
 */
private fun resolveShade(
    channelId: String,
    displayName: String,
    category: String?,
    group: ChannelCardGroup,
): Shade {
    canonicalId(channelId)?.let { SHADE_BY_ID[it]?.let { shade -> return shade } }

    val name = normalizeDisplayName(displayName)
    if (name.isNotEmpty()) {
        when {
            name.contains("CCTV-5+") || name.contains("CCTV5+") -> return Shade.SEA_TEAL
            name.contains("CCTV-4K") || name.contains("CCTV4K") -> return Shade.UHD_WINE
            name.contains("CCTV-8K") || name.contains("CCTV8K") -> return Shade.UHD_PLUM
        }
        CCTV_NUMBER_NAME.find(name)?.groupValues?.get(1)?.toIntOrNull()
            ?.let { SHADE_BY_CCTV_NUMBER[it]?.let { shade -> return shade } }
        shadeFromDisplayNameKeyword(name)?.let { return it }
        if (group == ChannelCardGroup.SATELLITE) return satelliteShade(name)
    }

    shadeFromCategory(category)?.let { return it }
    return DEFAULT_SHADE_BY_GROUP.getValue(group)
}

/** 显示名关键词的细分色相；卫视关键词返回 null，交给 [satelliteShade] 稳定哈希。 */
private fun shadeFromDisplayNameKeyword(name: String): Shade? = when {
    name.contains("卫视") || name.contains("芒果") || name.contains("金鹰") -> null
    name.contains("体育") || name.contains("奥运") || name.contains("奥林匹克") ||
        name.contains("NBA") || name.contains("足球") || name.contains("篮球") -> Shade.SEA_TEAL
    name.contains("电视剧") -> Shade.BRONZE
    name.contains("电影") || name.contains("剧场") || name.contains("影视") -> Shade.AMBER
    name.contains("纪录") || name.contains("科教") || name.contains("戏曲") ||
        name.contains("社会与法") || name.contains("少儿") || name.contains("音乐") ||
        name.contains("农业") || name.contains("军事") -> Shade.TURQUOISE
    name.contains("新闻") || name.contains("财经") || name.contains("国际") -> Shade.STEEL_CYAN
    name.contains("综艺") || name.contains("晚会") || name.contains("综合") ||
        name.contains("文艺") -> Shade.WINE_RED
    else -> null
}

private fun shadeFromCategory(raw: String?): Shade? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val primary = value.split('·', '/', '、').firstOrNull { it.isNotBlank() }?.trim() ?: value
    return shadeFromCategoryToken(primary) ?: shadeFromCategoryToken(value)
}

private fun shadeFromCategoryToken(token: String): Shade? = when {
    token.contains("体育") -> Shade.SEA_TEAL
    token.contains("电视剧") -> Shade.BRONZE
    token.contains("影视") || token.contains("电影") || token.contains("剧场") -> Shade.AMBER
    token.contains("纪录") || token.contains("科教") || token.contains("社会") ||
        token.contains("戏曲") || token.contains("少儿") || token.contains("音乐") ||
        token.contains("农业") || token.contains("军事") -> Shade.TURQUOISE
    token.contains("新闻") || token.contains("财经") || token.contains("国际") -> Shade.STEEL_CYAN
    token.contains("综艺") || token.contains("晚会") || token.contains("综合") ||
        token.contains("文艺") -> Shade.WINE_RED
    token.contains("卫视") || token.contains("芒果") || token.contains("金鹰") -> Shade.TERRACOTTA
    else -> null
}

/** 以 31 进制折叠字符码的确定性哈希；同名的卫视/地方台在任何 JVM 上都会落到同一色相。 */
private fun satelliteShade(name: String): Shade {
    var hash = 17
    for (ch in name) {
        hash = hash * 31 + ch.code
    }
    val size = SATELLITE_SHADES.size
    val index = (hash % size + size) % size
    return SATELLITE_SHADES[index]
}
