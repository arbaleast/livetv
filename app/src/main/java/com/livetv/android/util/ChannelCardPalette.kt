package com.livetv.android.util

import java.util.Locale

/**
 * Cinematic Broadcast 频道砖语义分组。
 *
 * 纯 Kotlin 策略层，不依赖 Android 资源或图片；颜色以 ARGB Int 常量表示，
 * 后续由 TV 首页在 Phase 4A 自行决定如何绘制渐变。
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

private val GRADIENTS = mapOf(
    ChannelCardGroup.VARIETY_GALA to Pair(0xFF7A1631.toInt(), 0xFF18181B.toInt()),
    ChannelCardGroup.SPORTS to Pair(0xFF0E4B73.toInt(), 0xFF0B3A42.toInt()),
    ChannelCardGroup.CINEMA to Pair(0xFF8C4B0C.toInt(), 0xFF211610.toInt()),
    ChannelCardGroup.SATELLITE to Pair(0xFFC25236.toInt(), 0xFF26252B.toInt()),
    ChannelCardGroup.NEWS to Pair(0xFF283054.toInt(), 0xFF161822.toInt()),
    ChannelCardGroup.CULTURE to Pair(0xFF0E4F47.toInt(), 0xFF141B1B.toInt()),
    ChannelCardGroup.DEFAULT to Pair(0xFF2C2C30.toInt(), 0xFF161618.toInt()),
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
    val (start, end) = GRADIENTS.getValue(group)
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

private fun fromChannelId(raw: String): ChannelCardGroup? {
    val trimmed = raw.trim().lowercase(Locale.ROOT)
    if (trimmed.isEmpty()) return null
    val stripped = when {
        trimmed.startsWith("cctv:") -> trimmed.removePrefix("cctv:")
        trimmed.startsWith("mgtv:") -> trimmed.removePrefix("mgtv:")
        else -> trimmed
    }.replace(":", "")
    if (stripped.isEmpty()) return null

    val plusNormalized = stripped.replace("+", "plus")
    val canonical = when {
        NUMERIC_PLUS_ID.matches(plusNormalized) -> "cctv${plusNormalized.dropLast(4)}plus"
        NUMERIC_ID.matches(plusNormalized) -> "cctv$plusNormalized"
        else -> plusNormalized
    }
    return ID_GROUPS[canonical]
}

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
