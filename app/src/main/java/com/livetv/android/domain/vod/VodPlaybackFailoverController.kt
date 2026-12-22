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
)

/** 控制器对外给出的、可断言的故障处理结果。 */
sealed interface VodFailoverDecision {
    data object KeepCurrent : VodFailoverDecision

    data class RefetchedSameSource(val generation: Long) : VodFailoverDecision

    data class Switched(
        val targetProviderId: String,
        val action: VodTimelineContinuityAction,
        val startPositionMs: Long,
    ) : VodFailoverDecision

    data class AwaitingUserConfirm(val reason: String) : VodFailoverDecision

    data class Failed(val reason: String) : VodFailoverDecision
}

/**
 * 跨域 VOD 播放故障转移编排器。
 *
 * 顺序固定：签名源 401/403 先在 `reResolveBudget=1` 内同源重取一次，耗尽后才跨源；
 * 404 / TLS / 主机名失败不重取。稳定播放期只在不可恢复 HTTP/网络错误、连续加载超时、
 * 持续严重重缓冲或播放器持续故障时切换；`QUALITY_ONLY` 永不切源（不追纸面 4K）。
 * 跨源切换必须经过 [VodTimelineContinuityPolicy]；非 EXACT_MATCH 或证据不足一律阻断。
 */
class VodPlaybackFailoverController(
    private val selector: VodAutoSourceSelector,
    private val qualityStore: VodSourceQualityStore,
    private val surface: VodPlaybackSurface,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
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

    private var observation = Observation()

    /** 开始一次新播放；重置同源重取预算与观测累加器。 */
    @Synchronized
    fun beginPlayback(
        candidate: VodAutoSourceCandidate,
        candidates: List<VodAutoSourceCandidate>,
        activeDurationMs: Long? = null,
    ) {
        active = candidate
        pool = candidates.toList()
        this.activeDurationMs = activeDurationMs
        reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
        alreadyRefetched = false
        observation = Observation()
        refreshQualityLabel()
        emitStatus()
    }

    /**
     * 处理一次播放错误。[VodPlaybackErrorContext.nowMs] 为 0 时使用注入的时钟。
     */
    @Synchronized
    fun onPlaybackError(context: VodPlaybackErrorContext): VodFailoverDecision {
        if (mode == VodPlaybackMode.MANUAL) {
            emitNotice("人工锁定线路，自动故障转移已暂停")
            return VodFailoverDecision.AwaitingUserConfirm("人工锁定线路")
        }
        val current = active ?: return VodFailoverDecision.Failed("无正在播放的线路")

        // 阶段一：签名源 401/403 的同源单次重取，严格先于任何跨源切换。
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
            emitNotice("签名地址已过期，正在重新解析当前线路")
            return VodFailoverDecision.RefetchedSameSource(generation)
        }

        // 稳定播放期不因"纸面更高画质"切换。
        if (selector.stablePlaybackSwitchDecision(context.trigger) ==
            VodStablePlaybackSwitchDecision.KEEP_CURRENT
        ) {
            return VodFailoverDecision.KeepCurrent
        }

        // 阶段二：跨源，目标必须是池内下一个 EXACT_MATCH 备选源。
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
                active = target
                activeDurationMs = context.newDurationMs
                reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
                alreadyRefetched = false
                observation = Observation()
                emitNotice("已自动切换线路并续播")
                return VodFailoverDecision.Switched(
                    targetProviderId = target.providerId,
                    action = action,
                    startPositionMs = context.positionMs.coerceAtLeast(0L),
                )
            }
            VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE -> {
                surface.cancelPendingPreparations()
                // 禁止静默 seek：从头起播。
                surface.applyContinuity(action, target, 0L)
                active = target
                activeDurationMs = context.newDurationMs
                reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
                alreadyRefetched = false
                observation = Observation()
                emitNotice("已自动切换线路，从头播放")
                return VodFailoverDecision.Switched(
                    targetProviderId = target.providerId,
                    action = action,
                    startPositionMs = 0L,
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

    /** 人工锁定指定线路；没有精确匹配候选时只改状态，不做静默 seek。 */
    @Synchronized
    fun switchToManual(providerId: String) {
        mode = VodPlaybackMode.MANUAL
        manualProviderId = providerId
        val target = pool.firstOrNull { it.providerId == providerId }
        if (target != null && target.matchStatus == VodMatchStatus.EXACT_MATCH) {
            surface.cancelPendingPreparations()
            surface.applyContinuity(
                VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE,
                target,
                0L,
            )
            active = target
            reResolveBudget = DEFAULT_RE_RESOLVE_BUDGET
            alreadyRefetched = false
            observation = Observation()
            refreshQualityLabel()
        }
        emitNotice("已锁定线路 $providerId，自动故障转移已暂停")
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
                401 -> if (error.stage == VodRequestStage.MEDIA &&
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

    private fun nextExactMatchCandidate(current: VodAutoSourceCandidate): VodAutoSourceCandidate? =
        selector.rankCandidates(pool).firstOrNull { candidate ->
            candidate.matchStatus == VodMatchStatus.EXACT_MATCH &&
                (candidate.siteKey != current.siteKey || candidate.providerId != current.providerId)
        }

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
    }
}
