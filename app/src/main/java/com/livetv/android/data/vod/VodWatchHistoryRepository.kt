package com.livetv.android.data.vod

import android.content.Context
import com.livetv.android.domain.vod.VodCrossSiteMediaType
import com.livetv.android.domain.vod.VodEpisodeProgress
import com.livetv.android.domain.vod.VodHistoryWriteResult
import com.livetv.android.domain.vod.VodLegacyHistoryMetadata
import com.livetv.android.domain.vod.VodPlaybackWriteToken
import com.livetv.android.domain.vod.VodWatchHistoryDraft
import com.livetv.android.domain.vod.VodWatchHistoryEntry
import com.livetv.android.domain.vod.VodWatchHistoryPolicy
import com.livetv.android.domain.vod.VodWatchHistoryState
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * 移动端 VOD 观看历史仓库（`vod_watch_history_v2` 单键 JSON）。
 *
 * 写链路：内存快照同步更新 -> 串行 IO executor 落盘 v2，并同步旧 v1 历史以兼容详情页断点。
 * 删除/清空递增代次，播放器迟到提交凭 token 被拒绝，避免已删除记录复活。
 */
class VodWatchHistoryRepository(
    private val backend: VodKeyValueBackend,
    private val legacyStore: VodLocalLibraryStore?,
    private val clockMs: () -> Long,
    private val metadataLookup: (String) -> VodLegacyHistoryMetadata?,
    private val metadataBackfill: (VodWatchHistoryEntry) -> VodLegacyHistoryMetadata? = { null },
    private val ioExecutor: Executor,
    private val metadataExecutor: Executor = newMetadataExecutor(),
    private val onWarning: (String) -> Unit,
) {
    constructor(
        context: Context,
        legacyStore: VodLocalLibraryStore = VodLocalLibraryStore(context.applicationContext),
        clockMs: () -> Long = System::currentTimeMillis,
        metadataLookup: (String) -> VodLegacyHistoryMetadata? = { null },
        metadataBackfill: (VodWatchHistoryEntry) -> VodLegacyHistoryMetadata? = { null },
        onWarning: (String) -> Unit = {},
    ) : this(
        backend = SharedPrefsKeyValueBackend(
            context.applicationContext.getSharedPreferences(
                VodLocalLibraryStore.PREFS_NAME,
                Context.MODE_PRIVATE,
            ),
        ),
        legacyStore = legacyStore,
        clockMs = clockMs,
        metadataLookup = metadataLookup,
        metadataBackfill = metadataBackfill,
        ioExecutor = newIoExecutor(),
        metadataExecutor = newMetadataExecutor(),
        onWarning = onWarning,
    )

    private val lock = Any()
    private val mutableState = MutableStateFlow(VodWatchHistoryState())
    val state: StateFlow<VodWatchHistoryState> = mutableState.asStateFlow()

    private var entries: List<VodWatchHistoryEntry> = emptyList()
    private var hydrated = false
    private var readOnly = false
    private var skippedInvalidEntries = 0
    private var migrationCount = 0
    private var clearEpoch = 0L
    private val deleteRevisions = HashMap<String, Long>()
    private val backfillAttemptedAt = HashMap<String, Long>()
    private val backfillInFlight = HashSet<String>()

    private data class BackfillJob(
        val flightKey: String,
        val workKeys: List<String>,
        val sample: VodWatchHistoryEntry,
        val clearEpoch: Long,
    )

    init {
        ioExecutor.execute { hydrate() }
    }

    /** 等待首次读取/迁移完成；播放会话建立前调用，避免迁移前写出空快照。 */
    suspend fun awaitHydrated() {
        if (state.value.hydrated) return
        state.first { it.hydrated }
    }

    /** 为即将开始的播放会话打上下次提交所需的代次快照。 */
    fun newPlaybackToken(workKey: String): VodPlaybackWriteToken = synchronized(lock) {
        VodPlaybackWriteToken(
            workKey = workKey,
            clearEpoch = clearEpoch,
            deleteRevision = deleteRevisions[workKey] ?: 0L,
        )
    }

    /**
     * 提交一次播放进度。
     *
     * 有效提交会先同步更新内存快照，再投递串行 IO 落盘；短播保护与代次校验均在此处兜底。
     */
    fun submitProgress(
        draft: VodWatchHistoryDraft,
        token: VodPlaybackWriteToken,
        actualPlayedMs: Long,
    ): VodHistoryWriteResult {
        val snapshot: List<VodWatchHistoryEntry>
        val mergedEntry: VodWatchHistoryEntry
        val writeGeneration: Long
        val writeClearEpoch: Long
        synchronized(lock) {
            if (!hydrated) return VodHistoryWriteResult.NOT_HYDRATED
            if (readOnly) return VodHistoryWriteResult.READ_ONLY
            if (token.workKey != draft.workKey ||
                token.clearEpoch != clearEpoch ||
                token.deleteRevision != (deleteRevisions[draft.workKey] ?: 0L)
            ) {
                return VodHistoryWriteResult.STALE_TOKEN
            }
            if (draft.workKey.isBlank() || draft.workKey.contains("://")) {
                return VodHistoryWriteResult.INVALID
            }
            if (draft.seasonNumber < 0 || draft.episodeNumber < 1) {
                return VodHistoryWriteResult.INVALID
            }
            if (draft.positionMs != null && draft.positionMs < 0L) {
                return VodHistoryWriteResult.INVALID
            }
            if (draft.durationMs != null && draft.durationMs < 0L) {
                return VodHistoryWriteResult.INVALID
            }
            val existing = entries.firstOrNull { it.workKey == draft.workKey }
            val safeDraft = draft.copy(
                title = VodWatchHistoryPolicy.titleForStorage(
                    draft.title,
                    draft.originWorkId ?: draft.workKey,
                ),
                durationMs = draft.durationMs?.takeIf { it > 0L },
            )
            if (!safeDraft.completed && !safeDraft.restartFromBeginning &&
                actualPlayedMs < VodWatchHistoryPolicy.MIN_VALID_PLAYBACK_MS
            ) {
                return VodHistoryWriteResult.SHORT_PLAY_SKIPPED
            }
            val nowMs = clockMs()
            val merged = VodWatchHistoryPolicy.mergeEpisode(
                existing = existing,
                draft = safeDraft,
                nowMs = nowMs,
                actualPlayedMs = actualPlayedMs,
                completedOverride = if (safeDraft.completed) true else null,
            ) ?: return VodHistoryWriteResult.INVALID
            mergedEntry = merged
            entries = VodWatchHistoryPolicy.limitWorks(
                entries.filterNot { it.workKey == merged.workKey } + merged,
                keepWorkKey = merged.workKey,
            )
            snapshot = entries
            writeGeneration = deleteRevisions[merged.workKey] ?: 0L
            writeClearEpoch = clearEpoch
            publishLocked()
        }
        enqueuePersist(
            snapshot = snapshot,
            v1Record = mergedEntry,
            removedV1Ids = emptyList(),
            clearLegacyV1 = false,
            marker = null,
            operation = "progress",
            writeGeneration = writeGeneration,
            writeClearEpoch = writeClearEpoch,
        )
        requestMetadataBackfill()
        return VodHistoryWriteResult.ACCEPTED
    }

    /** 删除单条作品历史；同步递增该作品的删除代次。 */
    fun delete(workKey: String): Boolean {
        val snapshot: List<VodWatchHistoryEntry>
        val removedV1Ids: List<String>
        val generation: Long
        val epoch: Long
        synchronized(lock) {
            if (!hydrated || readOnly) return false
            generation = (deleteRevisions[workKey] ?: 0L) + 1L
            deleteRevisions[workKey] = generation
            val existing = entries.firstOrNull { it.workKey == workKey }
            removedV1Ids = existing?.let { legacyIdsFor(it) }.orEmpty()
            entries = entries.filterNot { it.workKey == workKey }
            val numericId = workKey.substringAfterLast(':')
            backfillAttemptedAt.remove(workKey)
            backfillAttemptedAt.keys.removeAll { it.substringAfterLast(':') == numericId }
            snapshot = entries
            epoch = clearEpoch
            publishLocked()
        }
        enqueuePersist(
            snapshot = snapshot,
            v1Record = null,
            removedV1Ids = removedV1Ids,
            clearLegacyV1 = false,
            marker = null,
            operation = "delete",
            writeGeneration = generation,
            writeClearEpoch = epoch,
        )
        return true
    }

    /** 清空全部历史；递增全局清空代次，使所有进行中的播放提交失效。 */
    fun clearAll(): Boolean {
        synchronized(lock) {
            if (!hydrated || readOnly) return false
            clearEpoch += 1L
            entries = emptyList()
            backfillAttemptedAt.clear()
            publishLocked()
        }
        enqueuePersist(
            snapshot = emptyList(),
            v1Record = null,
            removedV1Ids = emptyList(),
            clearLegacyV1 = true,
            marker = "1",
            operation = "clearAll",
            writeGeneration = 0L,
            writeClearEpoch = clearEpoch,
        )
        return true
    }

    /** 等此前已投递的落盘任务全部完成；回调在 IO 线程执行。 */
    fun flush(onDone: (() -> Unit)? = null) {
        try {
            ioExecutor.execute { onDone?.invoke() }
        } catch (error: Exception) {
            onWarning("vod_watch_history flush rejected: ${error.javaClass.simpleName} ${error.message.orEmpty()}")
        }
    }

    private fun hydrate() {
        var readFailed = false
        val raw = try {
            backend.getString(VodWatchHistoryPolicy.KEY_V2)
        } catch (error: Exception) {
            onWarning("vod_watch_history read_v2_failed: ${error.javaClass.simpleName} ${error.message.orEmpty()}")
            readFailed = true
            null
        }
        if (readFailed) {
            synchronized(lock) {
                hydrated = true
                readOnly = true
                publishLocked()
            }
            return
        }
        val marker = try {
            backend.getString(VodWatchHistoryPolicy.KEY_V1_MIGRATED)
        } catch (_: Exception) {
            null
        }
        if (raw != null) {
            val decoded = VodWatchHistoryJson.decode(raw)
            synchronized(lock) {
                entries = if (decoded.readOnly && decoded.schemaVersion == null) {
                    emptyList()
                } else if (decoded.readOnly) {
                    decoded.entries
                } else {
                    decoded.entries.filterNot(::isLegacyShortRecord)
                }
                readOnly = decoded.readOnly
                skippedInvalidEntries = decoded.skippedEntries
                hydrated = true
                publishLocked()
            }
            if (decoded.readOnly) {
                onWarning("vod_watch_history read_only schemaVersion=${decoded.schemaVersion} key=${VodWatchHistoryPolicy.KEY_V2}")
            }
            if (decoded.skippedEntries > 0) {
                onWarning("vod_watch_history skipped_entries=${decoded.skippedEntries} key=${VodWatchHistoryPolicy.KEY_V2}")
            }
            requestMetadataBackfill()
            return
        }
        if (marker == "1") {
            synchronized(lock) {
                entries = emptyList()
                hydrated = true
                publishLocked()
            }
            return
        }
        migrateV1()
    }

    private fun migrateV1() {
        val migrated = try {
            legacyPayloads()
        } catch (error: Exception) {
            onWarning("vod_watch_history migrate_v1_read_failed: ${error.javaClass.simpleName} ${error.message.orEmpty()}")
            emptyList()
        }
        if (migrated.isNotEmpty()) {
            val encoded = VodWatchHistoryJson.encode(migrated)
            val written = try {
                backend.putString(VodWatchHistoryPolicy.KEY_V2, encoded)
                true
            } catch (error: Exception) {
                onWarning("vod_watch_history migrate_v1_write_failed: ${error.javaClass.simpleName} ${error.message.orEmpty()}")
                false
            }
            if (written) {
                try {
                    backend.putString(VodWatchHistoryPolicy.KEY_V1_MIGRATED, "1")
                } catch (error: Exception) {
                    onWarning("vod_watch_history migrate_v1_marker_failed: ${error.javaClass.simpleName} ${error.message.orEmpty()}")
                }
            }
        } else {
            try {
                backend.putString(VodWatchHistoryPolicy.KEY_V1_MIGRATED, "1")
            } catch (_: Exception) {
                // 标记写失败时下次启动会再次尝试迁移，不影响本次空结果。
            }
        }
        synchronized(lock) {
            entries = migrated
            migrationCount = migrated.size
            hydrated = true
            publishLocked()
        }
        requestMetadataBackfill()
    }

    /** 旧版本迁移曾写入不足 5 秒的 legacy 记录；加载时从内存视图剔除，后续写入自然回写清理。 */
    private fun isLegacyShortRecord(entry: VodWatchHistoryEntry): Boolean =
        entry.workKey.startsWith("legacy:") &&
            !entry.completed &&
            entry.positionMs != null &&
            entry.positionMs < VodWatchHistoryPolicy.MIN_VALID_PLAYBACK_MS

    private fun legacyPayloads(): List<VodWatchHistoryEntry> {
        val store = legacyStore ?: return emptyList()
        val latestByWorkId = LinkedHashMap<String, VodLocalWatchHistory>()
        store.loadWatchHistory().forEach { item ->
            if (item.workId.contains("://")) return@forEach
            val previous = latestByWorkId[item.workId]
            if (previous == null || item.updatedAt > previous.updatedAt) {
                latestByWorkId[item.workId] = item
            }
        }
        return latestByWorkId.values.filter { item ->
            // v1 无短播保护，迁移时丢弃不足 5 秒且无有效断点的旧记录，避免历史页出现 00:04 空轨。
            item.positionMs >= VodWatchHistoryPolicy.MIN_VALID_PLAYBACK_MS
        }.map { item ->
            val metadata = metadataLookup(item.workId)
            val originSiteKey = metadata?.siteKey?.takeIf { it.isNotBlank() }
                ?: item.workId.takeIf { it.all(Char::isDigit) }?.let { "tmdb" }
            val mediaType = metadata?.mediaType
            val categoryId = metadata?.categoryId?.takeIf { it.isNotBlank() }
                ?: when (mediaType) {
                    VodCrossSiteMediaType.MOVIE -> "movie"
                    VodCrossSiteMediaType.SERIES -> "tv"
                    else -> null
                }
            val workKey = if (mediaType != null && originSiteKey != null) {
                VodWatchHistoryPolicy.workKeyFor(originSiteKey, item.workId, categoryId)
            } else {
                "legacy:${item.workId}"
            }
            val normalized = VodWatchHistoryPolicy.normalizeSeasonEpisodes(
                mediaType = mediaType,
                workKey = workKey,
                seasonNumber = item.seasonNumber,
                episodeNumber = item.episodeNumber,
            )
            val position = item.positionMs.takeIf { it > 0L }
            val episode = VodEpisodeProgress(
                seasonNumber = normalized.first,
                episodeNumber = normalized.second,
                episodeName = null,
                positionMs = position,
                durationMs = null,
                completed = false,
                lastWatchedAt = item.updatedAt,
            )
            val snapshotTitle = VodWatchHistoryPolicy.titleForStorage(metadata?.title, item.workId)
            if (snapshotTitle.isEmpty() && metadata?.title?.trim()?.isNotEmpty() == true) {
                onWarning("vod_watch_history migrate_v1_placeholder_title workId=${item.workId}")
            }
            VodWatchHistoryEntry(
                workKey = workKey,
                originSiteKey = originSiteKey,
                originWorkId = item.workId,
                title = snapshotTitle,
                posterUrl = metadata?.posterUrl?.takeIf { it.isNotBlank() },
                backdropUrl = metadata?.backdropUrl?.takeIf { it.isNotBlank() },
                titleLogoUrl = metadata?.titleLogoUrl?.takeIf { it.isNotBlank() },
                categoryId = categoryId,
                mediaType = mediaType,
                year = metadata?.year,
                area = null,
                genres = emptyList(),
                verifiedAliases = emptyList(),
                seasonNumber = normalized.first,
                episodeNumber = normalized.second,
                episodeName = null,
                positionMs = position,
                durationMs = null,
                completed = false,
                lastPlayedAt = item.updatedAt,
                episodes = listOf(episode),
            )
        }.let { VodWatchHistoryPolicy.limitWorks(it) }
    }

    /**
     * 在首屏「继续观看」或历史页加载展示时触发：按作品单飞回填缺失元数据并回写 v2。
     *
     * 同一 TMDB workId 的在途请求只发一次；失败后在冷却期内不重复尝试，首屏再次加载可触发重试。
     */
    fun requestMetadataBackfill() {
        val jobs = synchronized(lock) {
            if (!hydrated || readOnly) {
                emptyList()
            } else {
                val nowMs = clockMs()
                val candidates = entries.filter {
                    needsMetadataBackfill(it) && canAttemptBackfill(it.workKey, nowMs)
                }
                if (candidates.isEmpty()) {
                    emptyList()
                } else {
                    val pending = ArrayList<BackfillJob>()
                    candidates.groupBy(::metadataFlightKey).forEach { (flightKey, group) ->
                        if (backfillInFlight.add(flightKey)) {
                            group.forEach { backfillAttemptedAt[it.workKey] = nowMs }
                            pending += BackfillJob(
                                flightKey = flightKey,
                                workKeys = group.map { it.workKey },
                                sample = group.first(),
                                clearEpoch = clearEpoch,
                            )
                        }
                    }
                    pending
                }
            }
        }
        jobs.forEach { job ->
            try {
                metadataExecutor.execute { runMetadataBackfill(job) }
            } catch (error: Exception) {
                synchronized(lock) {
                    backfillInFlight.remove(job.flightKey)
                    job.workKeys.forEach { backfillAttemptedAt.remove(it) }
                }
                onWarning(
                    "vod_watch_history backfill_enqueue_failed " +
                        "${error.javaClass.simpleName} ${error.message.orEmpty()}",
                )
            }
        }
    }

    private fun needsMetadataBackfill(entry: VodWatchHistoryEntry): Boolean {
        if (VodWatchHistoryPolicy.isPlaceholderEntryTitle(entry)) return true
        if (entry.posterUrl.isNullOrBlank()) return true
        val tmdbLike = entry.originSiteKey.isNullOrBlank() ||
            entry.originSiteKey.equals("tmdb", ignoreCase = true) ||
            entry.workKey.startsWith("legacy:") ||
            entry.workKey.startsWith("tmdb:")
        // 非 TMDB 源没有横版剧照与标题 Logo，只用竖版海报做模糊兜底，避免无意义回填循环。
        if (tmdbLike && (entry.backdropUrl.isNullOrBlank() || entry.titleLogoUrl.isNullOrBlank())) {
            return true
        }
        return tmdbLike && (entry.mediaType == null || entry.year == null)
    }

    private fun canAttemptBackfill(workKey: String, nowMs: Long): Boolean {
        val lastAttemptAt = backfillAttemptedAt[workKey] ?: return true
        return nowMs - lastAttemptAt >= BACKFILL_RETRY_COOLDOWN_MS
    }

    private fun metadataFlightKey(entry: VodWatchHistoryEntry): String {
        val workId = entry.originWorkId?.trim()?.takeIf { it.isNotEmpty() }
            ?: legacyIdFromWorkKey(entry.workKey)
        val tmdbLike = entry.originSiteKey.isNullOrBlank() ||
            entry.originSiteKey.equals("tmdb", ignoreCase = true) ||
            entry.workKey.startsWith("legacy:") ||
            entry.workKey.startsWith("tmdb:")
        return if (tmdbLike && workId != null && workId.all(Char::isDigit)) {
            "tmdb:$workId"
        } else {
            entry.workKey
        }
    }

    private fun runMetadataBackfill(job: BackfillJob) {
        val metadata = runCatching { metadataBackfill(job.sample) }.getOrNull()
        synchronized(lock) {
            backfillInFlight.remove(job.flightKey)
            if (metadata != null &&
                hydrated &&
                !readOnly &&
                job.clearEpoch == clearEpoch
            ) {
                var changed = false
                job.workKeys.forEach { workKey ->
                    if (applyMetadataBackfillLocked(workKey, metadata)) changed = true
                }
                if (changed) {
                    publishLocked()
                    val generation = job.workKeys.mapNotNull { workKey ->
                        deleteRevisions[workKey]
                    }.maxOrNull() ?: 0L
                    enqueuePersist(
                        snapshot = entries,
                        v1Record = null,
                        removedV1Ids = emptyList(),
                        clearLegacyV1 = false,
                        marker = null,
                        operation = "backfill",
                        writeGeneration = generation,
                        writeClearEpoch = clearEpoch,
                    )
                }
            }
        }
        // 同 workId 的其他旧键可能因单飞被跳过；等当前请求结束后再补一轮（attempted 防止失败重试循环）。
        requestMetadataBackfill()
    }

    private fun applyMetadataBackfillLocked(
        workKey: String,
        metadata: VodLegacyHistoryMetadata,
    ): Boolean {
        val index = entries.indexOfFirst { it.workKey == workKey }
        if (index < 0) return false
        val current = entries[index]
        val currentWorkId = current.originWorkId?.trim()?.takeIf { it.isNotEmpty() }
            ?: legacyIdFromWorkKey(current.workKey)
            ?: current.workKey
        val metadataTitle = VodWatchHistoryPolicy.titleForStorage(metadata.title, currentWorkId)
        val title = if (VodWatchHistoryPolicy.isPlaceholderEntryTitle(current)) {
            metadataTitle
        } else {
            current.title
        }
        val posterUrl = current.posterUrl?.takeIf { it.isNotBlank() }
            ?: metadata.posterUrl?.takeIf { it.isNotBlank() }
        val backdropUrl = current.backdropUrl?.takeIf { it.isNotBlank() }
            ?: metadata.backdropUrl?.takeIf { it.isNotBlank() }
        val titleLogoUrl = current.titleLogoUrl?.takeIf { it.isNotBlank() }
            ?: metadata.titleLogoUrl?.takeIf { it.isNotBlank() }
        val mediaType = current.mediaType ?: metadata.mediaType
        val categoryId = current.categoryId?.takeIf { it.isNotBlank() }
            ?: metadata.categoryId?.takeIf { it.isNotBlank() }
            ?: when (mediaType) {
                VodCrossSiteMediaType.MOVIE -> "movie"
                VodCrossSiteMediaType.SERIES -> "tv"
                else -> null
            }
        val year = current.year ?: metadata.year
        val originSiteKey = current.originSiteKey?.takeIf { it.isNotBlank() }
            ?: metadata.siteKey?.takeIf { it.isNotBlank() }
            ?: if (current.workKey.startsWith("legacy:")) "tmdb" else null
        val originWorkId = current.originWorkId?.takeIf { it.isNotBlank() }
            ?: legacyIdFromWorkKey(current.workKey)
        val enriched = current.copy(
            title = title,
            posterUrl = posterUrl,
            backdropUrl = backdropUrl,
            titleLogoUrl = titleLogoUrl,
            categoryId = categoryId,
            mediaType = mediaType,
            year = year,
            originSiteKey = originSiteKey,
            originWorkId = originWorkId,
        )
        val targetKey = canonicalWorkKeyFor(enriched)
        val incoming = enriched.copy(workKey = targetKey)
        val existingAtTarget = if (targetKey != current.workKey) {
            entries.firstOrNull { it.workKey == targetKey }
        } else {
            null
        }
        val updated = when {
            targetKey == current.workKey -> entries.toMutableList().apply { set(index, incoming) }
            existingAtTarget != null -> {
                val merged = mergeCanonicalEntries(existingAtTarget, incoming)
                entries.filterNot { it.workKey == current.workKey || it.workKey == targetKey } + merged
            }
            else -> entries.map { if (it.workKey == current.workKey) incoming else it }
        }
        if (updated == entries) return false
        entries = VodWatchHistoryPolicy.limitWorks(updated, keepWorkKey = targetKey)
        backfillAttemptedAt[targetKey] = clockMs()
        return true
    }

    private fun canonicalWorkKeyFor(entry: VodWatchHistoryEntry): String {
        if (entry.workKey.startsWith("tmdb:") || entry.workKey.startsWith("site:")) return entry.workKey
        val originSite = entry.originSiteKey?.takeIf { it.isNotBlank() }
        val originWorkId = entry.originWorkId?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
        val mediaType = entry.mediaType
        return if (originSite != null && originWorkId != null && mediaType != null) {
            val categoryId = entry.categoryId?.takeIf { it.isNotBlank() }
                ?: if (mediaType == VodCrossSiteMediaType.MOVIE) "movie" else "tv"
            VodWatchHistoryPolicy.workKeyFor(originSite, originWorkId, categoryId)
        } else {
            entry.workKey
        }
    }

    private fun mergeCanonicalEntries(
        existing: VodWatchHistoryEntry,
        incoming: VodWatchHistoryEntry,
    ): VodWatchHistoryEntry {
        val byEpisode = LinkedHashMap<String, VodEpisodeProgress>()
        (existing.episodes + incoming.episodes)
            .sortedBy { it.lastWatchedAt }
            .forEach { episode ->
                byEpisode[VodWatchHistoryPolicy.episodeKey(episode.seasonNumber, episode.episodeNumber)] = episode
            }
        val episodes = byEpisode.values
            .sortedWith(
                compareByDescending<VodEpisodeProgress> { it.lastWatchedAt }
                    .thenByDescending { it.seasonNumber }
                    .thenByDescending { it.episodeNumber },
            )
            .take(VodWatchHistoryPolicy.MAX_EPISODES_PER_WORK)
        val newest = if (incoming.lastPlayedAt > existing.lastPlayedAt) incoming else existing
        val older = if (newest === incoming) existing else incoming
        val title = sequenceOf(newest, older)
            .map { VodWatchHistoryPolicy.titleForStorage(it.title, it.originWorkId ?: it.workKey) }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        val topEpisode = episodes.maxWithOrNull(
            compareBy<VodEpisodeProgress> { it.lastWatchedAt }
                .thenBy { it.seasonNumber }
                .thenBy { it.episodeNumber },
        )
        return newest.copy(
            title = title,
            posterUrl = sequenceOf(newest.posterUrl, older.posterUrl)
                .firstOrNull { !it.isNullOrBlank() },
            backdropUrl = sequenceOf(newest.backdropUrl, older.backdropUrl)
                .firstOrNull { !it.isNullOrBlank() },
            titleLogoUrl = sequenceOf(newest.titleLogoUrl, older.titleLogoUrl)
                .firstOrNull { !it.isNullOrBlank() },
            categoryId = newest.categoryId?.takeIf { it.isNotBlank() }
                ?: older.categoryId?.takeIf { it.isNotBlank() },
            mediaType = newest.mediaType ?: older.mediaType,
            year = newest.year ?: older.year,
            area = newest.area?.takeIf { it.isNotBlank() } ?: older.area?.takeIf { it.isNotBlank() },
            genres = newest.genres.ifEmpty { older.genres },
            verifiedAliases = newest.verifiedAliases.ifEmpty { older.verifiedAliases },
            originSiteKey = newest.originSiteKey?.takeIf { it.isNotBlank() }
                ?: older.originSiteKey?.takeIf { it.isNotBlank() },
            originWorkId = newest.originWorkId?.takeIf { it.isNotBlank() }
                ?: older.originWorkId?.takeIf { it.isNotBlank() },
            seasonNumber = topEpisode?.seasonNumber ?: newest.seasonNumber,
            episodeNumber = topEpisode?.episodeNumber ?: newest.episodeNumber,
            episodeName = topEpisode?.episodeName ?: newest.episodeName,
            positionMs = topEpisode?.positionMs ?: newest.positionMs,
            durationMs = topEpisode?.durationMs ?: newest.durationMs,
            completed = topEpisode?.completed ?: newest.completed,
            lastPlayedAt = maxOf(existing.lastPlayedAt, incoming.lastPlayedAt),
            episodes = episodes,
        )
    }

    private fun enqueuePersist(
        snapshot: List<VodWatchHistoryEntry>,
        v1Record: VodWatchHistoryEntry?,
        removedV1Ids: List<String>,
        clearLegacyV1: Boolean,
        marker: String?,
        operation: String,
        writeGeneration: Long,
        writeClearEpoch: Long,
    ) {
        try {
            ioExecutor.execute {
                var ok = true
                try {
                    backend.putString(
                        VodWatchHistoryPolicy.KEY_V2,
                        VodWatchHistoryJson.encode(snapshot),
                    )
                } catch (error: Exception) {
                    ok = false
                    onWarning(
                        "vod_watch_history persist_failed op=$operation key=${VodWatchHistoryPolicy.KEY_V2} " +
                            "generation=$writeGeneration clearEpoch=$writeClearEpoch " +
                            "${error.javaClass.simpleName} ${error.message.orEmpty()}",
                    )
                }
                val store = legacyStore
                if (store != null) {
                    try {
                        if (clearLegacyV1) {
                            store.clearWatchHistory()
                        }
                        removedV1Ids.forEach { store.removeWatchHistory(it) }
                        if (v1Record != null) {
                            val v1Id = v1Record.originWorkId
                                ?: legacyIdFromWorkKey(v1Record.workKey)
                            if (!v1Id.isNullOrBlank()) {
                                store.recordWatchProgress(
                                    workId = v1Id,
                                    seasonNumber = v1Record.seasonNumber,
                                    episodeNumber = v1Record.episodeNumber,
                                    positionMs = if (v1Record.completed) {
                                        v1Record.durationMs ?: 0L
                                    } else {
                                        v1Record.positionMs ?: 0L
                                    },
                                )
                            }
                        }
                    } catch (error: Exception) {
                        onWarning(
                            "vod_watch_history persist_v1_failed op=$operation " +
                                "${error.javaClass.simpleName} ${error.message.orEmpty()}",
                        )
                    }
                }
                if (ok && marker != null) {
                    try {
                        backend.putString(VodWatchHistoryPolicy.KEY_V1_MIGRATED, marker)
                    } catch (error: Exception) {
                        onWarning(
                            "vod_watch_history persist_marker_failed op=$operation " +
                                "${error.javaClass.simpleName} ${error.message.orEmpty()}",
                        )
                    }
                }
            }
        } catch (error: Exception) {
            onWarning(
                "vod_watch_history enqueue_failed op=$operation " +
                    "${error.javaClass.simpleName} ${error.message.orEmpty()}",
            )
        }
    }

    private fun legacyIdsFor(entry: VodWatchHistoryEntry): List<String> {
        val ids = LinkedHashSet<String>()
        entry.originWorkId?.takeIf { it.isNotBlank() }?.let(ids::add)
        legacyIdFromWorkKey(entry.workKey)?.takeIf { it.isNotBlank() }?.let(ids::add)
        return ids.toList()
    }

    private fun legacyIdFromWorkKey(workKey: String): String? = when {
        workKey.startsWith("legacy:") -> workKey.removePrefix("legacy:")
        workKey.startsWith("site:") -> workKey.removePrefix("site:").substringAfter(':', "")
        workKey.startsWith("tmdb:") -> workKey.substringAfterLast(':', "")
        else -> null
    }

    private fun publishLocked() {
        mutableState.value = VodWatchHistoryState(
            entries = entries,
            hydrated = hydrated,
            readOnly = readOnly,
            skippedInvalidEntries = skippedInvalidEntries,
            migrationCount = migrationCount,
        )
    }

    companion object {
        private const val BACKFILL_RETRY_COOLDOWN_MS: Long = 30_000L

        private fun newIoExecutor(): Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "vod-watch-history-io").apply { isDaemon = true }
            }

        private fun newMetadataExecutor(): Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "vod-watch-history-meta").apply { isDaemon = true }
            }
    }
}
