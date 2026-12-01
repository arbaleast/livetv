package com.livetv.android.player

/**
 * 广告语音自动静音纯 Kotlin 状态机（零 Android / Media3 / Handler 依赖）。
 *
 * 状态流转：
 * - `DISABLED`：功能关闭，恒定输出 `targetVolume = 1.0f`；
 * - `MONITORING`：监听检测信号，A 级强广告词立即静音，B 级弱词在滑窗内多次命中后静音；
 * - `MUTED_BY_AD`：已自动静音（`targetVolume = 0.0f`），连续 [unmuteSilenceMs]（默认 8 秒）无命中自动恢复；
 * - `USER_OVERRIDDEN_COOLDOWN`：用户手动调音/取消静音后立即恢复 `1.0f`，并在 [cooldownMs]（默认 30 秒）内或切台前不再自动静音。
 */
class AdMuteStateMachine(
    private val weakHitWindowMs: Long = DEFAULT_WEAK_HIT_WINDOW_MS,
    private val weakHitThreshold: Int = DEFAULT_WEAK_HIT_THRESHOLD,
    private val strongScoreThreshold: Float = DEFAULT_STRONG_SCORE_THRESHOLD,
    private val unmuteSilenceMs: Long = DEFAULT_UNMUTE_SILENCE_MS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {

    enum class Status {
        DISABLED,
        MONITORING,
        MUTED_BY_AD,
        USER_OVERRIDDEN_COOLDOWN,
    }

    data class State(
        val status: Status = Status.DISABLED,
        val targetVolume: Float = VOLUME_FULL,
        val detectedKeyword: String? = null,
        val lastHitAtMs: Long = 0L,
        val cooldownUntilMs: Long = 0L,
    )

    sealed interface Event {
        data class SetEnabled(val enabled: Boolean) : Event
        data class SignalReceived(
            val signal: AdAudioSignal,
            val strongKeyword: Boolean = false,
        ) : Event
        data class Tick(val nowMs: Long) : Event
        data class UserVolumeOverride(val nowMs: Long) : Event
        data object ChannelSwitched : Event
        data object Stopped : Event
    }

    var state: State = State()
        private set

    private var enabled: Boolean = false
    private val weakHitTimestamps = ArrayDeque<Long>()

    fun onEvent(event: Event): State {
        when (event) {
            is Event.SetEnabled -> {
                enabled = event.enabled
                weakHitTimestamps.clear()
                state = if (enabled) {
                    State(status = Status.MONITORING, targetVolume = VOLUME_FULL)
                } else {
                    State(status = Status.DISABLED, targetVolume = VOLUME_FULL)
                }
            }

            is Event.SignalReceived -> handleSignal(event.signal, event.strongKeyword)

            is Event.Tick -> handleTick(event.nowMs)

            is Event.UserVolumeOverride -> {
                if (!enabled || state.status == Status.DISABLED) return state
                if (state.status == Status.MUTED_BY_AD) {
                    weakHitTimestamps.clear()
                    state = State(
                        status = Status.USER_OVERRIDDEN_COOLDOWN,
                        targetVolume = VOLUME_FULL,
                        detectedKeyword = null,
                        lastHitAtMs = 0L,
                        cooldownUntilMs = event.nowMs + cooldownMs,
                    )
                }
            }

            Event.ChannelSwitched, Event.Stopped -> {
                weakHitTimestamps.clear()
                state = if (enabled) {
                    State(status = Status.MONITORING, targetVolume = VOLUME_FULL)
                } else {
                    State(status = Status.DISABLED, targetVolume = VOLUME_FULL)
                }
            }
        }
        return state
    }

    private fun handleSignal(signal: AdAudioSignal, strongKeyword: Boolean) {
        if (!enabled) return
        val kw = signal.keyword?.takeIf { it.isNotBlank() }
        val now = signal.timestampMs

        when (state.status) {
            Status.DISABLED -> Unit

            Status.USER_OVERRIDDEN_COOLDOWN -> {
                if (now >= state.cooldownUntilMs) {
                    state = State(status = Status.MONITORING, targetVolume = VOLUME_FULL)
                    if (kw != null) {
                        processMonitoringHit(kw, signal.score, strongKeyword, now)
                    }
                }
            }

            Status.MONITORING -> {
                if (kw != null) {
                    processMonitoringHit(kw, signal.score, strongKeyword, now)
                }
            }

            Status.MUTED_BY_AD -> {
                if (kw != null) {
                    state = state.copy(detectedKeyword = kw, lastHitAtMs = now)
                } else if (now - state.lastHitAtMs >= unmuteSilenceMs) {
                    weakHitTimestamps.clear()
                    state = State(status = Status.MONITORING, targetVolume = VOLUME_FULL)
                }
            }
        }
    }

    private fun processMonitoringHit(
        keyword: String,
        score: Float,
        strongKeyword: Boolean,
        nowMs: Long,
    ) {
        if (strongKeyword || score >= strongScoreThreshold) {
            weakHitTimestamps.clear()
            state = State(
                status = Status.MUTED_BY_AD,
                targetVolume = VOLUME_MUTED,
                detectedKeyword = keyword,
                lastHitAtMs = nowMs,
            )
            return
        }

        pruneWeakHits(nowMs)
        weakHitTimestamps.addLast(nowMs)
        if (weakHitTimestamps.size >= weakHitThreshold) {
            weakHitTimestamps.clear()
            state = State(
                status = Status.MUTED_BY_AD,
                targetVolume = VOLUME_MUTED,
                detectedKeyword = keyword,
                lastHitAtMs = nowMs,
            )
        }
    }

    private fun handleTick(nowMs: Long) {
        if (!enabled) return
        when (state.status) {
            Status.MUTED_BY_AD -> {
                if (nowMs - state.lastHitAtMs >= unmuteSilenceMs) {
                    weakHitTimestamps.clear()
                    state = State(status = Status.MONITORING, targetVolume = VOLUME_FULL)
                }
            }

            Status.USER_OVERRIDDEN_COOLDOWN -> {
                if (nowMs >= state.cooldownUntilMs) {
                    weakHitTimestamps.clear()
                    state = State(status = Status.MONITORING, targetVolume = VOLUME_FULL)
                }
            }

            Status.DISABLED, Status.MONITORING -> Unit
        }
    }

    private fun pruneWeakHits(nowMs: Long) {
        val cutoff = nowMs - weakHitWindowMs
        while (weakHitTimestamps.isNotEmpty() && weakHitTimestamps.first() < cutoff) {
            weakHitTimestamps.removeFirst()
        }
    }

    companion object {
        const val VOLUME_FULL = 1.0f
        const val VOLUME_MUTED = 0.0f
        const val DEFAULT_WEAK_HIT_WINDOW_MS = 10_000L
        const val DEFAULT_WEAK_HIT_THRESHOLD = 2
        const val DEFAULT_STRONG_SCORE_THRESHOLD = 0.85f
        const val DEFAULT_UNMUTE_SILENCE_MS = 8_000L
        const val DEFAULT_COOLDOWN_MS = 30_000L
    }
}
