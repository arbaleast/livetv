package com.livetv.android.domain.vod

/** 三源并发解析的全量完成摘要（只在全部适用站点结束后回调）。 */
data class VodWorkLookupSummary(
    val candidates: List<VodPlayCandidate>,
    val playableIndex: VodEpisodePlayableIndex,
    val completedSites: Set<String>,
    val failedSites: Set<String>,
    val isComplete: Boolean,
    val cacheHit: Boolean = false,
)

/** 渐进式候选池决策（纯 Kotlin，无 Android 依赖，便于 JVM 单测覆盖竞速/接力/会话隔离）。 */
sealed interface VodProgressiveDecision {
    /** 会话语代已过期或候选已处理；调用方必须彻底丢弃。 */
    data object Ignored : VodProgressiveDecision

    /** 立即以该候选起播（首个候选或前序候选失败后的接力候选）。 */
    data class StartPlayback(val candidate: VodPlayCandidate) : VodProgressiveDecision

    /** 后台增量补充候选：仅追加备用池，绝不重启播放/覆盖状态/重置失败记录。 */
    data class AppendBackup(val candidate: VodPlayCandidate) : VodProgressiveDecision

    /** 当前候选失败但仍有站点未完成：保持加载/切源等待态，等待后续候选接力。 */
    data object AwaitMoreSources : VodProgressiveDecision

    /** 全部站点已完成且当前有在播候选：静默结束。 */
    data object SourcesCompleted : VodProgressiveDecision

    /** 全部站点完成且候选池已耗尽：唯一允许上报无源错误的终态。 */
    data class NoPlayableSource(val reason: String) : VodProgressiveDecision
}

/**
 * 三源渐进式点播会话规划器（纯 JVM 可测）。
 *
 * - 会话隔离：切集/退出播放器递增 session generation，旧会话一切迟到候选/完成回调都返回 [VodProgressiveDecision.Ignored]；
 * - 首个有效候选立即 [StartPlayback]，后续候选只 [AppendBackup]；
 * - 首个候选解析/起播失败时若仍有站点未完成，返回 [AwaitMoreSources]，待新候选到达后立即接力；
 * - 只有「全部站点完成 + 候选池耗尽」才返回 [NoPlayableSource]。
 */
class VodProgressivePlaybackPlanner {

    private val pool = LinkedHashMap<String, VodPlayCandidate>()
    private val startedKeys = HashSet<String>()
    private val failedKeys = HashSet<String>()
    private var activeCandidate: VodPlayCandidate? = null
    private var sessionGeneration: Long = 0L
    private var allSourcesFinished: Boolean = false
    private var terminated: Boolean = false

    @Synchronized
    fun beginSession(targetEpisode: VodEpisodeKey = VodEpisodeKey(1, 1)): Long {
        sessionGeneration += 1
        pool.clear()
        startedKeys.clear()
        failedKeys.clear()
        activeCandidate = null
        allSourcesFinished = false
        terminated = false
        return sessionGeneration
    }

    @Synchronized
    fun cancelSession() {
        sessionGeneration += 1
        pool.clear()
        startedKeys.clear()
        failedKeys.clear()
        activeCandidate = null
        allSourcesFinished = false
        terminated = false
    }

    @Synchronized
    fun currentSession(): Long = sessionGeneration

    @Synchronized
    fun isCurrent(session: Long): Boolean = session == sessionGeneration && session != 0L

    @Synchronized
    fun activeCandidate(): VodPlayCandidate? = activeCandidate

    @Synchronized
    fun isAwaitingRelay(session: Long = sessionGeneration): Boolean =
        session == sessionGeneration && activeCandidate == null && !allSourcesFinished && !terminated

    @Synchronized
    fun allSourcesFinished(session: Long = sessionGeneration): Boolean =
        session == sessionGeneration && allSourcesFinished

    @Synchronized
    fun poolSize(): Int = pool.size

    @Synchronized
    fun failedCandidateKeys(): Set<String> = failedKeys.toSet()

    @Synchronized
    fun onCandidateReady(session: Long, candidate: VodPlayCandidate): VodProgressiveDecision {
        if (session != sessionGeneration || terminated) return VodProgressiveDecision.Ignored
        val key = keyOf(candidate)
        if (key in failedKeys || key in pool) return VodProgressiveDecision.Ignored
        pool[key] = candidate
        if (activeCandidate == null) {
            activeCandidate = candidate
            startedKeys += key
            return VodProgressiveDecision.StartPlayback(candidate)
        }
        return VodProgressiveDecision.AppendBackup(candidate)
    }

    @Synchronized
    fun onPlaybackAttemptFailed(session: Long, candidate: VodPlayCandidate): VodProgressiveDecision {
        if (session != sessionGeneration || terminated) return VodProgressiveDecision.Ignored
        val failedKey = keyOf(candidate)
        failedKeys += failedKey
        if (activeCandidate?.let { keyOf(it) } == failedKey) activeCandidate = null

        val next = pool.values.firstOrNull { candidateKey ->
            val key = keyOf(candidateKey)
            key !in failedKeys && key !in startedKeys
        }
        if (next != null) {
            activeCandidate = next
            startedKeys += keyOf(next)
            return VodProgressiveDecision.StartPlayback(next)
        }
        if (!allSourcesFinished) return VodProgressiveDecision.AwaitMoreSources
        terminated = true
        return VodProgressiveDecision.NoPlayableSource(NO_PLAYABLE_SOURCE_REASON)
    }

    @Synchronized
    fun onSourcesCompleted(session: Long, summary: VodWorkLookupSummary): VodProgressiveDecision {
        if (session != sessionGeneration || terminated) return VodProgressiveDecision.Ignored
        if (allSourcesFinished) return VodProgressiveDecision.Ignored
        allSourcesFinished = true
        for (candidate in summary.candidates) {
            val key = keyOf(candidate)
            if (key !in failedKeys && key !in pool) pool[key] = candidate
        }
        if (activeCandidate != null) return VodProgressiveDecision.SourcesCompleted
        val next = pool.values.firstOrNull { candidateKey ->
            val key = keyOf(candidateKey)
            key !in failedKeys && key !in startedKeys
        }
        if (next != null) {
            activeCandidate = next
            startedKeys += keyOf(next)
            return VodProgressiveDecision.StartPlayback(next)
        }
        terminated = true
        return VodProgressiveDecision.NoPlayableSource(NO_PLAYABLE_SOURCE_REASON)
    }

    private fun keyOf(candidate: VodPlayCandidate): String = listOf(
        candidate.siteKey,
        candidate.providerId,
        candidate.sourceId,
        candidate.episodeRef.episodeId,
    ).joinToString("|")

    companion object {
        const val NO_PLAYABLE_SOURCE_REASON: String = "暂无可用播放源，请稍后重试"
    }
}
