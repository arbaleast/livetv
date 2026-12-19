package com.livetv.android.util

/**
 * 频道标题 / 副标题的纯 Kotlin 文案策略（零 Android 依赖，可纯 JVM 单测）。
 *
 * 负责两件事：
 * 1. 把频道号里的全角连字符、破折号以及 `-` 两侧的空格统一成半角紧凑形式（如 `CCTV-1`）；
 * 2. 组装首页 Hero 区副标题：有非空 EPG 当前节目时优先展示「频道副标 · 当前节目」，
 *    否则回落到频道副标，二者皆空返回空串。
 */
object ChannelTitlePolicy {

    /** 频道副标与 EPG 当前节目之间的连接符。 */
    const val SUBTITLE_SEPARATOR = " · "

    /** 需要归一到半角 `-` 的全角连字符 / 各类破折号。 */
    private val HYPHEN_LIKE = charArrayOf(
        '－', // U+FF0D FULLWIDTH HYPHEN-MINUS 全角连字符
        '—', // U+2014 EM DASH 破折号
        '–', // U+2013 EN DASH
        '―', // U+2015 HORIZONTAL BAR
        '﹣', // U+FE63 SMALL HYPHEN-MINUS
        '‐', // U+2010 HYPHEN
        '‑', // U+2011 NON-BREAKING HYPHEN
        '‒', // U+2012 FIGURE DASH
    )

    /** `-` 两侧需要收紧的空白（半角空格、制表符与全角空格）。 */
    private val HYPHEN_SPACING = Regex("""[ \t\u3000]*-[ \t\u3000]*""")

    /** 片段首尾残留的连接符与空白，防止组装时出现重复连接符。 */
    private val EDGE_SEPARATOR = Regex("""^[\s\u3000·]+|[\s\u3000·]+$""")

    /** 台号前缀与中文副名边界：同时兼容带空格（`CCTV-2 财经`）与无空格粘连（`CCTV-4中文国际`）。 */
    private val STATION_SUBTITLE_SPLIT =
        Regex("""^([A-Za-z]+(?:-?\d+[A-Za-z+]*)?)(?:[\s\u3000]+|(?=[\u4E00-\u9FFF（(]))(.+)$""")

    /**
     * 把全角连字符、破折号以及 `-` 两侧的空格统一成半角紧凑 `CCTV-1`，
     * 其余文本原样保留；空串原样返回。
     */
    fun normalizeHyphen(raw: String): String {
        if (raw.isEmpty()) return raw
        val ascii = buildString(raw.length) {
            for (ch in raw) append(if (ch in HYPHEN_LIKE) '-' else ch)
        }
        return HYPHEN_SPACING.replace(ascii, "-")
    }

    /**
     * Hero 副标题组装：有非空当前节目时优先，
     * 副标与节目同时存在用 [SUBTITLE_SEPARATOR] 连接，副标为空只显示节目；
     * 无节目时回落到非空频道副标；二者皆空返回空串。
     *
     * 每个片段先 trim 并去掉首尾连接符，避免拼接出 `A · · B` 这类重复连接符。
     */
    fun formatHeroSubtitle(channelSubtitle: String?, currentProgram: String?): String {
        val subtitle = clean(channelSubtitle)
        val program = clean(currentProgram)
        return when {
            program.isNotEmpty() && subtitle.isNotEmpty() -> subtitle + SUBTITLE_SEPARATOR + program
            program.isNotEmpty() -> program
            else -> subtitle
        }
    }

    /**
     * 将频道全名拆分为「台号/主名 + 中文副名」，消除 `CCTV-4中文国际` 类无空格粘连。
     *
     * - `CCTV-4中文国际` → `("CCTV-4", "中文国际")`
     * - `CCTV - 2 财经` → `("CCTV-2", "财经")`
     * - `CCTV-5+体育赛事` → `("CCTV-5+", "体育赛事")`
     * - `湖南卫视` → `("湖南卫视", "")`
     */
    fun splitStationAndSubtitle(raw: String): Pair<String, String> {
        val normalized = normalizeHyphen(raw.trim())
        if (normalized.isEmpty()) return "" to ""
        val match = STATION_SUBTITLE_SPLIT.find(normalized) ?: return normalized to ""
        val primary = match.groupValues[1].trim()
        val subtitle = match.groupValues[2].trim()
        if (primary.isEmpty() || subtitle.isEmpty()) return normalized to ""
        return primary to subtitle
    }

    /** trim 并剥离首尾的连接符与空白。 */
    private fun clean(raw: String?): String =
        raw?.let { EDGE_SEPARATOR.replace(it, "") } ?: ""
}
