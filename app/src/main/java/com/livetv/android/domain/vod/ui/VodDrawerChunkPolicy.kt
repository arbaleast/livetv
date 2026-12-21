package com.livetv.android.domain.vod.ui

/**
 * L3 右侧抽屉模式切换、右上角状态胶囊文案、20 集动态分段与底栏条件下一集纯策略（零 Android 依赖）。
 *
 * - 右上角状态胶囊：多集多线「第XX集 · 线路 X」、单集多线「线路 X」、多集单线「第XX集」、单集单线隐藏；
 * - 抽屉模式：多集多线时顶部提供「选集 | 线路」胶囊切换；单线隐藏「线路」Tab；单集多线默认进线路页；
 * - 20 集分段：总集数 `<= 20` 时不产出分段栏；`> 20` 时按 20 集切分并定位当前集；
 * - 条件下一集：仅多集且未到最后一集时显示下一集按钮；单集电影与末集隐藏。
 */
enum class VodDrawerTab {
    EPISODES,
    LINES,
}

data class VodDrawerHeaderPlan(
    val topEntryVisible: Boolean,
    val topEntryIsLinesOnly: Boolean,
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

    fun resolveDrawerHeader(episodeCount: Int, lineCount: Int): VodDrawerHeaderPlan {
        val multiEpisode = episodeCount > 1
        val multiLine = lineCount > 1
        return when {
            multiEpisode && multiLine -> VodDrawerHeaderPlan(
                topEntryVisible = true,
                topEntryIsLinesOnly = false,
                showTabSwitcher = true,
                defaultTab = VodDrawerTab.EPISODES,
            )
            multiEpisode -> VodDrawerHeaderPlan(
                topEntryVisible = true,
                topEntryIsLinesOnly = false,
                showTabSwitcher = false,
                defaultTab = VodDrawerTab.EPISODES,
            )
            multiLine -> VodDrawerHeaderPlan(
                topEntryVisible = true,
                topEntryIsLinesOnly = true,
                showTabSwitcher = false,
                defaultTab = VodDrawerTab.LINES,
            )
            else -> VodDrawerHeaderPlan(
                topEntryVisible = false,
                topEntryIsLinesOnly = false,
                showTabSwitcher = false,
                defaultTab = VodDrawerTab.EPISODES,
            )
        }
    }

    /**
     * 右上角合并状态胶囊文案：
     * - 多集多线：`第XX集 · 线路 X`
     * - 单集多线：`线路 X`
     * - 多集单线：`第XX集`
     * - 单集且单线：返回 `null`（隐藏胶囊）
     */
    fun formatTopCapsuleLabel(
        episodeTitle: String?,
        episodeCount: Int,
        lineIndex: Int,
        lineCount: Int,
    ): String? {
        val multiEpisode = episodeCount > 1
        val multiLine = lineCount > 1
        if (!multiEpisode && !multiLine) return null
        val epPart = if (multiEpisode) {
            episodeTitle?.trim()?.takeIf { it.isNotEmpty() } ?: "选集"
        } else {
            null
        }
        val linePart = if (multiLine) {
            val displayNum = if (lineIndex in 0 until lineCount) lineIndex + 1 else 1
            "线路 $displayNum"
        } else {
            null
        }
        return when {
            epPart != null && linePart != null -> "$epPart · $linePart"
            epPart != null -> epPart
            else -> linePart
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
