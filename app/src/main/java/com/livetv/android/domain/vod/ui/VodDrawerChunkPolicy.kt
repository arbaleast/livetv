package com.livetv.android.domain.vod.ui

/**
 * L3 右侧选集抽屉、右上角集数胶囊、只读来源画质信息、20 集动态分段与底栏条件下一集纯策略（零 Android 依赖）。
 *
 * 新架构 L3 抽屉仅保留纯选集视图（不再展示多源/线路切换 Tab）：
 * - 右上角胶囊：多集时显示「第XX集」（单集隐藏）；
 * - 只读来源信息：展示脱敏可读来源名与 Media3 实际画质（如「当前来源：星帆 · 1080p」）；
 * - 20 集分段：总集数 `<= 20` 时不产出分段栏；`> 20` 时按 20 集切分并定位当前集；
 * - 条件下一集：仅多集且未到最后一集时显示下一集按钮；单集电影与末集隐藏。
 */
enum class VodDrawerTab {
    EPISODES,
}

data class VodDrawerHeaderPlan(
    val topEntryVisible: Boolean,
    val showTabSwitcher: Boolean,
    val defaultTab: VodDrawerTab,
)

data class VodEpisodeChunk(
    val index: Int,
    val startInclusive: Int,
    val endExclusive: Int,
    val label: String,
)

data class VodEpisodeChunkSelection(
    val chunks: List<VodEpisodeChunk>,
    val activeChunkIndex: Int,
    val offsetInChunk: Int,
) {
    val showSegmentBar: Boolean get() = chunks.isNotEmpty()
}

data class VodPrevNextState(
    val visible: Boolean,
    val prevEnabled: Boolean,
    val nextEnabled: Boolean,
)

object VodDrawerChunkPolicy {

    const val CHUNK_SIZE: Int = 20

    fun resolveDrawerHeader(episodeCount: Int): VodDrawerHeaderPlan = VodDrawerHeaderPlan(
        topEntryVisible = episodeCount > 1,
        showTabSwitcher = false,
        defaultTab = VodDrawerTab.EPISODES,
    )

    /**
     * 选集胶囊文案：仅多集作品显示简明集号（如「第 4 集」或「第02集」），避免展示长副标题被截断成省略号；
     * 无法取到有效集号时回退为「选集」，单集返回 `null`（隐藏胶囊）。
     */
    fun formatTopCapsuleLabel(
        episodeTitle: String?,
        episodeCount: Int,
        episodeNumber: Int? = null,
    ): String? {
        if (episodeCount <= 1) return null
        val trimmed = episodeTitle?.trim().orEmpty()
        if (trimmed.isNotEmpty() && COMPACT_EPISODE_LABEL_REGEX.matches(trimmed)) {
            return trimmed
        }
        if (episodeNumber != null && episodeNumber > 0) {
            return "第 $episodeNumber 集"
        }
        return "选集"
    }

    private val COMPACT_EPISODE_LABEL_REGEX = Regex("^(?:第\\s*\\d+\\s*[集话期回]|(?:EP?|P)\\s*\\d+|\\d+)$", RegexOption.IGNORE_CASE)

    /**
     * L3 只读来源与实际轨道画质展示文案（严禁包含裸 siteKey / providerId / sourceId / URL / Token）。
     */
    fun formatReadonlySourceInfo(
        sourceDisplayName: String?,
        qualityLabel: String?,
    ): String? {
        val source = sourceDisplayName?.trim()?.takeIf { it.isNotEmpty() }
        val quality = qualityLabel?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            source != null && quality != null -> "当前来源：$source · $quality"
            source != null -> "当前来源：$source"
            quality != null -> quality
            else -> null
        }
    }

    /** 底栏左下「下一集」按钮仅在多集作品且非最后一集时显示；单集与末集隐藏。 */
    fun shouldShowNextEpisode(totalEpisodes: Int, currentIndex: Int): Boolean =
        totalEpisodes > 1 && currentIndex in 0 until (totalEpisodes - 1)

    fun buildChunks(totalEpisodes: Int, activeEpisodeIndex: Int): VodEpisodeChunkSelection {
        if (totalEpisodes <= 0) {
            return VodEpisodeChunkSelection(
                chunks = emptyList(),
                activeChunkIndex = -1,
                offsetInChunk = -1,
            )
        }
        val clampedActive = activeEpisodeIndex.coerceIn(0, totalEpisodes - 1)
        if (totalEpisodes <= CHUNK_SIZE) {
            return VodEpisodeChunkSelection(
                chunks = emptyList(),
                activeChunkIndex = -1,
                offsetInChunk = clampedActive,
            )
        }
        val chunkCount = (totalEpisodes + CHUNK_SIZE - 1) / CHUNK_SIZE
        val chunks = List(chunkCount) { idx ->
            val start = idx * CHUNK_SIZE
            val end = minOf(start + CHUNK_SIZE, totalEpisodes)
            VodEpisodeChunk(
                index = idx,
                startInclusive = start,
                endExclusive = end,
                label = "${start + 1}-$end",
            )
        }
        return VodEpisodeChunkSelection(
            chunks = chunks,
            activeChunkIndex = clampedActive / CHUNK_SIZE,
            offsetInChunk = clampedActive % CHUNK_SIZE,
        )
    }

    fun resolvePrevNext(totalEpisodes: Int, currentIndex: Int): VodPrevNextState {
        if (totalEpisodes <= 1) {
            return VodPrevNextState(
                visible = false,
                prevEnabled = false,
                nextEnabled = false,
            )
        }
        val clamped = currentIndex.coerceIn(0, totalEpisodes - 1)
        return VodPrevNextState(
            visible = true,
            prevEnabled = clamped > 0,
            nextEnabled = clamped < totalEpisodes - 1,
        )
    }
}
