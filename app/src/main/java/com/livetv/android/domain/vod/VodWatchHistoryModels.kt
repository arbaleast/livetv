package com.livetv.android.domain.vod

/** 单集观看进度；`positionMs = null` 表示没有续播点（含已看完、从头重播）。 */
data class VodEpisodeProgress(
    val seasonNumber: Int,
    val episodeNumber: Int,
    val episodeName: String?,
    val positionMs: Long?,
    val durationMs: Long?,
    val completed: Boolean,
    val lastWatchedAt: Long,
)

/** 按作品聚合的观看历史；顶层字段描述最近观看的一集。 */
data class VodWatchHistoryEntry(
    val workKey: String,
    val originSiteKey: String?,
    val originWorkId: String?,
    val title: String,
    val posterUrl: String?,
    val backdropUrl: String? = null,
    val titleLogoUrl: String? = null,
    val categoryId: String?,
    val mediaType: VodCrossSiteMediaType?,
    val year: Int?,
    val area: String?,
    val genres: List<String>,
    val verifiedAliases: List<String>,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val episodeName: String?,
    val positionMs: Long?,
    val durationMs: Long?,
    val completed: Boolean,
    val lastPlayedAt: Long,
    val episodes: List<VodEpisodeProgress>,
)

/** 首屏与历史页共用的展示条目。 */
data class VodContinueWatchingItem(
    val entry: VodWatchHistoryEntry,
    val episode: VodEpisodeProgress,
)

enum class VodHistoryDayBucket {
    TODAY,
    YESTERDAY,
    EARLIER,
}

data class VodHistoryDayGroup(
    val bucket: VodHistoryDayBucket,
    val entries: List<VodWatchHistoryEntry>,
)

/** 仓库对外状态；`readOnly` 为真时禁止本进程任何写入。 */
data class VodWatchHistoryState(
    val entries: List<VodWatchHistoryEntry> = emptyList(),
    val hydrated: Boolean = false,
    val readOnly: Boolean = false,
    val skippedInvalidEntries: Int = 0,
    val migrationCount: Int = 0,
)

/** 播放会话建立或提交时记录的代次快照，用于拦截删除/清空后的迟到回写。 */
data class VodPlaybackWriteToken(
    val workKey: String,
    val clearEpoch: Long,
    val deleteRevision: Long,
)

/** 一次进度提交携带的作品与单集元数据。 */
data class VodWatchHistoryDraft(
    val workKey: String,
    val originSiteKey: String?,
    val originWorkId: String?,
    val title: String,
    val posterUrl: String?,
    val backdropUrl: String? = null,
    val titleLogoUrl: String? = null,
    val categoryId: String?,
    val mediaType: VodCrossSiteMediaType?,
    val year: Int?,
    val area: String?,
    val genres: List<String>,
    val verifiedAliases: List<String>,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val episodeName: String?,
    val positionMs: Long?,
    val durationMs: Long?,
    val completed: Boolean = false,
    /** 显式从 0ms 重播/衔接下一集时跳过短播保护，避免被播放器内部续播拉回片尾。 */
    val restartFromBeginning: Boolean = false,
)

/** v1 迁移与存量回填使用的轻量元数据（均为 VOD 点播自有元数据）。 */
data class VodLegacyHistoryMetadata(
    val title: String? = null,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val titleLogoUrl: String? = null,
    val mediaType: VodCrossSiteMediaType? = null,
    val year: Int? = null,
    val categoryId: String? = null,
    val siteKey: String? = null,
)

/** 历史点击后的起播裁决。 */
data class VodResumeDecision(
    val playNextEpisode: Boolean,
    val startPositionMs: Long,
)

/** 续播解析产出的播放目标（仅进程内瞬态，不落盘）。 */
data class VodResumePlaybackTarget(
    val seasonNumber: Int,
    val episodeNumber: Int,
    val startPositionMs: Long,
    val playNextEpisode: Boolean,
)

/** 删除/清空后的同步结果。 */
enum class VodHistoryWriteResult {
    ACCEPTED,
    STALE_TOKEN,
    READ_ONLY,
    SHORT_PLAY_SKIPPED,
    NOT_HYDRATED,
    INVALID,
}
