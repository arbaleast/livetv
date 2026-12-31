package com.livetv.android.domain.vod

import com.livetv.android.domain.stream.StreamResolveError

/**
 * VOD 播放模式与只读状态快照（纯 Kotlin，零 Android / Media3 依赖）。
 *
 * 新架构播放调度收口为纯自动模式；`currentSourceDisplayName` 仅透出经脱敏的可读展示名，
 * 严禁包含裸 `siteKey`、`providerId`、`sourceId`、原始 URL 或鉴权参数。
 */
enum class VodPlaybackMode {
    AUTO,
}

data class VodPlaybackStatus(
    val mode: VodPlaybackMode = VodPlaybackMode.AUTO,
    val qualityLabel: String? = null,
    val currentSourceDisplayName: String? = null,
    val notice: String? = null,
)

/** 跨集自动连播的按集选源结果（纯 Kotlin）。 */
data class VodNextEpisodeResolution(
    val targetEpisode: VodEpisodeKey,
    val selected: VodPlayCandidate?,
    val orderedCandidates: List<VodPlayCandidate>,
    val switchedProvider: Boolean,
)

/**
 * 控制器与播放器之间的窄接缝。生产实现由 `PlayerManager` 适配；单测用合成假实现，
 * 不依赖 Android、Media3 或真实网络。
 */
interface VodPlaybackSurface {
    fun currentPositionMs(): Long

    fun currentDurationMs(): Long?

    /** 切换前取消旧世代准备与旧世代回调。 */
    fun cancelPendingPreparations()

    /** 同源单次重取：返回新的 generation；非法返回负数。 */
    fun refetchCurrentSource(): Long

    /** 按连续性策略决定播放新源：RESUME 传位置，RESTART 传 0。 */
    fun applyContinuity(
        action: VodTimelineContinuityAction,
        target: VodAutoSourceCandidate,
        startPositionMs: Long,
    )

    /** 证据不足或非精确匹配：阻断自动切换，交 UI 确认。 */
    fun requireUserConfirm(reason: String)

    /** 透传原始故障归一结果的重载；实现方应优先实现本重载。 */
    fun requireUserConfirm(reason: String, failure: VodFatalFailure) = requireUserConfirm(reason)

    /** 无任何可用动作时向 UI 报错。 */
    fun reportFatal(reason: String)

    /** 透传原始故障归一结果的重载；实现方应优先实现本重载。 */
    fun reportFatal(reason: String, failure: VodFatalFailure) = reportFatal(reason)

    /** 5xx 退避重试已排期；仅通知脱敏诊断，不参与重试裁决。 */
    fun onRetryScheduled(delayMs: Long, attempt: Int) {}
}

/** 透传给 UI 的结构化致命故障，保留真实原因而非吞成「无可用 EXACT_MATCH 备选源」。 */
data class VodFatalFailure(
    val reason: String,
    val error: StreamResolveError = StreamResolveError.UNSUPPORTED_SOURCE,
    val causeClass: String? = null,
    val noAlternative: Boolean = false,
) {
    val terminalReason: String = if (noAlternative) "terminal_failure" else "playback_fatal"
}

/** 一次播放错误的上下文；所有字段都是脱敏值或时长，不含 URL/凭据。 */
data class VodPlaybackErrorContext(
    val error: VodSiteError,
    val trigger: VodPlaybackSwitchTrigger,
    val isSignedUrl: Boolean = false,
    val alreadyRefetched: Boolean = false,
    val positionMs: Long = 0L,
    val newDurationMs: Long? = null,
    /** 跨源续播的同作品/季/集与版本证据是否已验证。 */
    val timelineEvidenceVerified: Boolean = false,
    val nowMs: Long = 0L,
    /** 调用方携带的世代号，必传；与控制器当前活跃世代不匹配时静默丢弃。 */
    val generation: Long,
    /** 用户主动取消产生的错误绝不写入短期负缓存。 */
    val userCancelled: Boolean = false,
)

/** 控制器对外给出的、可断言的故障处理结果。 */
sealed interface VodFailoverDecision {
    data object KeepCurrent : VodFailoverDecision

    data class StaleGenerationIgnored(
        val callbackGeneration: Long,
        val activeGeneration: Long,
    ) : VodFailoverDecision

    data class RefetchedSameSource(val generation: Long) : VodFailoverDecision

    data class RetryWithBackoff(
        val delayMs: Long,
        val attempt: Int,
    ) : VodFailoverDecision

    data class Switched(
        val targetProviderId: String,
        val action: VodTimelineContinuityAction,
        val startPositionMs: Long,
        val targetSiteKey: String = "",
        val generation: Long = 0L,
    ) : VodFailoverDecision

    data class AwaitingUserConfirm(val reason: String) : VodFailoverDecision

    data class Failed(val reason: String) : VodFailoverDecision
}

