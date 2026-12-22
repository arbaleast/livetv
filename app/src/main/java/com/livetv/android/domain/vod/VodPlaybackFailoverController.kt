package com.livetv.android.domain.vod

/**
 * Phase 2 UI 消费的播放模式与状态。
 *
 * `notice` 是非阻塞轻提示文案，UI 展示后可调用 [VodPlaybackFailoverController.clearNotice]
 * 清空；状态本身不含签名 URL、Token、完整 query 或 IP。
 */
enum class VodPlaybackMode {
    AUTO,
    MANUAL,
}

data class VodPlaybackStatus(
    val mode: VodPlaybackMode,
    val manualProviderId: String?,
    val qualityLabel: String?,
    val notice: String?,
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

    /** 无任何可用动作时向 UI 报错。 */
    fun reportFatal(reason: String)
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
    /** 调用方携带的世代号；非空且与控制器当前活跃世代不匹配时静默丢弃。 */
    val generation: Long? = null,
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
 * 跨域 VOD 播放故障转移编排器。
 *
 * 顺序固定：
 * 1. 签名源 401/403/410 先在 `reResolveBudget=1` 内同源重取一次，耗尽后写入短期负缓存；
 *    404 / TLS / 主机名失败不重取；
 * 2. 稳定播放期只在不可恢复 HTTP/网络错误、连续加载超时、持续严重重缓冲或播放器持续故障时切换；
 *    `QUALITY_ONLY` 永不切源（不追纸面 4K）；
 * 3. 三级回退链：同源换线 → 跨源换命中（按 [sitePriority]，如 `ikanbot → ncat22`）→ 兜底回退
 *    [fallbackSiteKey]（`xingfan`），且所有切换均受活跃世代隔离与 [VodTimelineContinuityPolicy] 约束。
 */
class VodPlaybackFailoverController(
    private val selector: VodAutoSourceSelector,
    private val qualityStore: VodSourceQualityStore,
    private val surface: VodPlaybackSurface,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val negativeCache: VodLineNegativeCache = VodLineNegativeCache(clockMs = clockMs),
    private val sitePriority: List<String> = DEFAULT_SITE_PRIORITY,
    private val fallbackSiteKey: String = FALLBACK_SITE_KEY,
) {
    private var mode: VodPlaybackMode = VodPlaybackMode.AUTO
    private var manualProviderId: String? = null
    private var notice: String? = null
    private var qualityLabel: String? = null
    private var statusListener: ((VodPlaybackStatus) -> Unit)? = null

    private var active: VodAutoSourceCandidate? = null
    private var activeDurationMs: Long? = null
    private var pool: List<VodAutoSourceCandidate> = emptyList()
    private var reResolveBudget: Int = DEFAULT_RE_RESOLVE_BUDGET
    private var alreadyRefetched: Boolean = false
    private var activeGeneration: Long = 0L
    private val attemptedKeys = HashSet<VodLineNegativeKey>()

    private var observation = Observation()

    /** 当前活跃世代号；用于异步回调核对，避免旧世代迟到回调污染状态。 */
    @Synchronized
    fun currentGeneration(): Long = activeGeneration

    /** 开始一次新播放；推进世代并重置同源重取预算、本集已尝试记录与观测累加器。 */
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
        attemptedKeys.clear()
        attemptedKeys.add(candidate.negativeKey())
        observation = Observation()
        refreshQualityLabel()
        emitStatus()
    }

    /**
     * 处理一次播放错误。[VodPlaybackErrorContext.nowMs] 为 0 时使用注入的时钟。
     */
    @Synchronized
    fun onPlaybackError(context: VodPlaybackErrorContext): VodFailoverDecision {
        if (context.generation != null && context.generation != activeGeneration) {
            return VodFailoverDecision.StaleGenerationIgnored(
                callbackGeneration = context.generation,
                activeGeneration = activeGeneration,
            )
        }
        if (mode == VodPlaybackMode.MANUAL) {
            emitNotice("人工锁定线路，自动故障转移已暂停")
            return VodFailoverDecision.AwaitingUserConfirm("人工锁定线路")
        }
        val current = active ?: return VodFailoverDecision.Failed("无正在播放的线路")

        // 阶段一：签名源 401/403/410 的同源单次重取，严格先于任何换线或跨源切换。
        val classified = classify(context.error, context)
        if (classified is VodSiteError.SignedUrlExpired && reResolveBudget > 0 && !alreadyRefetched) {
            reResolveBudget -= 1
            alreadyRefetched = true
            surface.cancelPendingPreparations()
            val generation = surface.refetchCurrentSource()
            if (generation < 0L) {
                surface.reportFatal("同源重取不可用")
                return VodFailoverDecision.Failed("同源重取不可用")
            }
            activeGeneration += 1
            emitNotice("签名地址已过期，正在重新解析当前线路")
            return VodFailoverDecision.RefetchedSameSource(generation)
        }

        // 稳定播放期不因"纸面更高画质"切换。
        if (selector.stablePlaybackSwitchDecision(context.trigger) ==
            VodStablePlaybackSwitchDecision.KEEP_CURRENT
        ) {
            return VodFailoverDecision.KeepCurrent
        }

        // 当前线路确定性失效时记入短期负缓存；无网/DNS/瞬时超时/用户取消由负缓存自动忽略。
        val currentKey = current.negativeKey()
        attemptedKeys.add(currentKey)
        negativeCache.recordFailure(currentKey, classified, userCancelled = context.userCancelled)

        // 阶段二 & 三：同源换线 → 跨源换命中（按优先级）→ 兜底回退 xingfan。
        val target = nextExactMatchCandidate(current)
            ?: return blocked("无可用 EXACT_MATCH 备选源")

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
        when (action) {
            VodTimelineContinuityAction.REQUIRE_USER_CONFIRM ->
                return blocked("跨源续播证据不足或目标非精确匹配")
            VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE -> {
                surface.cancelPendingPreparations()
                surface.applyContinuity(action, target, context.positionMs.coerceAtLeast(0L))
                activeGeneration += 1
                active = target
                activeDurationMs = context.newDurationMs
                reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
                alreadyRefetched = false
                attemptedKeys.add(target.negativeKey())
                observation = Observation()
                emitNotice("已自动切换线路并续播")
                return VodFailoverDecision.Switched(
                    targetProviderId = target.providerId,
                    action = action,
                    startPositionMs = context.positionMs.coerceAtLeast(0L),
                    targetSiteKey = target.siteKey,
                    generation = activeGeneration,
                )
            }
            VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE -> {
                surface.cancelPendingPreparations()
                // 禁止静默 seek：从头起播。
                surface.applyContinuity(action, target, 0L)
                activeGeneration += 1
                active = target
                activeDurationMs = context.newDurationMs
                reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
                alreadyRefetched = false
                attemptedKeys.add(target.negativeKey())
                observation = Observation()
                emitNotice("已自动切换线路，从头播放")
                return VodFailoverDecision.Switched(
                    targetProviderId = target.providerId,
                    action = action,
                    startPositionMs = 0L,
                    targetSiteKey = target.siteKey,
                    generation = activeGeneration,
                )
            }
        }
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
    }

    /** `AnalyticsListener.onVideoInputFormatChanged()`：记录实际 MIME 与码率。 */
    @Synchronized
    fun observeInputFormat(mimeType: String?, bitrateBps: Int?) {
        observation.mimeType = mimeType
        observation.bitrateBps = bitrateBps?.coerceAtLeast(0)
    }

    /**
     * 真实重缓冲。`#EXT-X-DISCONTINUITY` 边界上的buffer refill不是广告重缓冲，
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
    fun commitObservation(outcome: VodQualityOutcome) {
        val key = active?.qualityKey ?: return
        val observationCopy = observation
        runCatching {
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
        observation = Observation()
        refreshQualityLabel()
        emitStatus()
    }

    // ---- Phase 2 UI 固定 API ----

    @Synchronized
    fun currentStatus(): VodPlaybackStatus = VodPlaybackStatus(
        mode = mode,
        manualProviderId = manualProviderId,
        qualityLabel = qualityLabel,
        notice = notice,
    )

    @Synchronized
    fun setStatusListener(listener: ((VodPlaybackStatus) -> Unit)?) {
        statusListener = listener
        listener?.invoke(currentStatus())
    }

    /** 人工锁定指定线路；清除该线路的短期负缓存并推进世代，不做静默 seek。 */
    @Synchronized
    fun switchToManual(providerId: String) {
        mode = VodPlaybackMode.MANUAL
        manualProviderId = providerId
        val target = pool.firstOrNull { it.providerId == providerId }
        if (target != null && target.matchStatus == VodMatchStatus.EXACT_MATCH) {
            val key = target.negativeKey()
            negativeCache.invalidate(key.siteKey, key.lineId)
            surface.cancelPendingPreparations()
            surface.applyContinuity(
                VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE,
                target,
                0L,
            )
            activeGeneration += 1
            active = target
            reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
            alreadyRefetched = false
            attemptedKeys.remove(key)
            observation = Observation()
            refreshQualityLabel()
        }
        emitNotice("已锁定线路 $providerId，自动故障转移已暂停")
    }

    /** 主动清除指定站点的负缓存（对应 `invalidateSite(siteKey)`）。 */
    @Synchronized
    fun invalidateSite(siteKey: String) {
        negativeCache.invalidateSite(siteKey)
        attemptedKeys.removeAll { it.siteKey == siteKey }
    }

    /** 用户手动点重试时清除当前线路负缓存。 */
    @Synchronized
    fun clearCurrentLineNegativeCache() {
        val current = active ?: return
        val key = current.negativeKey()
        negativeCache.invalidate(key.siteKey, key.lineId)
        attemptedKeys.remove(key)
    }

    @Synchronized
    fun restoreAuto() {
        mode = VodPlaybackMode.AUTO
        manualProviderId = null
        emitNotice("已恢复自动选源")
    }

    /** UI 消费提示后清空，不改变模式或线路。 */
    @Synchronized
    fun clearNotice() {
        if (notice == null) return
        notice = null
        emitStatus()
    }

    private fun classify(error: VodSiteError, context: VodPlaybackErrorContext): VodSiteError {
        if (error is VodSiteError.HttpStatus) {
            val classified = when (error.code) {
                403 -> classifyHttp403(
                    stage = error.stage,
                    isSignedUrl = context.isSignedUrl,
                    alreadyRefetched = context.alreadyRefetched || alreadyRefetched,
                )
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
            return classified
        }
        return error
    }

    /**
     * 三级候选选择：
     * 1. 同源换线（与当前同 `siteKey` 的其他未失效线路）；
     * 2. 跨源换命中（非当前站、非兜底站，按 [sitePriority] 顺序择优）；
     * 3. 兜底回退 [fallbackSiteKey]（默认 `xingfan`）。
     */
    private fun nextExactMatchCandidate(current: VodAutoSourceCandidate): VodAutoSourceCandidate? {
        val ranked = selector.rankCandidates(pool).filter { candidate ->
            val key = candidate.negativeKey()
            candidate.matchStatus == VodMatchStatus.EXACT_MATCH &&
                key != current.negativeKey() &&
                key !in attemptedKeys &&
                !negativeCache.isNegative(key)
        }
        if (ranked.isEmpty()) return null

        // 阶段 1：同源备用线
        ranked.firstOrNull { it.siteKey == current.siteKey }?.let { return it }

        // 阶段 2：跨源换命中（优先非兜底站，按 sitePriority 顺序）
        val priorityIndex = sitePriority.withIndex().associate { it.value to it.index }
        val crossSource = ranked.filter {
            it.siteKey != current.siteKey && it.siteKey != fallbackSiteKey
        }
        if (crossSource.isNotEmpty()) {
            return crossSource.minWith(
                compareBy<VodAutoSourceCandidate> { priorityIndex[it.siteKey] ?: Int.MAX_VALUE }
                    .thenBy { ranked.indexOf(it) },
            )
        }

        // 阶段 3：最终回退 xingfan 兜底
        return ranked.firstOrNull { it.siteKey == fallbackSiteKey }
    }

    private fun VodAutoSourceCandidate.negativeKey(): VodLineNegativeKey =
        VodLineNegativeKey(siteKey = siteKey, lineId = "$providerId:$sourceId")

    private fun blocked(reason: String): VodFailoverDecision {
        surface.requireUserConfirm(reason)
        emitNotice(reason)
        return VodFailoverDecision.AwaitingUserConfirm(reason)
    }

    private fun refreshQualityLabel() {
        val height = active?.qualityKey?.let { qualityStore.get(it)?.videoHeight }
        qualityLabel = if (height != null && height > 0) "${height}p" else QUALITY_LABEL_AUTO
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
        const val QUALITY_LABEL_AUTO: String = "自动"
        const val FALLBACK_SITE_KEY: String = "xingfan"
        val DEFAULT_SITE_PRIORITY: List<String> = listOf("ikanbot", "ncat22", FALLBACK_SITE_KEY)
    }
}
