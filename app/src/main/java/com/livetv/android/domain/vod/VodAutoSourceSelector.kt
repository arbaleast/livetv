package com.livetv.android.domain.vod

import kotlin.math.abs
import kotlin.math.max

enum class VodAutoDecisionStatus {
    WAIT,
    PLAY,
    FAILED,
}

enum class VodAutoDecisionReason {
    BASELINE_SATISFIED_IMMEDIATE,
    COLD_START_FAST_START,
    UPGRADE_COMPLETED,
    UPGRADE_WINDOW_EXPIRED,
    GLOBAL_DEADLINE_EXPIRED,
    UPGRADE_WAITING,
    AWAITING_READY_CANDIDATE,
    LOW_VALUE_UPGRADE_IMMEDIATE,
    NO_EXACT_MATCH_CANDIDATES,
    ALL_CANDIDATES_FAILED,
}

enum class VodAutoRejectionReason {
    NOT_EXACT_MATCH,
    UNSAFE_URL,
    CIRCUIT_OPEN,
    UNAVAILABLE,
    UNVERIFIED,
    GEO_OR_ROLE_BLOCKED,
}

enum class VodPlaybackSwitchTrigger {
    QUALITY_ONLY,
    UNRECOVERABLE_HTTP_OR_NETWORK,
    CONTINUOUS_LOAD_TIMEOUT,
    FIRST_FRAME_FAILED,
    SUSTAINED_REBUFFERING,
    MID_PLAYBACK_SOURCE_LOST,
    PERSISTENT_PLAYER_FAILURE,
}

enum class VodStablePlaybackSwitchDecision {
    KEEP_CURRENT,
    ALLOW_FAILOVER,
}

/**
 * 自动池候选。`readyAtMs` 为 `null` 表示仍在准备，`> nowMs` 表示未来就绪；
 * `webLabels` 只参与 2–4 层接近时的弱平局，`discontinuityCount` 不参与惩罚。
 */
data class VodAutoSourceCandidate(
    val siteKey: String,
    val providerId: String,
    val sourceId: String,
    val mediaUrl: String,
    val matchStatus: VodMatchStatus = VodMatchStatus.EXACT_MATCH,
    val availability: VodSourceAvailability = VodSourceAvailability.AVAILABLE,
    val error: VodSiteError? = null,
    val circuitOpen: Boolean = false,
    val readyAtMs: Long? = null,
    val qualityKey: VodQualityKey = VodQualityKey(siteKey, providerId),
    val webLabels: Set<String> = emptySet(),
    val discontinuityCount: Int = 0,
    val displayName: String = "",
    val episodeId: String = "",
) {
    init {
        require(sourceId.isNotBlank()) { "sourceId must not be blank" }
        require(discontinuityCount >= 0) { "discontinuityCount must not be negative" }
    }
}

data class VodAutoRejectedCandidate(
    val candidate: VodAutoSourceCandidate,
    val reason: VodAutoRejectionReason,
)

data class VodAutoCandidatePool(
    val eligible: List<VodAutoSourceCandidate>,
    val rejected: List<VodAutoRejectedCandidate>,
)

data class VodAutoSourceDecision(
    val status: VodAutoDecisionStatus,
    val selected: VodAutoSourceCandidate? = null,
    val reason: VodAutoDecisionReason,
    val waitedMs: Long = 0L,
    val deadlineAtMs: Long? = null,
    val rejected: List<VodAutoRejectedCandidate> = emptyList(),
)

/**
 * 纯 Kotlin 自动择优策略与假时钟状态机。
 *
 * 本类不发起网络、不操作 ExoPlayer、不持久化 URL；候选准入、排序、500 ms 有界升级与
 * 稳定播放期切源约束均可在 JVM 单测中直接验证。
 */
