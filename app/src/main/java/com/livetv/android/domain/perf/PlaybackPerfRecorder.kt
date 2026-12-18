package com.livetv.android.domain.perf

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink

/**
 * 播放性能采集器（纯 Kotlin，零 Android 框架依赖）。
 *
 * 单调时钟通过 [clockMs] 注入，调用侧统一传 `SystemClock::elapsedRealtime`；
 * 每次切台开启新会话并绑定递增 [traceId]，迟到回调按世代号丢弃；
 * 首帧前的缓冲与用户主动暂停不计入二次缓冲。
 *
 * 每条关键事件输出一行 key=value 结构化日志，URL/Header 经 [PerfLogEncoder] 内
 * 的 `LogSanitizer` 脱敏后走 [logSink]，Release 包 d/i 自动空实现，天然隔离。
 */
class PlaybackPerfRecorder(
    private val clockMs: () -> Long,
    private val logSink: LogSink = NoOpLogSink,
    private val tag: LogTag = LogTag.PLAYER,
    /** 快照推送回调：在流就绪、首帧、自愈等低频节点输出不可变快照；默认空，纯 JVM 无副作用。 */
    private val onSnapshot: (PerfSnapshot) -> Unit = {},
) {
    private var nextSessionId = 1
    private var current: Session? = null

    private class Session(
        val sessionId: Int,
        val traceId: Long,
        val engine: PerfEngine,
        val channelId: String,
        val startMs: Long,
        var resolveStartMs: Long? = null,
        var streamReadyMs: Long? = null,
        var firstFrameMs: Long? = null,
        var droppedFrames: Int = 0,
        val selfHeal: MutableMap<String, Int> = LinkedHashMap(),
        var status: SessionStatus = SessionStatus.ACTIVE,
        var url: String? = null,
        var headers: Map<String, String> = emptyMap(),
        val buffering: MutableList<BufferingEvent> = mutableListOf(),
    )

    /**
     * 开启新会话；[traceId] 由调用侧的播放世代号注入（Media3 的 SessionGenerationGate、
     * WebView 的 CctvWebSwitchGeneration），使迟到的旧世代回调按世代号被丢弃。
     * 若上一会话仍在，先将其记为 aborted 并输出收尾日志。
     */
    @Synchronized
    fun startSession(traceId: Long, engine: PerfEngine, channelId: String): Long {
        current?.takeIf { it.status == SessionStatus.ACTIVE }?.let { emitAborted(it) }
        val session = Session(
            sessionId = nextSessionId++,
            traceId = traceId,
            engine = engine,
            channelId = channelId,
            startMs = clockMs(),
        )
        current = session
        return session.traceId
    }

    /** 当前会话世代号，无会话时为 0。 */
    @Synchronized
    fun currentTraceId(): Long = current?.traceId ?: 0L

    private fun active(traceId: Long): Session? = current?.takeIf { it.traceId == traceId }

    /** 解析开始。重复调用只记首次。 */
    @Synchronized
    fun markResolveStart(traceId: Long) {
        active(traceId)?.let { if (it.resolveStartMs == null) it.resolveStartMs = clockMs() }
    }

    /** 拿到可播放流：记录流就绪时刻与脱敏后的来源信息，输出 resolve 日志。 */
    @Synchronized
    fun markStreamReady(traceId: Long, url: String? = null, headers: Map<String, String> = emptyMap()) {
        val session = active(traceId) ?: return
        if (session.streamReadyMs == null) session.streamReadyMs = clockMs()
        session.url = url
        session.headers = headers
        log { encode("resolve", "source_ok", session) }
        onSnapshot(snapshotOf(session))
    }

    /** 真首帧：记录首帧时刻，插入 FIRST_FRAME 事件关闭首次起播缓冲窗口，输出 ttff 日志。 */
    @Synchronized
    fun markFirstFrame(traceId: Long) {
        val session = active(traceId) ?: return
        val now = clockMs()
        // 幂等：分辨率切换可能二次触发首帧回调，只有首次建立 started 基准并输出 ttff，
        // 否则会把起播后的真实二次缓冲窗口误判为首次起播缓冲而丢弃。
        if (session.firstFrameMs != null) return
        session.firstFrameMs = now
        session.buffering += BufferingEvent(BufferingEvent.Kind.FIRST_FRAME, now)
        session.status = SessionStatus.COMPLETE
        log { encode("ttff", "first_frame", session) }
        onSnapshot(snapshotOf(session))
    }

    /** 开始缓冲。[userInitiated] 为 true 时视为用户主动暂停，不计入二次缓冲。 */
    @Synchronized
    fun markBufferingStart(traceId: Long, userInitiated: Boolean = false) {
        active(traceId)?.let {
            it.buffering += BufferingEvent(BufferingEvent.Kind.BUFFERING_START, clockMs(), userInitiated)
        }
    }

    /** 恢复播放：关闭缓冲窗口，由纯函数判定是否计入二次缓冲。 */
    @Synchronized
    fun markPlaying(traceId: Long) {
        active(traceId)?.let {
            it.buffering += BufferingEvent(BufferingEvent.Kind.PLAYING, clockMs())
        }
    }

    /** 累计掉帧。 */
    @Synchronized
    fun addDroppedFrames(traceId: Long, count: Int) {
        if (count <= 0) return
        active(traceId)?.let { it.droppedFrames += count }
    }

    /** 记录一次自愈事件（403/429、302、降级、广告静音等）。 */
    @Synchronized
    fun addSelfHeal(traceId: Long, type: SelfHealEvent) {
        val session = active(traceId) ?: return
        session.selfHeal[type.key] = (session.selfHeal[type.key] ?: 0) + 1
        log { encode("selfheal", type.key, session) }
        onSnapshot(snapshotOf(session))
    }

    /**
     * 输出一条通用事件日志（字段协议不变，仅 category/event 为符号名）。
     * 供解码器初始化、超分档位切换等不产生独立指标、但需按世代号关联的事件使用。
     */
    @Synchronized
    fun logEvent(traceId: Long, category: String, event: String) {
        active(traceId)?.let { session -> log { encode(category, event, session) } }
    }

    /** 主动打断当前会话（切台/被打断），记为 aborted。 */
    @Synchronized
    fun abort(traceId: Long) {
        active(traceId)?.let { emitAborted(it) }
    }

    /** 不可变快照；世代号不匹配或会话已结束返回 null。 */
    @Synchronized
    fun snapshot(traceId: Long): PerfSnapshot? = active(traceId)?.let { snapshotOf(it) }

    private fun snapshotOf(s: Session): PerfSnapshot {
        val resolveMs = s.resolveStartMs?.let { from -> s.streamReadyMs?.let { to -> PerfCalculator.nonNegativeDelta(from, to) } } ?: 0L
        val prepareMs = s.streamReadyMs?.let { from -> s.firstFrameMs?.let { to -> PerfCalculator.nonNegativeDelta(from, to) } } ?: 0L
        val ttffMs = s.firstFrameMs?.let { PerfCalculator.nonNegativeDelta(s.startMs, it) } ?: 0L
        val rebuf = PerfCalculator.rebuffer(s.buffering)
        return PerfSnapshot(
            sessionId = s.sessionId,
            traceId = s.traceId,
            engine = s.engine,
            channelId = s.channelId,
            status = s.status,
            metrics = PerfMetrics(
                ttffTotalMs = ttffMs,
                tResolveMs = resolveMs,
                tPrepareMs = prepareMs,
                rebufferCount = rebuf.count,
                rebufferMs = rebuf.totalMs,
                droppedFrames = s.droppedFrames,
                selfHealEvents = s.selfHeal.toMap(),
            ),
            firstFrameMs = s.firstFrameMs,
        )
    }

    private fun encode(category: String, event: String, s: Session): String =
        PerfLogEncoder.encode(category, event, snapshotOf(s), s.url, s.headers, clockMs())

    private fun emitAborted(s: Session) {
        s.status = SessionStatus.ABORTED
        log { encode("abort", "switch_interrupted", s) }
    }

    private fun log(message: () -> String) {
        logSink.i(tag, message)
    }
}
