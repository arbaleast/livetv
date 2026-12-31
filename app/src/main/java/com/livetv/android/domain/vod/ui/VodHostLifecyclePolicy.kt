package com.livetv.android.domain.vod.ui

/**
 * 点播播放页前后台生命周期决策（纯 Kotlin，可 JVM 单测）。
 *
 * 契约：
 * - 仅非配置变更、非画中画的后台收口才停止播放与反查；
 * - 退后台时正在等待元数据反查且尚未得到可播候选，才记录“被中断的反查”；
 * - 回前台优先恢复已准备好的播放会话；否则按被中断的反查/直连解析路径幂等重启。
 */
object VodHostLifecyclePolicy {

    /** 是否执行后台收口（配置变更与画中画不误杀播放状态）。 */
    fun shouldRunBackgroundStop(
        isChangingConfigurations: Boolean,
        isInPictureInPicture: Boolean,
    ): Boolean = !isChangingConfigurations && !isInPictureInPicture

    /** 前台渲染准入：退后台或生命周期未到 STARTED 时不触碰视图与加载遮罩。 */
    fun shouldRender(
        hostForeground: Boolean,
        lifecycleStarted: Boolean,
    ): Boolean = hostForeground && lifecycleStarted

    /** 进度 tick 准入：与渲染门禁一致，后台不空转重绘。 */
    fun shouldRunProgressTicks(
        hostForeground: Boolean,
        lifecycleStarted: Boolean,
    ): Boolean = shouldRender(hostForeground, lifecycleStarted)

    /** 退后台时是否应把在途元数据反查记录为“被中断”，供回前台重启。 */
    fun shouldInterruptMetadataLookup(
        progressiveSearching: Boolean,
        progressiveSessionActive: Boolean,
        hasActiveEpisodeRef: Boolean,
        hasTerminalFailure: Boolean,
    ): Boolean = progressiveSearching &&
        progressiveSessionActive &&
        !hasActiveEpisodeRef &&
        !hasTerminalFailure

    enum class ForegroundResumeAction {
        NONE,
        RESPECT_PLAYER_RESUME,
        RESTART_METADATA_LOOKUP,
        RESTART_DIRECT_RESOLUTION,
    }

    /**
     * 回前台动作裁决。
     *
     * @param hostWasBackgrounded 本次 onStart 之前确实经过后台收口；首次 onStart 不得重启任何查询
     * @param playerResumedPreparedPlayback PlayerManager 已按保存位置恢复既有播放会话
     * @param interruptedMetadataLookup 退后台时有被中断的元数据反查
     * @param interruptedLookupSessionMatches 被中断反查的会话仍等于当前协调器会话
     * @param hasActiveEpisodeRef 当前集已确定直连 ref（直连解析被中断或等待重启）
     * @param sessionCurrent 协调器 sessionPlanner 仍认可当前会话
     */
    fun decideForegroundResume(
        hostWasBackgrounded: Boolean,
        hasTerminalFailure: Boolean,
        playerResumedPreparedPlayback: Boolean,
        interruptedMetadataLookup: Boolean,
        interruptedLookupSessionMatches: Boolean,
        hasActiveEpisodeRef: Boolean,
        sessionCurrent: Boolean,
    ): ForegroundResumeAction = when {
        !hostWasBackgrounded || hasTerminalFailure -> ForegroundResumeAction.NONE
        playerResumedPreparedPlayback -> ForegroundResumeAction.RESPECT_PLAYER_RESUME
        // 候选已落地并绑定 activeEpisodeRef：即便反查中断标记仍在，也应按已确定的 ref 直连重启，
        // 避免重新反查后 sessionPlanner 已有 activeCandidate 而不触发起播。
        hasActiveEpisodeRef && sessionCurrent -> ForegroundResumeAction.RESTART_DIRECT_RESOLUTION
        interruptedMetadataLookup && interruptedLookupSessionMatches && sessionCurrent ->
            ForegroundResumeAction.RESTART_METADATA_LOOKUP
        else -> ForegroundResumeAction.NONE
    }

    /** 候选预读成功回调延迟到主线程后，是否仍属于发起准备时的同一会话/同一集。 */
    fun shouldAcceptPreparationOutcome(
        sessionCurrent: Boolean,
        currentEpisodeIndex: Int,
        preparationEpisodeIndex: Int,
    ): Boolean = sessionCurrent && currentEpisodeIndex == preparationEpisodeIndex
}