class VodAutoSourceSelector(
    private val qualityStore: VodSourceQualityStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val minSamples: Int = qualityStore.minSamples,
    private val maxQualityUpgradeWaitMs: Long = DEFAULT_MAX_QUALITY_UPGRADE_WAIT_MS,
    private val preparationDeadlineMs: Long = DEFAULT_PREPARATION_DEADLINE_MS,
    private val baselineHeightPx: Int = DEFAULT_BASELINE_HEIGHT_PX,
    private val minSuccessRate: Double = DEFAULT_MIN_SUCCESS_RATE,
    private val maxRebufferRatePerMinute: Double = DEFAULT_MAX_REBUFFER_RATE_PER_MINUTE,
) {
    init {
        require(minSamples > 0) { "minSamples must be positive" }
        require(maxQualityUpgradeWaitMs >= 0L) { "quality wait budget must not be negative" }
        require(preparationDeadlineMs > 0L) { "preparation deadline must be positive" }
        require(baselineHeightPx > 0) { "baseline height must be positive" }
        require(minSuccessRate in 0.0..1.0) { "minSuccessRate out of range" }
        require(maxRebufferRatePerMinute >= 0.0) { "rebuffer threshold must not be negative" }
    }

    /** 只做硬门禁；排序另行调用 [rankCandidates]。 */
    fun filterCandidates(candidates: List<VodAutoSourceCandidate>): VodAutoCandidatePool {
        val eligible = mutableListOf<VodAutoSourceCandidate>()
        val rejected = mutableListOf<VodAutoRejectedCandidate>()
        candidates.forEach { candidate ->
            val reason = rejectionReason(candidate)
            if (reason == null) {
                eligible += candidate
            } else {
                rejected += VodAutoRejectedCandidate(candidate, reason)
            }
        }
        return VodAutoCandidatePool(eligible = eligible, rejected = rejected)
    }

    /** 硬门禁之后的严格字典序排序；只返回eligible。 */
    fun rankCandidates(candidates: List<VodAutoSourceCandidate>): List<VodAutoSourceCandidate> =
        rankProfiles(filterCandidates(candidates).eligible).map { it.candidate }

    /**
     * 初始准备计划：默认只取排序前 2 路；仅显式要求且当前没有就绪候选时才扩到第 3 路。
     */
    fun planInitialCandidates(
        candidates: List<VodAutoSourceCandidate>,
        maxInitial: Int = DEFAULT_MAX_INITIAL,
        maxExpanded: Int = DEFAULT_MAX_EXPANDED,
        expandIfNeeded: Boolean = false,
        nowMs: Long = clockMs(),
    ): List<VodAutoSourceCandidate> {
        require(maxInitial > 0 && maxInitial <= maxExpanded) { "invalid initial/expanded limits" }
        val ranked = rankProfiles(filterCandidates(candidates).eligible)
        val initial = ranked.take(maxInitial)
        if (!expandIfNeeded) return initial.map { it.candidate }
        val hasReady = initial.any { it.candidate.readyAtMs?.let { readyAt -> readyAt <= nowMs } == true }
        return if (!hasReady && ranked.size > initial.size) {
            ranked.take(maxExpanded).map { it.candidate }
        } else {
            initial.map { it.candidate }
        }
    }

    /**
     * Fast Start, Bounded Quality Upgrade 决策。调用方传入 `startedAtMs`（用户触发准备）
     * 与可注入的当前时间；不等待时立即返回，不修改任何网络或播放器状态。
     */
    fun decide(
        candidates: List<VodAutoSourceCandidate>,
        startedAtMs: Long,
        nowMs: Long = clockMs(),
    ): VodAutoSourceDecision {
        val pool = filterCandidates(candidates)
        val profileByCandidate = pool.eligible.associateWith { profile(it) }
        val ranked = pool.eligible
            .map { profileByCandidate.getValue(it) }
            .sortedWith(profileComparator)
        val globalDeadline = startedAtMs + preparationDeadlineMs

        if (ranked.isEmpty()) {
            val noExact = candidates.none { it.matchStatus == VodMatchStatus.EXACT_MATCH }
            return VodAutoSourceDecision(
                status = VodAutoDecisionStatus.FAILED,
                reason = if (noExact) {
                    VodAutoDecisionReason.NO_EXACT_MATCH_CANDIDATES
                } else {
                    VodAutoDecisionReason.ALL_CANDIDATES_FAILED
                },
                deadlineAtMs = globalDeadline,
                rejected = pool.rejected,
            )
        }

        val ready = ranked.filter { it.isReadyAt(nowMs) }
        if (ready.isEmpty()) {
            return if (nowMs >= globalDeadline) {
                VodAutoSourceDecision(
                    status = VodAutoDecisionStatus.FAILED,
                    reason = VodAutoDecisionReason.GLOBAL_DEADLINE_EXPIRED,
                    waitedMs = 0L,
                    deadlineAtMs = globalDeadline,
                    rejected = pool.rejected,
                )
            } else {
                VodAutoSourceDecision(
                    status = VodAutoDecisionStatus.WAIT,
                    reason = VodAutoDecisionReason.AWAITING_READY_CANDIDATE,
                    deadlineAtMs = globalDeadline,
                    rejected = pool.rejected,
                )
            }
        }

        val bestReady = ready.first()
        val firstReadyAtMs = ready.minOf { it.candidate.readyAtMs ?: Long.MAX_VALUE }

        if (!isReliable(bestReady)) {
            val firstReady = earliestReady(ready)
            return VodAutoSourceDecision(
                status = VodAutoDecisionStatus.PLAY,
                selected = firstReady.candidate,
                reason = VodAutoDecisionReason.COLD_START_FAST_START,
                waitedMs = 0L,
                deadlineAtMs = globalDeadline,
                rejected = pool.rejected,
            )
        }

        if (isBaselineSatisfied(bestReady)) {
            val bestReadyAt = bestReady.candidate.readyAtMs
            val completedUpgrade = bestReadyAt != null && bestReadyAt > firstReadyAtMs
            return VodAutoSourceDecision(
                status = VodAutoDecisionStatus.PLAY,
                selected = bestReady.candidate,
                reason = if (completedUpgrade) {
                    VodAutoDecisionReason.UPGRADE_COMPLETED
                } else {
                    VodAutoDecisionReason.BASELINE_SATISFIED_IMMEDIATE
                },
                waitedMs = if (completedUpgrade) (nowMs - firstReadyAtMs).coerceAtLeast(0L) else 0L,
                deadlineAtMs = globalDeadline,
                rejected = pool.rejected,
            )
        }

        val qualifiedInFlight = ranked
            .filter { !it.isReadyAt(nowMs) && isHighConfidenceUpgradeOver(it, bestReady) }
            .sortedWith(profileComparator)
        if (qualifiedInFlight.isEmpty()) {
            return VodAutoSourceDecision(
                status = VodAutoDecisionStatus.PLAY,
                selected = bestReady.candidate,
                reason = VodAutoDecisionReason.LOW_VALUE_UPGRADE_IMMEDIATE,
                waitedMs = 0L,
                deadlineAtMs = globalDeadline,
                rejected = pool.rejected,
            )
        }

        val upgradeDeadline = firstReadyAtMs + maxQualityUpgradeWaitMs
        val effectiveDeadline = minOf(upgradeDeadline, globalDeadline)
        if (nowMs >= effectiveDeadline) {
            val globalExpired = globalDeadline < upgradeDeadline && nowMs >= globalDeadline
            return VodAutoSourceDecision(
                status = VodAutoDecisionStatus.PLAY,
                selected = bestReady.candidate,
                reason = if (globalExpired) {
                    VodAutoDecisionReason.GLOBAL_DEADLINE_EXPIRED
                } else {
                    VodAutoDecisionReason.UPGRADE_WINDOW_EXPIRED
                },
                waitedMs = (nowMs - firstReadyAtMs).coerceAtLeast(0L),
                deadlineAtMs = effectiveDeadline,
                rejected = pool.rejected,
            )
        }

        return VodAutoSourceDecision(
            status = VodAutoDecisionStatus.WAIT,
            reason = VodAutoDecisionReason.UPGRADE_WAITING,
            waitedMs = (nowMs - firstReadyAtMs).coerceAtLeast(0L),
            deadlineAtMs = effectiveDeadline,
            rejected = pool.rejected,
        )
    }

    /** 稳定播放期只有确认故障才允许切换；画质更高本身不是切换理由。 */
    fun stablePlaybackSwitchDecision(trigger: VodPlaybackSwitchTrigger): VodStablePlaybackSwitchDecision =
        if (trigger == VodPlaybackSwitchTrigger.QUALITY_ONLY) {
            VodStablePlaybackSwitchDecision.KEEP_CURRENT
        } else {
            VodStablePlaybackSwitchDecision.ALLOW_FAILOVER
        }

    private data class Profile(
        val candidate: VodAutoSourceCandidate,
        val stats: VodSourceQualityStats?,
    ) {
        val successRate: Double
            get() = stats?.successRate ?: 0.0
        val rebufferRate: Double
            get() = stats?.rebufferRatePerMinute ?: 0.0
        val height: Int
            get() = stats?.videoHeight ?: 0
        val width: Int
            get() = stats?.videoWidth ?: 0
        val bitrate: Int
            get() = stats?.bitrateBps ?: 0
        val ttff: Long
            get() = stats?.ttffMs ?: Long.MAX_VALUE
        val labelScore: Int
            get() = candidate.webLabels.count { tag ->
                val normalized = tag.trim().lowercase()
                normalized.contains("4k") ||
                    normalized.contains("8k") ||
                    normalized.contains("蓝光") ||
                    normalized.contains("bluray") ||
                    normalized.contains("秒播")
            }

        fun isReadyAt(nowMs: Long): Boolean =
            candidate.readyAtMs?.let { it <= nowMs } == true
    }

    private fun isReliable(profile: Profile): Boolean =
        profile.stats != null && profile.stats.sampleCount >= minSamples

    private fun isBaselineSatisfied(profile: Profile): Boolean =
        isReliable(profile) &&
            profile.height >= baselineHeightPx &&
            profile.successRate >= minSuccessRate &&
            profile.rebufferRate <= maxRebufferRatePerMinute

    private fun isHighConfidenceUpgradeOver(candidate: Profile, current: Profile): Boolean =
        isReliable(candidate) &&
            candidate.height >= baselineHeightPx &&
            candidate.height > current.height &&
            candidate.successRate + RELIABILITY_TIE_TOLERANCE >= current.successRate &&
            candidate.rebufferRate <= current.rebufferRate + REBUFFER_TIE_TOLERANCE

    private fun profile(candidate: VodAutoSourceCandidate): Profile =
        Profile(candidate, qualityStore.get(candidate.qualityKey))

    private fun rankProfiles(eligible: List<VodAutoSourceCandidate>): List<Profile> =
        eligible.map { profile(it) }.sortedWith(profileComparator)

    private fun earliestReady(ready: List<Profile>): Profile =
        ready.sortedWith(
            compareBy<Profile> { it.candidate.readyAtMs ?: Long.MAX_VALUE }
                .then(profileComparator),
        ).first()

    private val profileComparator: Comparator<Profile> = Comparator { a, b ->
        compareProfiles(a, b)
    }

    private fun compareProfiles(a: Profile, b: Profile): Int {
        // 1. 硬门禁已在 filterCandidates 完成；这里从近期可靠性开始严格字典序。
        val aReliable = isReliable(a)
        val bReliable = isReliable(b)
        val successDelta = a.successRate - b.successRate
        val rebufferDelta = a.rebufferRate - b.rebufferRate
        val heightDelta = a.height - b.height
        val widthDelta = a.width - b.width
        val maxBitrate = max(a.bitrate, b.bitrate)
        val bitrateDelta = a.bitrate - b.bitrate
        val bitrateClose = maxBitrate == 0 ||
            abs(bitrateDelta) <= (maxBitrate * BITRATE_TIE_RATIO).toInt()
        val ttffClose = when {
            a.ttff == Long.MAX_VALUE && b.ttff == Long.MAX_VALUE -> true
            a.ttff == Long.MAX_VALUE || b.ttff == Long.MAX_VALUE -> false
            else -> abs(a.ttff - b.ttff) <= TTFF_TIE_MS
        }
        val allClose = aReliable == bReliable &&
            abs(successDelta) <= RELIABILITY_TIE_TOLERANCE &&
            abs(rebufferDelta) <= REBUFFER_TIE_TOLERANCE &&
            abs(heightDelta) <= QUALITY_HEIGHT_TIE_PX &&
            abs(widthDelta) <= QUALITY_WIDTH_TIE_PX &&
            bitrateClose &&
            ttffClose
        if (allClose) {
            if (a.labelScore != b.labelScore) return if (a.labelScore > b.labelScore) -1 else 1
            return compareValuesBy(
                a.candidate,
                b.candidate,
                { it.siteKey },
                { it.providerId },
                { it.sourceId },
            )
        }

        if (aReliable != bReliable) return if (aReliable) -1 else 1
        if (successDelta != 0.0) return if (successDelta > 0.0) -1 else 1
        if (rebufferDelta != 0.0) return if (rebufferDelta < 0.0) -1 else 1
        if (heightDelta != 0) return if (heightDelta > 0) -1 else 1
        if (widthDelta != 0) return if (widthDelta > 0) -1 else 1
        if (bitrateDelta != 0) return if (bitrateDelta > 0) -1 else 1
        if (a.ttff != b.ttff) return if (a.ttff < b.ttff) -1 else 1
        return compareValuesBy(
            a.candidate,
            b.candidate,
            { it.siteKey },
            { it.providerId },
            { it.sourceId },
        )
    }

    private fun rejectionReason(candidate: VodAutoSourceCandidate): VodAutoRejectionReason? = when {
        candidate.matchStatus != VodMatchStatus.EXACT_MATCH -> VodAutoRejectionReason.NOT_EXACT_MATCH
        !VodUrlSafetyPolicy.isAllowed(candidate.mediaUrl) -> VodAutoRejectionReason.UNSAFE_URL
        candidate.circuitOpen -> VodAutoRejectionReason.CIRCUIT_OPEN
        candidate.availability == VodSourceAvailability.UNAVAILABLE -> VodAutoRejectionReason.UNAVAILABLE
        candidate.availability == VodSourceAvailability.UNVERIFIED -> VodAutoRejectionReason.UNVERIFIED
        candidate.error is VodSiteError.GeoOrRoleBlocked -> VodAutoRejectionReason.GEO_OR_ROLE_BLOCKED
        else -> null
    }

    companion object {
        const val DEFAULT_MAX_QUALITY_UPGRADE_WAIT_MS: Long = 500L
        const val DEFAULT_PREPARATION_DEADLINE_MS: Long = 5_000L
        const val DEFAULT_BASELINE_HEIGHT_PX: Int = 1080
        const val DEFAULT_MIN_SUCCESS_RATE: Double = 0.85
        const val DEFAULT_MAX_REBUFFER_RATE_PER_MINUTE: Double = 2.0
        const val DEFAULT_MAX_INITIAL: Int = 2
        const val DEFAULT_MAX_EXPANDED: Int = 3

        private const val RELIABILITY_TIE_TOLERANCE: Double = 0.05
        private const val REBUFFER_TIE_TOLERANCE: Double = 0.25
        private const val QUALITY_HEIGHT_TIE_PX: Int = 120
        private const val QUALITY_WIDTH_TIE_PX: Int = 160
        private const val BITRATE_TIE_RATIO: Double = 0.15
        private const val TTFF_TIE_MS: Long = 100L
    }
}
