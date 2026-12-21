package com.livetv.android.domain.vod

/** 单集条目解析错误码。 */
enum class VodEpisodeEntryErrorCode {
    EMPTY_SEGMENT,
    MISSING_DOLLAR,
    EMPTY_TITLE,
    INVALID_URL,
}

/** 结构化单集错误；保留段序号与原始段，便于调用方记录与降级。 */
data class VodEpisodeEntryError(
    val index: Int,
    val code: VodEpisodeEntryErrorCode,
    val rawSegment: String,
)

/** 单集条目：通用解析原语的输出，站点适配器再据此构造引用。 */
data class VodEpisodeEntry(
    val title: String,
    val url: String,
)

/** 解析结果：保留成功条目与全部结构化错误。 */
data class VodEpisodeParseResult(
    val entries: List<VodEpisodeEntry>,
    val errors: List<VodEpisodeEntryError>,
) {
    val hasErrors: Boolean
        get() = errors.isNotEmpty()

    val skippedCount: Int
        get() = errors.size
}

/** 调用方对单集错误的策略。 */
enum class VodEpisodeErrorPolicy {
    /** 任一条目有错即整源失败。 */
    FAIL_SOURCE,

    /** 跳过错误条目并降级计数，保留成功条目。 */
    DEGRADE_SKIP,
}

/** 应用策略后的结果。 */
data class VodEpisodeParseOutcome(
    val entries: List<VodEpisodeEntry>,
    val errors: List<VodEpisodeEntryError>,
    val skippedCount: Int,
    val sourceFailed: Boolean,
)

/**
 * 共享 `#` / `$` 剧集串解析原语。
 *
 * 规则：末尾单个 `#` 忽略；每段只在首个 `$` 处切成标题与地址，地址中的 `$` 保留；
 * 中间空段、缺 `$`、空标题或非法/不安全地址都会产出结构化错误，绝不静默丢弃或补造。
 * 整源失败或单集跳过由 [VodEpisodeErrorPolicy] 决定。
 */
object VodEpisodeListParser {
    fun parse(raw: String?): VodEpisodeParseResult {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return VodEpisodeParseResult(emptyList(), emptyList())

        val split = splitPreservingEmpty(text)
        val segments = if (text.endsWith('#') && split.size > 1) split.dropLast(1) else split

        val entries = ArrayList<VodEpisodeEntry>(segments.size)
        val errors = ArrayList<VodEpisodeEntryError>()
        segments.forEachIndexed { index, segment ->
            if (segment.isEmpty()) {
                errors += VodEpisodeEntryError(index, VodEpisodeEntryErrorCode.EMPTY_SEGMENT, segment)
                return@forEachIndexed
            }
            val dollar = segment.indexOf('$')
            if (dollar < 0) {
                errors += VodEpisodeEntryError(index, VodEpisodeEntryErrorCode.MISSING_DOLLAR, segment)
                return@forEachIndexed
            }
            val title = segment.substring(0, dollar).trim()
            val url = segment.substring(dollar + 1).trim()
            if (title.isEmpty()) {
                errors += VodEpisodeEntryError(index, VodEpisodeEntryErrorCode.EMPTY_TITLE, segment)
                return@forEachIndexed
            }
            if (url.isEmpty() || !VodUrlSafetyPolicy.isAllowed(url)) {
                errors += VodEpisodeEntryError(index, VodEpisodeEntryErrorCode.INVALID_URL, segment)
                return@forEachIndexed
            }
            entries += VodEpisodeEntry(title, url)
        }
        return VodEpisodeParseResult(entries, errors)
    }

    fun parse(raw: String?, policy: VodEpisodeErrorPolicy): VodEpisodeParseOutcome =
        applyPolicy(parse(raw), policy)

    fun applyPolicy(
        result: VodEpisodeParseResult,
        policy: VodEpisodeErrorPolicy,
    ): VodEpisodeParseOutcome = when (policy) {
        VodEpisodeErrorPolicy.FAIL_SOURCE -> {
            if (result.errors.isEmpty()) {
                VodEpisodeParseOutcome(
                    entries = result.entries,
                    errors = emptyList(),
                    skippedCount = 0,
                    sourceFailed = false,
                )
            } else {
                VodEpisodeParseOutcome(
                    entries = emptyList(),
                    errors = result.errors,
                    skippedCount = 0,
                    sourceFailed = true,
                )
            }
        }

        VodEpisodeErrorPolicy.DEGRADE_SKIP -> VodEpisodeParseOutcome(
            entries = result.entries,
            errors = result.errors,
            skippedCount = result.errors.size,
            sourceFailed = false,
        )
    }

    /** 手动按 `#` 切分并保留空段，行为不依赖平台 split 对尾随空串的处理。 */
    private fun splitPreservingEmpty(text: String): List<String> {
        val result = ArrayList<String>()
        var start = 0
        for (index in text.indices) {
            if (text[index] == '#') {
                result += text.substring(start, index)
                start = index + 1
            }
        }
        result += text.substring(start)
        return result
    }
}
