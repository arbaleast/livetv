package com.livetv.android.domain.vod.ui

import com.livetv.android.domain.vod.VodEpisodeSourceStatus
import com.livetv.android.domain.vod.VodSeasonAvailabilityResult

/**
 * L2 剧集播放源四态文案与切季世代协调器（纯 Kotlin，零 Android 依赖）。
 */
object VodEpisodeStatusPresentation {

    fun labelFor(status: VodEpisodeSourceStatus?): String? = when (status) {
        VodEpisodeSourceStatus.AVAILABLE -> "有源"
        VodEpisodeSourceStatus.NO_MATCH -> "暂无源"
        VodEpisodeSourceStatus.CHECKING,
        VodEpisodeSourceStatus.UNKNOWN,
        null -> null
    }

    /** 全部四态（含暂无匹配、未查明、检查中）均保持乐观可点击。 */
    fun isClickable(status: VodEpisodeSourceStatus?): Boolean = true
}

/**
 * L2 按季来源检查世代协调器：切季、进入 L3 或退出页面时递增世代，自动丢弃过期回调。
 */
class VodSeasonAvailabilityCoordinator {

    var activeGeneration: Long = 0L
        private set

    var activeSeasonNumber: Int? = null
        private set

    var isChecking: Boolean = false
        private set

    var episodeStatuses: Map<Int, VodEpisodeSourceStatus> = emptyMap()
        private set

    fun beginSeason(seasonNumber: Int, expectedEpisodeNumbers: List<Int>): Long {
        activeGeneration += 1L
        activeSeasonNumber = seasonNumber
        isChecking = expectedEpisodeNumbers.isNotEmpty()
        episodeStatuses = expectedEpisodeNumbers.associateWith { VodEpisodeSourceStatus.CHECKING }
        return activeGeneration
    }

    fun applyProgress(
        generation: Long,
        seasonNumber: Int,
        result: VodSeasonAvailabilityResult,
    ): Boolean {
        if (generation != activeGeneration || seasonNumber != activeSeasonNumber) {
            return false
        }
        episodeStatuses = result.episodeStatuses
        val anyStillChecking = result.episodeStatuses.values.any { it == VodEpisodeSourceStatus.CHECKING }
        isChecking = !result.isComplete && anyStillChecking
        return true
    }

    fun cancelActive() {
        activeGeneration += 1L
        isChecking = false
    }
}