/**
 * 跨域 VOD 播放故障转移编排器（纯自动调度）。
 *
 * 顺序固定：
 * 1. 明确无权限/地区限制（非签名 401/403 或 `GeoOrRoleBlocked`）立即停止，不重试、不跨站规避；
 * 2. 签名源 401/403/410 先在 `reResolveBudget=1` 内同源重取一次，耗尽后写入短期负缓存再切换；
 * 3. 429 记录提供者级冷却（不写永久负缓存），顺延尝试其他独立提供者，全部冷却时进入终态；
 * 4. 5xx 服务端错误执行有限退避后触发跨源切换；
 * 5. 运行期故障（首帧失败 / 持续缓冲 / 播中失效）统一走两级回退链：
 *    同源换线 → 跨源换命中（按 `sitePriority` 顺序并结合历史质量）；
 * 6. `skipCurrentCandidate()`（「换一条」）仅记入当前会话临时跳过集，绝不写入全局负缓存。
 */
class VodPlaybackFailoverController(
    private val selector: VodAutoSourceSelector,
    private val qualityStore: VodSourceQualityStore,
    private val surface: VodPlaybackSurface,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val negativeCache: VodLineNegativeCache = VodLineNegativeCache(clockMs = clockMs),
    private val sitePriority: List<String> = DEFAULT_SITE_PRIORITY,
    private val rateLimitCooldownMs: Long = DEFAULT_RATE_LIMIT_COOLDOWN_MS,
    private val maxServerErrorRetries: Int = DEFAULT_SERVER_ERROR_RETRIES,
    private val serverErrorBackoffMs: Long = DEFAULT_SERVER_ERROR_BACKOFF_MS,
) {
    private var notice: String? = null
    private var qualityLabel: String? = null
    private var currentSourceDisplayName: String? = null
    private var statusListener: ((VodPlaybackStatus) -> Unit)? = null

    private var active: VodAutoSourceCandidate? = null
    private var activeDurationMs: Long? = null
    private var pool: List<VodAutoSourceCandidate> = emptyList()
    private var reResolveBudget: Int = DEFAULT_RE_RESOLVE_BUDGET
    private var alreadyRefetched: Boolean = false
    private var serverErrorRetryBudget: Int = maxServerErrorRetries.coerceAtLeast(0)
    private var serverErrorRetryAttempt: Int = 0
    private var activeGeneration: Long = 0L
    private val attemptedKeys = HashSet<VodLineNegativeKey>()
    private val sessionSkippedKeys = HashSet<VodLineNegativeKey>()
    private val providerCooldownUntilMs = HashMap<String, Long>()

    private var observation = Observation()

    /** 当前活跃世代号；用于异步回调核对，避免旧世代迟到回调污染状态。 */
    @Synchronized
    fun currentGeneration(): Long = activeGeneration

    /** 当前是否已有活跃候选；供协调器区分首次建池与后续增量补充。 */
    @Synchronized
    fun hasActivePlayback(): Boolean = active != null

    /**
     * 播放已稳定恢复（首帧或正常 PLAYING）：重置单次尝试的重取预算。
     *
     * 不清空 activeGeneration，避免恢复前的旧异步回调重新匹配；只允许长播恢复后
     * 再次遇到签名过期时重新获得一次重取机会。
     */
    @Synchronized
    fun onPlaybackRecovered() {
        if (active == null) return
        reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
        alreadyRefetched = false
    }

    /**
     * 新剧集/新会话开始前的状态清空：不推进世代，避免把旧剧集的 active 误用到新会话。
     * 新候选到达后由 beginPlayback 再推进世代。
     */
    @Synchronized
    fun resetForNewEpisode() {
        active = null
        activeDurationMs = null
        pool = emptyList()
        reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
        alreadyRefetched = false
        serverErrorRetryBudget = maxServerErrorRetries.coerceAtLeast(0)
        serverErrorRetryAttempt = 0
        attemptedKeys.clear()
        sessionSkippedKeys.clear()
        notice = null
        observation = Observation()
    }

    /** 指定站点提供者是否正处于 429 提供者级冷却期。 */
    @Synchronized
    fun isProviderInCooldown(siteKey: String, nowMs: Long = clockMs()): Boolean {
        val key = siteKey.trim()
        if (key.isEmpty()) return false
        val until = providerCooldownUntilMs[key] ?: return false
        if (nowMs >= until) {
            providerCooldownUntilMs.remove(key)
            return false
        }
        return true
    }

    /** 开始一次新播放；推进世代并重置同源重取预算、5xx 退避、本集已尝试与临时跳过集。 */
    @Synchronized
    fun beginPlayback(
        candidate: VodAutoSourceCandidate,
        candidates: List<VodAutoSourceCandidate>,
        activeDurationMs: Long? = null,
    ) {
        activeGeneration += 1
        active = candidate
        pool = candidates.toList()
        this.activeDurationMs = activeDurationMs
        reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
        alreadyRefetched = false
        serverErrorRetryBudget = maxServerErrorRetries.coerceAtLeast(0)
        serverErrorRetryAttempt = 0
        attemptedKeys.clear()
        sessionSkippedKeys.clear()
        attemptedKeys.add(candidate.negativeKey())
        observation = Observation()
        refreshStatusMetadata()
        emitStatus()
    }

    /**
     * 后台增量追加备用候选：按线路稳定标识去重合并进候选池。
     *
     * 绝不推进世代、不覆盖当前活跃候选、不重置 `attemptedKeys` / `sessionSkippedKeys` /
     * 负缓存等已失败源记录，也不触发任何状态回调；供多站并发首候选即播后的慢源补充使用。
     */
    @Synchronized
    fun appendCandidates(candidates: List<VodAutoSourceCandidate>): List<VodAutoSourceCandidate> {
        if (candidates.isEmpty()) return emptyList()
        val existing = pool.mapTo(HashSet()) { it.negativeKey() }
        val added = ArrayList<VodAutoSourceCandidate>()
        for (candidate in candidates) {
            val key = candidate.negativeKey()
            if (existing.add(key)) added += candidate
        }
        if (added.isNotEmpty()) pool = pool + added
        return added
    }

    /**
     * 用户主动触发「换一条」：
     * - 将当前候选记入当前会话临时跳过集（[sessionSkippedKeys]），**严禁**写入全局负缓存；
     * - 按 `sitePriority`（默认 `ikanbot → ncat22 → xingfan → xifang → jisuzhuiju`）顺延切换；
     * - 全部候选用尽时返回 [VodFailoverDecision.Failed]（`暂无其他可用线路`）。
     */
    @Synchronized
    fun skipCurrentCandidate(
        positionMs: Long = surface.currentPositionMs(),
        newDurationMs: Long? = activeDurationMs,
        timelineEvidenceVerified: Boolean = true,
        nowMs: Long = clockMs(),
    ): VodFailoverDecision {
        val current = active ?: return fatal(NO_OTHER_AVAILABLE_LINE_REASON)
        sessionSkippedKeys.add(current.negativeKey())

        val target = nextExactMatchCandidate(current, nowMs)
            ?: return fatal(NO_OTHER_AVAILABLE_LINE_REASON)

        val continuity = VodTimelineContinuityPolicy.decide(
            VodTimelineContinuityInput(
                identityExactMatch = target.matchStatus == VodMatchStatus.EXACT_MATCH,
                sameSourceRefetch = false,
                oldDurationMs = activeDurationMs,
                newDurationMs = newDurationMs,
                positionMs = positionMs,
                durationToleranceMs = VodTimelineContinuityPolicy.DEFAULT_DURATION_TOLERANCE_MS,
                timelineEvidenceVerified = timelineEvidenceVerified,
            ),
        )
        val effectiveAction = when (continuity) {
            VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE ->
                VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE
            VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE,
            VodTimelineContinuityAction.REQUIRE_USER_CONFIRM,
            -> VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE
        }
        val startPos = if (effectiveAction == VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE) {
            positionMs.coerceAtLeast(0L)
        } else {
            0L
        }
        return switchToCandidate(
            target = target,
            action = effectiveAction,
            startPositionMs = startPos,
            newDurationMs = newDurationMs,
            noticeText = "已切换至其他可用线路",
        )
    }

    /** 运行期故障入口：解析成功但首帧失败。 */
    @Synchronized
    fun onFirstFrameFailed(
        generation: Long = activeGeneration,
        nowMs: Long = clockMs(),
        newDurationMs: Long? = activeDurationMs,
        timelineEvidenceVerified: Boolean = true,
    ): VodFailoverDecision = onPlaybackError(
        VodPlaybackErrorContext(
            error = VodSiteError.Timeout(VodRequestStage.MEDIA),
            trigger = VodPlaybackSwitchTrigger.FIRST_FRAME_FAILED,
            positionMs = 0L,
            newDurationMs = newDurationMs,
            timelineEvidenceVerified = timelineEvidenceVerified,
            nowMs = nowMs,
            generation = generation,
        ),
    )

    /** 运行期故障入口：首帧成功但持续缓冲超时。 */
    @Synchronized
    fun onSustainedRebuffering(
        positionMs: Long = surface.currentPositionMs(),
        generation: Long = activeGeneration,
        nowMs: Long = clockMs(),
        newDurationMs: Long? = activeDurationMs,
        timelineEvidenceVerified: Boolean = true,
    ): VodFailoverDecision = onPlaybackError(
        VodPlaybackErrorContext(
            error = VodSiteError.Timeout(VodRequestStage.MEDIA),
            trigger = VodPlaybackSwitchTrigger.SUSTAINED_REBUFFERING,
            positionMs = positionMs,
            newDurationMs = newDurationMs,
            timelineEvidenceVerified = timelineEvidenceVerified,
            nowMs = nowMs,
            generation = generation,
        ),
    )

    /** 运行期故障入口：播放中途来源失效。 */
    @Synchronized
    fun onMidPlaybackSourceLost(
        error: VodSiteError = VodSiteError.HttpStatus(410, VodRequestStage.MEDIA),
        isSignedUrl: Boolean = false,
        positionMs: Long = surface.currentPositionMs(),
        generation: Long = activeGeneration,
        nowMs: Long = clockMs(),
        newDurationMs: Long? = activeDurationMs,
        timelineEvidenceVerified: Boolean = true,
    ): VodFailoverDecision = onPlaybackError(
        VodPlaybackErrorContext(
            error = error,
            trigger = VodPlaybackSwitchTrigger.MID_PLAYBACK_SOURCE_LOST,
            isSignedUrl = isSignedUrl,
            positionMs = positionMs,
            newDurationMs = newDurationMs,
            timelineEvidenceVerified = timelineEvidenceVerified,
            nowMs = nowMs,
            generation = generation,
        ),
    )

    /**
     * 处理一次播放错误。[VodPlaybackErrorContext.nowMs] 为 0 时使用注入的时钟。
     */
    @Synchronized
    fun onPlaybackError(
        context: VodPlaybackErrorContext,
        trace: VodTraceContext? = null,
    ): VodFailoverDecision {
        if (context.generation != activeGeneration) {
            return VodFailoverDecision.StaleGenerationIgnored(
                callbackGeneration = context.generation,
                activeGeneration = activeGeneration,
            )
        }
        val current = active ?: return VodFailoverDecision.Failed("无正在播放的线路")
        val nowMs = if (context.nowMs > 0L) context.nowMs else clockMs()
        val cause = failureFrom(context.error)

        // 稳定播放期不因"纸面更高画质"切换。
        if (selector.stablePlaybackSwitchDecision(context.trigger) ==
            VodStablePlaybackSwitchDecision.KEEP_CURRENT
        ) {
            return VodFailoverDecision.KeepCurrent
        }

        // 1. 明确无权限 / 地区限制（非签名 401/403 或显式 GeoOrRoleBlocked）：
        //    立即停止当前提供者，不重试、不试图通过跨站切换规避。
        if (isExplicitPermissionOrGeoBlock(context)) {
            val currentKey = current.negativeKey()
            attemptedKeys.add(currentKey)
            val cached = negativeCache.recordFailure(
                currentKey,
                VodSiteError.GeoOrRoleBlocked,
                userCancelled = context.userCancelled,
            )
            recordStageE(current, cached, context.userCancelled, trace = trace)
            surface.cancelPendingPreparations()
            return fatal(GEO_OR_PERMISSION_BLOCKED_REASON, cause)
        }

        // 2. 签名源 401/403/410 的同源单次重取，严格先于任何换线或跨源切换。
        val classified = classify(context.error, context)
        if (classified is VodSiteError.SignedUrlExpired && reResolveBudget > 0 && !alreadyRefetched) {
            reResolveBudget -= 1
            alreadyRefetched = true
            VodTraceRecorder.record(
                stage = VodTraceStage.E,
                sessionId = trace?.sessionId,
                generation = trace?.generation,
                siteKey = current.siteKey,
                droppedReason = "signed_url_refetch",
            )
            surface.cancelPendingPreparations()
            val generation = surface.refetchCurrentSource()
            if (generation < 0L) {
                return fatal("同源重取不可用", cause)
            }
            activeGeneration += 1
            emitNotice("签名地址已过期，正在重新解析当前线路")
            return VodFailoverDecision.RefetchedSameSource(generation)
        }

        // 3. 429 限流：记录提供者级冷却（绝不写入永久负缓存），顺延其他独立提供者；
        //    仅当所有独立提供者均不可用或处于冷却期时进入终态。
        if (classified is VodSiteError.HttpStatus && classified.code == 429) {
            providerCooldownUntilMs[current.siteKey] = nowMs + rateLimitCooldownMs.coerceAtLeast(1L)
            VodTraceRecorder.record(
                stage = VodTraceStage.E,
                sessionId = trace?.sessionId,
                generation = trace?.generation,
                siteKey = current.siteKey,
                errorClass = "http_rate_limited",
                droppedReason = "rate_limited_cooldown",
            )
            val target = nextExactMatchCandidate(current, nowMs)
                ?: return fatal(ALL_PROVIDERS_RATE_LIMITED_REASON, cause.copy(noAlternative = true))
            return applyContinuityDecision(target, context)
        }

        // 4. 5xx 服务端错误：先执行有限退避，退避预算耗尽后再跨源切换。
        if (classified is VodSiteError.HttpStatus && classified.code in 500..599 && !context.userCancelled) {
            if (serverErrorRetryBudget > 0) {
                serverErrorRetryBudget -= 1
                serverErrorRetryAttempt += 1
                val delayMs = serverErrorBackoffMs * serverErrorRetryAttempt
                VodTraceRecorder.record(
                    stage = VodTraceStage.E,
                    sessionId = trace?.sessionId,
                    generation = trace?.generation,
                    siteKey = current.siteKey,
                    errorClass = "http_server",
                    droppedReason = "retry_backoff",
                    attempt = serverErrorRetryAttempt,
                    durationMs = delayMs.coerceAtLeast(0L),
                )
                emitNotice("当前线路服务暂时异常，正在重试")
                surface.onRetryScheduled(
                    delayMs = delayMs,
                    attempt = serverErrorRetryAttempt,
                )
                return VodFailoverDecision.RetryWithBackoff(
                    delayMs = delayMs,
                    attempt = serverErrorRetryAttempt,
                )
            }
        }

        // 5. 当前线路确定性失效时记入短期负缓存；无网/DNS/瞬时超时/用户取消由负缓存自动忽略。
        val currentKey = current.negativeKey()
        attemptedKeys.add(currentKey)
        val cached = negativeCache.recordFailure(currentKey, classified, userCancelled = context.userCancelled)
        recordStageE(current, cached, context.userCancelled, classified, trace)

        // 6. 两级回退链：同源换线 → 跨源换命中（按 sitePriority 顺序）。
        val target = nextExactMatchCandidate(current, nowMs)
            ?: return blocked(cause.reason, cause.copy(noAlternative = true))

        return applyContinuityDecision(target, context)
    }

    /**
     * 跨集自动连播的按集选源入口：
     * 第 N 集播完进入第 N+1 集时，若当前提供者缺失第 N+1 集，自动从拥有第 N+1 集的可用提供者无缝选源。
     */
    @Synchronized
    fun selectNextEpisodeCandidates(
        currentEpisode: VodEpisodeKey,
        playableIndex: VodEpisodePlayableIndex,
        preferredSiteKey: String? = active?.siteKey,
        nowMs: Long = clockMs(),
    ): VodNextEpisodeResolution = selectEpisodeCandidates(
        targetEpisode = VodEpisodeKey(
            seasonNumber = currentEpisode.seasonNumber,
            episodeNumber = currentEpisode.episodeNumber + 1,
        ),
        playableIndex = playableIndex,
        preferredSiteKey = preferredSiteKey,
        nowMs = nowMs,
    )

    /** 按目标 `(seasonNumber, episodeNumber)` 从按集可播索引中筛选并排序可用候选。 */
    @Synchronized
    fun selectEpisodeCandidates(
        targetEpisode: VodEpisodeKey,
        playableIndex: VodEpisodePlayableIndex,
        preferredSiteKey: String? = active?.siteKey,
        nowMs: Long = clockMs(),
    ): VodNextEpisodeResolution {
        val rawCandidates = playableIndex.candidatesFor(targetEpisode)
        val eligible = rawCandidates.filter { candidate ->
            if (isProviderInCooldown(candidate.siteKey, nowMs)) return@filter false
            val key = VodLineNegativeKey.fromStableIdentity(
                siteKey = candidate.siteKey,
                providerId = candidate.providerId,
                sourceId = sanitizeLogicalIdPart(candidate.sourceId, "src"),
                episodeId = sanitizeLogicalIdPart(candidate.episodeRef.episodeId, DEFAULT_EPISODE_ID),
            )
            !negativeCache.isNegative(key)
        }
        val priorityIndex = sitePriority.withIndex().associate { it.value to it.index }
        val normalizedPreferred = preferredSiteKey?.trim().orEmpty()
        val ordered = eligible.sortedWith(
            compareBy<VodPlayCandidate> {
                if (normalizedPreferred.isNotEmpty() && it.siteKey == normalizedPreferred) 0 else 1
            }
                .thenBy { priorityIndex[it.siteKey] ?: Int.MAX_VALUE }
                .thenByDescending { it.priority },
        )
        val selected = ordered.firstOrNull()
        val switchedProvider = selected != null &&
            normalizedPreferred.isNotEmpty() &&
            selected.siteKey != normalizedPreferred
        return VodNextEpisodeResolution(
            targetEpisode = targetEpisode,
            selected = selected,
            orderedCandidates = ordered,
            switchedProvider = switchedProvider,
        )
    }

    // ---- Media3 真实播放观测（与 Player.Listener / AnalyticsListener 对接） ----

    /** 网络首字节到达；与 [observeTimeToFirstFrame] 分开统计。 */
    @Synchronized
    fun observeTimeToFirstByte(ttfbMs: Long) {
        observation.ttfbMs = ttfbMs.coerceAtLeast(0L)
    }

    /** 点击到首帧；只有真实渲染出画面才调用。 */
    @Synchronized
    fun observeTimeToFirstFrame(ttffMs: Long) {
        observation.ttffMs = ttffMs.coerceAtLeast(0L)
    }

    /** `Player.Listener.onVideoSizeChanged()`：记录实际宽高，不使用清单里的纸面分辨率。 */
    @Synchronized
    fun observeVideoSize(widthPx: Int, heightPx: Int) {
        observation.widthPx = widthPx.coerceAtLeast(0)
        observation.heightPx = heightPx.coerceAtLeast(0)
        if (heightPx > 0) {
            qualityLabel = "${heightPx}p"
            emitStatus()
        }
    }

    /** `AnalyticsListener.onVideoInputFormatChanged()`：记录实际 MIME 与码率。 */
    @Synchronized
    fun observeInputFormat(mimeType: String?, bitrateBps: Int?) {
        observation.mimeType = mimeType
        observation.bitrateBps = bitrateBps?.coerceAtLeast(0)
    }

    /**
     * 真实重缓冲。`#EXT-X-DISCONTINUITY` 边界上的 buffer refill 不是广告重缓冲，
     * 只记不扣分。
     */
    @Synchronized
    fun observeRebuffer(atDiscontinuity: Boolean = false) {
        if (atDiscontinuity) {
            observation.discontinuityCount += 1
        } else {
            observation.rebufferCount += 1
        }
    }

    /** 本会话累计有效播放时长；暂停、后台、用户取消不计入。 */
    @Synchronized
    fun observePlayedDuration(playedMs: Long) {
        observation.playedMs = playedMs.coerceAtLeast(0L)
    }

    /** 结束一次观测并提交到质量库；污染类 outcome 不拉低成功率或重缓冲率。 */
    @Synchronized
    fun commitObservation(
        outcome: VodQualityOutcome,
        trace: VodTraceContext? = null,
    ) {
        val key = active?.qualityKey ?: return
        val observationCopy = observation
        val recorded = runCatching {
            qualityStore.record(
                VodQualityObservation(
                    key = key,
                    outcome = outcome,
                    ttfbMs = observationCopy.ttfbMs,
                    ttffMs = observationCopy.ttffMs,
                    videoWidth = observationCopy.widthPx,
                    videoHeight = observationCopy.heightPx,
                    bitrateBps = observationCopy.bitrateBps,
                    mimeType = observationCopy.mimeType,
                    rebufferCount = observationCopy.rebufferCount,
                    playedMs = observationCopy.playedMs,
                ),
            )
        }
        val accepted = recorded.isSuccess && outcome in setOf(
            VodQualityOutcome.SUCCESS,
            VodQualityOutcome.FAILURE,
            VodQualityOutcome.CONTROL_PLANE,
        )
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = trace?.sessionId,
            generation = trace?.generation,
            siteKey = key.siteKey,
            errorClass = outcome.name.lowercase(),
            droppedReason = if (accepted) "quality_written" else "quality_skip",
        )
        observation = Observation()
        refreshStatusMetadata()
        emitStatus()
    }

    // ---- UI 只读状态 API ----

    @Synchronized
    fun currentStatus(): VodPlaybackStatus = VodPlaybackStatus(
        mode = VodPlaybackMode.AUTO,
        qualityLabel = qualityLabel,
        currentSourceDisplayName = currentSourceDisplayName,
        notice = notice,
    )

    @Synchronized
    fun setStatusListener(listener: ((VodPlaybackStatus) -> Unit)?) {
        statusListener = listener
        listener?.invoke(currentStatus())
    }

    /** 主动清除指定站点的负缓存与冷却（对应 `invalidateSite(siteKey)`）。 */
    @Synchronized
    fun invalidateSite(siteKey: String) {
        negativeCache.invalidateSite(siteKey)
        attemptedKeys.removeAll { it.siteKey == siteKey }
        sessionSkippedKeys.removeAll { it.siteKey == siteKey }
        providerCooldownUntilMs.remove(siteKey.trim())
    }

    /** 用户手动点重试时清除当前线路负缓存与临时跳过标记。 */
    @Synchronized
    fun clearCurrentLineNegativeCache() {
        val current = active ?: return
        val key = current.negativeKey()
        negativeCache.invalidate(key.siteKey, key.lineId)
        attemptedKeys.remove(key)
        sessionSkippedKeys.remove(key)
    }

    /** 手动重试新世代起播前清空本会话尝试过/跳过过的线路标记，保留全局熔断与冷却策略。 */
    @Synchronized
    fun resetSessionAttempts() {
        attemptedKeys.clear()
        sessionSkippedKeys.clear()
        notice = null
    }

    /** UI 消费提示后清空，不改变当前线路。 */
    @Synchronized
    fun clearNotice() {
        if (notice == null) return
        notice = null
        emitStatus()
    }

    private fun recordStageE(
        candidate: VodAutoSourceCandidate,
        cached: Boolean,
        userCancelled: Boolean,
        error: VodSiteError? = null,
        trace: VodTraceContext? = null,
    ) {
        VodTraceRecorder.record(
            stage = VodTraceStage.E,
            sessionId = trace?.sessionId,
            generation = trace?.generation,
            siteKey = candidate.siteKey,
            errorClass = error?.let(::traceErrorClass),
            droppedReason = when {
                userCancelled -> "user_cancelled"
                cached -> "negative_cached"
                else -> "quality_skip"
            },
            durationMs = null,
        )
    }

    private fun traceErrorClass(error: VodSiteError): String = when (error) {
        VodSiteError.NetworkUnavailable -> "network_error"
        is VodSiteError.Timeout -> "timeout"
        VodSiteError.SignedUrlExpired -> "signed_url_expired"
        is VodSiteError.HttpStatus -> "http_${error.code}"
        is VodSiteError.AmbiguousMatch -> "ambiguous_match"
        VodSiteError.NoTrustedMatch -> "no_trusted_match"
        is VodSiteError.ContractMismatch -> "contract_mismatch"
        VodSiteError.GeoOrRoleBlocked -> "geo_blocked"
        is VodSiteError.TlsOrSafetyReject -> "tls_safety_reject"
        VodSiteError.EmptyPlayableSources -> "empty_source"
    }

    private fun applyContinuityDecision(
        target: VodAutoSourceCandidate,
        context: VodPlaybackErrorContext,
    ): VodFailoverDecision {
        val action = VodTimelineContinuityPolicy.decide(
            VodTimelineContinuityInput(
                identityExactMatch = target.matchStatus == VodMatchStatus.EXACT_MATCH,
                sameSourceRefetch = false,
                oldDurationMs = activeDurationMs,
                newDurationMs = context.newDurationMs,
                positionMs = context.positionMs,
                durationToleranceMs = VodTimelineContinuityPolicy.DEFAULT_DURATION_TOLERANCE_MS,
                timelineEvidenceVerified = context.timelineEvidenceVerified,
            ),
        )
        return when (action) {
            VodTimelineContinuityAction.REQUIRE_USER_CONFIRM ->
                blocked("跨源续播证据不足或目标非精确匹配")
            VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE ->
                switchToCandidate(
                    target = target,
                    action = action,
                    startPositionMs = context.positionMs.coerceAtLeast(0L),
                    newDurationMs = context.newDurationMs,
                    noticeText = "已自动切换线路并续播",
                )
            VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE ->
                switchToCandidate(
                    target = target,
                    action = action,
                    startPositionMs = 0L,
                    newDurationMs = context.newDurationMs,
                    noticeText = "已自动切换线路，从头播放",
                )
        }
    }

    private fun switchToCandidate(
        target: VodAutoSourceCandidate,
        action: VodTimelineContinuityAction,
        startPositionMs: Long,
        newDurationMs: Long?,
        noticeText: String,
    ): VodFailoverDecision.Switched {
        surface.cancelPendingPreparations()
        surface.applyContinuity(action, target, startPositionMs)
        activeGeneration += 1
        active = target
        activeDurationMs = newDurationMs
        reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
        alreadyRefetched = false
        serverErrorRetryBudget = maxServerErrorRetries.coerceAtLeast(0)
        serverErrorRetryAttempt = 0
        attemptedKeys.add(target.negativeKey())
        observation = Observation()
        refreshStatusMetadata()
        emitNotice(noticeText)
        return VodFailoverDecision.Switched(
            targetProviderId = target.providerId,
            action = action,
            startPositionMs = startPositionMs,
            targetSiteKey = target.siteKey,
            generation = activeGeneration,
        )
    }

    private fun isExplicitPermissionOrGeoBlock(context: VodPlaybackErrorContext): Boolean {
        if (context.error is VodSiteError.GeoOrRoleBlocked) return true
        if (context.error is VodSiteError.HttpStatus &&
            (context.error.code == 401 || context.error.code == 403) &&
            !context.isSignedUrl
        ) {
            return true
        }
        return false
    }

    private fun classify(error: VodSiteError, context: VodPlaybackErrorContext): VodSiteError {
        if (error is VodSiteError.HttpStatus) {
            return when (error.code) {
                403 -> if (error.stage == VodRequestStage.MEDIA &&
                    context.isSignedUrl &&
                    !context.alreadyRefetched &&
                    !alreadyRefetched
                ) {
                    VodSiteError.SignedUrlExpired
                } else {
                    error
                }
                401, 410 -> if (error.stage == VodRequestStage.MEDIA &&
                    context.isSignedUrl &&
                    !context.alreadyRefetched &&
                    !alreadyRefetched
                ) {
                    VodSiteError.SignedUrlExpired
                } else {
                    error
                }
                else -> error
            }
        }
        return error
    }

    /**
     * 两级候选选择：
     * 1. 同源换线（与当前同 `siteKey` 的其他未失效、未跳过线路）；
     * 2. 跨源换命中（按 [sitePriority] 顺序结合历史质量择优）。
     */
    private fun nextExactMatchCandidate(
        current: VodAutoSourceCandidate,
        nowMs: Long,
    ): VodAutoSourceCandidate? {
        val ranked = selector.rankCandidates(pool).filter { candidate ->
            val key = candidate.negativeKey()
            candidate.matchStatus == VodMatchStatus.EXACT_MATCH &&
                key != current.negativeKey() &&
                key !in attemptedKeys &&
                key !in sessionSkippedKeys &&
                !negativeCache.isNegative(key) &&
                !isProviderInCooldown(candidate.siteKey, nowMs)
        }
        if (ranked.isEmpty()) return null

        // 阶段 1：同源备用线
        ranked.firstOrNull { it.siteKey == current.siteKey }?.let { return it }

        // 阶段 2：跨源换命中（按 sitePriority 顺序）
        val priorityIndex = sitePriority.withIndex().associate { it.value to it.index }
        val crossSource = ranked.filter {
            it.siteKey != current.siteKey
        }
        if (crossSource.isNotEmpty()) {
            return crossSource.minWith(
                compareBy<VodAutoSourceCandidate> { priorityIndex[it.siteKey] ?: Int.MAX_VALUE }
                    .thenBy { ranked.indexOf(it) },
            )
        }

        return null
    }

    private fun VodAutoSourceCandidate.negativeKey(): VodLineNegativeKey =
        VodLineNegativeKey.fromStableIdentity(
            siteKey = siteKey,
            providerId = providerId,
            sourceId = sanitizeLogicalIdPart(sourceId, "src"),
            episodeId = sanitizeLogicalIdPart(episodeId, DEFAULT_EPISODE_ID),
        )

    /**
     * 部分站点适配器（如 ikanbot）的内部 `episodeId` 含去参 URL 路径；在构建负缓存逻辑键前
     * 转为确定性 FNV-1a 逻辑哈希，既避免 URL/query 字符进入负缓存，又防止主线程抛异常。
     */
    private fun sanitizeLogicalIdPart(raw: String, fallback: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return fallback
        if (!trimmed.contains("://") && !trimmed.contains('?') && !trimmed.contains('&')) {
            return trimmed
        }
        var hash = -0x340d631b7bdddcdbL
        for (ch in trimmed) {
            hash = hash xor ch.code.toLong()
            hash *= 0x100000001b3L
        }
        return "id_${java.lang.Long.toUnsignedString(hash, 16)}"
    }

    private fun blocked(reason: String): VodFailoverDecision =
        blocked(reason, VodFatalFailure(reason))

    private fun blocked(reason: String, failure: VodFatalFailure): VodFailoverDecision {
        surface.cancelPendingPreparations()
        surface.requireUserConfirm(reason, failure)
        emitNotice(reason)
        return VodFailoverDecision.AwaitingUserConfirm(reason)
    }

    private fun fatal(reason: String): VodFailoverDecision =
        fatal(reason, VodFatalFailure(reason))

    private fun fatal(reason: String, failure: VodFatalFailure): VodFailoverDecision {
        surface.cancelPendingPreparations()
        surface.reportFatal(reason, failure)
        emitNotice(reason)
        return VodFailoverDecision.Failed(reason)
    }

    private fun failureFrom(error: VodSiteError): VodFatalFailure {
        val resolved = when (error) {
            is VodSiteError.Timeout -> StreamResolveError.NETWORK_ERROR to
                if (error.stage == VodRequestStage.MEDIA) "media_timeout" else "network_timeout"
            VodSiteError.NetworkUnavailable -> StreamResolveError.NETWORK_ERROR to "network_error"
            is VodSiteError.HttpStatus -> when (error.code) {
                403 -> StreamResolveError.HTTP_FORBIDDEN to "http_forbidden"
                404 -> StreamResolveError.HTTP_NOT_FOUND to "http_not_found"
                429 -> StreamResolveError.HTTP_RATE_LIMITED to "http_rate_limited"
                else -> StreamResolveError.UNSUPPORTED_SOURCE to "http_status"
            }
            VodSiteError.GeoOrRoleBlocked -> StreamResolveError.HTTP_FORBIDDEN to "http_forbidden"
            VodSiteError.SignedUrlExpired -> StreamResolveError.AUTH_UNAVAILABLE to "auth_unavailable"
            is VodSiteError.TlsOrSafetyReject -> StreamResolveError.NETWORK_ERROR to "blocked"
            is VodSiteError.ContractMismatch -> StreamResolveError.PARSE_ERROR to "parse_error"
            is VodSiteError.AmbiguousMatch, VodSiteError.NoTrustedMatch ->
                StreamResolveError.PARSE_ERROR to "match_error"
            VodSiteError.EmptyPlayableSources -> StreamResolveError.UNSUPPORTED_SOURCE to "metadata_empty"
        }
        return VodFatalFailure(
            reason = reasonFor(resolved.first),
            error = resolved.first,
            causeClass = resolved.second,
        )
    }

    private fun reasonFor(error: StreamResolveError): String = when (error) {
        StreamResolveError.NETWORK_ERROR -> "网络连接失败或起播超时"
        StreamResolveError.HTTP_FORBIDDEN -> "资源访问受限"
        StreamResolveError.HTTP_NOT_FOUND -> "片源不存在或已下线"
        StreamResolveError.HTTP_RATE_LIMITED -> "线路请求过于频繁"
        StreamResolveError.PARSE_ERROR -> "视频播放失败"
        StreamResolveError.AUTH_UNAVAILABLE -> "播放鉴权不可用"
        StreamResolveError.UNSUPPORTED_SOURCE -> "当前片源无法播放"
        StreamResolveError.NO_PLAYABLE_SOURCE -> "本季/本集暂无可用片源"
    }

    private fun refreshStatusMetadata() {
        val current = active
        val height = current?.qualityKey?.let { qualityStore.get(it)?.videoHeight }
        qualityLabel = if (height != null && height > 0) "${height}p" else QUALITY_LABEL_AUTO
        currentSourceDisplayName = current?.let(::sanitizeDisplayName)
    }

    private fun sanitizeDisplayName(candidate: VodAutoSourceCandidate): String? {
        val raw = candidate.displayName.trim()
        if (raw.isEmpty()) return null
        if (raw.contains("://") || raw.contains('?') || raw.contains('&') || raw.contains('=')) {
            return null
        }
        val forbiddenTokens = listOf(candidate.siteKey, candidate.providerId, candidate.sourceId)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (forbiddenTokens.any { token -> raw.equals(token, ignoreCase = true) || raw.contains(token, ignoreCase = true) }) {
            return null
        }
        return raw
    }

    private fun emitNotice(text: String) {
        notice = text
        emitStatus()
    }

    private fun emitStatus() {
        val snapshot = currentStatus()
        statusListener?.invoke(snapshot)
    }

    private data class Observation(
        var ttfbMs: Long? = null,
        var ttffMs: Long? = null,
        var widthPx: Int? = null,
        var heightPx: Int? = null,
        var bitrateBps: Int? = null,
        var mimeType: String? = null,
        var rebufferCount: Int = 0,
        var discontinuityCount: Int = 0,
        var playedMs: Long = 0L,
    )

    companion object {
        const val DEFAULT_RE_RESOLVE_BUDGET: Int = 1
        const val DEFAULT_SERVER_ERROR_RETRIES: Int = 1
        const val DEFAULT_SERVER_ERROR_BACKOFF_MS: Long = 1_000L
        const val DEFAULT_RATE_LIMIT_COOLDOWN_MS: Long = 60_000L
        const val DEFAULT_EPISODE_ID: String = "ep"
        const val QUALITY_LABEL_AUTO: String = "自动"
        const val NO_OTHER_AVAILABLE_LINE_REASON: String = "暂无其他可用线路"
        const val GEO_OR_PERMISSION_BLOCKED_REASON: String = "当前来源受地区或权限限制，已停止播放"
        const val ALL_PROVIDERS_RATE_LIMITED_REASON: String = "当前所有来源均处于限流冷却期，请稍后重试"
        val DEFAULT_SITE_PRIORITY: List<String> = listOf("ikanbot", "ncat22", "xingfan", "xifang", "jisuzhuiju", "lxyy")
    }
}
