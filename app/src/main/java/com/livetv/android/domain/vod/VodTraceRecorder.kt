package com.livetv.android.domain.vod

/**
 * 进程内播放诊断采集器。
 *
 * 只保留最近若干播放会话与固定条数的事件，零磁盘写入，不持有 Activity / Context / View。
 * 所有写入与格式化都经过同一份脱敏白名单，禁止 URL、域名、查询串、Token、请求头或真实 IP
 * 进入内存快照与剪贴板文本。
 */
object VodTraceRecorder {

    const val MAX_SESSIONS: Int = 20
    const val MAX_TOTAL_EVENTS: Int = 256
    const val MAX_EVENTS_PER_SESSION: Int = 32

    private val lock = Any()
    private val sessions = ArrayDeque<TraceSession>()
    private var totalEvents = 0
    private var nextSessionSequence = 0L
    private var activeSessionId: String? = null

    private val codeRegex = Regex("^[A-Za-z][A-Za-z0-9_:-]{0,39}$")
    private val sessionRegex = Regex("^[A-Za-z0-9_-]{1,24}$")

    /** 开始一次播放会话；返回仅含内部序号的安全标识。 */
    fun beginSession(
        generation: Int = 0,
        startedAtMs: Long = System.currentTimeMillis(),
    ): String = synchronized(lock) {
        val id = "s${++nextSessionSequence}"
        while (sessions.size >= MAX_SESSIONS) {
            val removed = sessions.removeFirst()
            totalEvents -= removed.events.size
        }
        sessions.addLast(TraceSession(id, generation.coerceAtLeast(0), startedAtMs.coerceAtLeast(0L)))
        activeSessionId = id
        id
    }

    fun activeSessionId(): String? = synchronized(lock) { activeSessionId }

    fun clear() = synchronized(lock) {
        sessions.clear()
        totalEvents = 0
        activeSessionId = null
    }

    /**
     * 写入一条白名单事件。未显式给 session 时归到当前会话；不存在的 session 直接丢弃，
     * 防止任意输入撑大内存。
     */
    fun record(
        stage: VodTraceStage,
        sessionId: String? = null,
        generation: Int? = null,
        siteKey: String? = null,
        hostClass: String? = null,
        ipFamily: String? = null,
        dnsV4: Int? = null,
        dnsV6: Int? = null,
        ipTier: String? = null,
        attempt: Int? = null,
        httpCode: Int? = null,
        errorClass: String? = null,
        droppedReason: String? = null,
        durationMs: Long? = null,
        redirect: String? = null,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            val resolvedId = if (sessionId == null) {
                activeSessionId
            } else {
                safeSessionId(sessionId)
            }
            val session = sessions.firstOrNull { it.sessionId == resolvedId } ?: return
            val safeDroppedReason = safeCode(droppedReason)
            if (safeDroppedReason == "host_stopped") {
                if (session.hostStoppedRecorded) return
                session.hostStoppedRecorded = true
            }
            val event = VodTraceEvent(
                sessionId = session.sessionId,
                generation = (generation ?: session.generation).coerceAtLeast(0),
                timestampMs = timestampMs.coerceAtLeast(0L),
                stage = stage,
                siteKey = safeCode(siteKey),
                hostClass = safeCode(hostClass),
                ipFamily = safeCode(ipFamily),
                dnsV4 = dnsV4?.coerceAtLeast(0),
                dnsV6 = dnsV6?.coerceAtLeast(0),
                ipTier = safeCode(ipTier),
                attempt = attempt?.coerceAtLeast(0),
                httpCode = httpCode?.let { if (it in 0..599) it else 0 },
                errorClass = safeCode(errorClass),
                droppedReason = safeDroppedReason,
                durationMs = durationMs?.coerceAtLeast(0L),
                redirect = when (redirect) {
                    "none", "same", "cross" -> redirect
                    else -> null
                },
            )
            while (session.events.size >= MAX_EVENTS_PER_SESSION) {
                session.events.removeFirst()
                totalEvents -= 1
            }
            session.events.addLast(event)
            totalEvents += 1
            while (totalEvents > MAX_TOTAL_EVENTS) {
                val oldest = sessions.firstOrNull { it.events.isNotEmpty() } ?: break
                oldest.events.removeFirst()
                totalEvents -= 1
            }
        }
    }

    /** 控制面客户端直接写入的同源脱敏事件。 */
    fun recordControl(
        stage: VodTraceStage,
        hostClass: String?,
        ipFamily: String?,
        dnsV4: Int,
        dnsV6: Int,
        ipTier: String?,
        attempt: Int,
        httpCode: Int,
        errorClass: String?,
        durationMs: Long,
        redirect: String,
        generation: Int? = null,
        sessionId: String? = null,
    ) {
        record(
            stage = stage,
            sessionId = sessionId,
            generation = generation,
            siteKey = hostClass,
            hostClass = hostClass,
            ipFamily = ipFamily,
            dnsV4 = dnsV4,
            dnsV6 = dnsV6,
            ipTier = ipTier,
            attempt = attempt,
            httpCode = httpCode,
            errorClass = errorClass,
            durationMs = durationMs,
            redirect = redirect,
        )
    }

    fun snapshot(): List<VodTraceSessionSnapshot> = synchronized(lock) {
        sessions.map { session ->
            VodTraceSessionSnapshot(
                sessionId = session.sessionId,
                generation = session.generation,
                startedAtMs = session.startedAtMs,
                events = session.events.toList(),
            )
        }
    }

    /** 生成可直接复制到剪贴板的脱敏文本；二次经过字段白名单。 */
    fun formatSanitizedReport(): String {
        val snapshots = snapshot()
        val builder = StringBuilder()
        builder.append("LiveTV 播放诊断（脱敏）\n")
        builder.append("会话=").append(snapshots.size)
            .append(" 事件=").append(snapshots.sumOf { it.events.size }).append('\n')
        for (session in snapshots) {
            builder.append('\n')
                .append('[').append(session.sessionId).append(']')
                .append(" 结果=").append(session.outcomeSummary)
                .append(" 会话总时长=").append(session.totalDurationMs).append("ms")
                .append(" 胜出=").append(session.winningSiteKey)
                .append(" gen=").append(session.generation)
                .append('\n')
            for (event in session.events) {
                builder.append("  ").append(event.stage.name)
                    .append(" elapsedMs=").append((event.timestampMs - session.startedAtMs).coerceAtLeast(0L))
                appendField(builder, "gen", event.generation.toString())
                appendField(builder, "site", event.siteKey)
                appendField(builder, "host", event.hostClass)
                appendField(builder, "ipFamily", event.ipFamily)
                appendField(builder, "dnsV4", event.dnsV4?.toString())
                appendField(builder, "dnsV6", event.dnsV6?.toString())
                appendField(builder, "ipTier", event.ipTier)
                appendField(builder, "attempt", event.attempt?.toString())
                appendField(builder, "http", event.httpCode?.toString())
                appendField(builder, "error", event.errorClass)
                event.droppedReason?.let {
                    appendField(builder, vodTraceReasonFieldName(event), it)
                }
                appendField(builder, "durationMs", event.durationMs?.toString())
                appendField(builder, "redirect", event.redirect)
                builder.append('\n')
            }
        }
        return builder.toString()
    }

    private fun appendField(builder: StringBuilder, name: String, raw: String?) {
        val value = raw?.trim()?.takeIf { it.matches(displayValueRegex) } ?: return
        builder.append(' ').append(name).append('=').append(value)
    }

    private fun safeSessionId(raw: String): String? {
        val value = raw.trim()
        return value.takeIf { sessionRegex.matches(it) }
    }

    private fun safeCode(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return value.takeIf { codeRegex.matches(it) }
    }

    private val displayValueRegex = Regex("^[A-Za-z0-9_:-]{1,64}$")

    private data class TraceSession(
        val sessionId: String,
        val generation: Int,
        val startedAtMs: Long,
        val events: ArrayDeque<VodTraceEvent> = ArrayDeque(),
        var hostStoppedRecorded: Boolean = false,
    )
}

enum class VodTraceStage {
    A, B, C, D, E;
}

data class VodTraceEvent(
    val sessionId: String,
    val generation: Int,
    val timestampMs: Long,
    val stage: VodTraceStage,
    val siteKey: String? = null,
    val hostClass: String? = null,
    val ipFamily: String? = null,
    val dnsV4: Int? = null,
    val dnsV6: Int? = null,
    val ipTier: String? = null,
    val attempt: Int? = null,
    val httpCode: Int? = null,
    val errorClass: String? = null,
    val droppedReason: String? = null,
    val durationMs: Long? = null,
    val redirect: String? = null,
)

data class VodTraceSessionSnapshot(
    val sessionId: String,
    val generation: Int,
    val startedAtMs: Long,
    val events: List<VodTraceEvent>,
) {
    val totalDurationMs: Long
        get() = (events.maxOfOrNull { it.timestampMs } ?: startedAtMs) - startedAtMs

    val outcomeSummary: String
        get() {
            val dFailure = events.lastOrNull {
                it.stage == VodTraceStage.D && !it.errorClass.isNullOrBlank() && it.errorClass != "none" && it.errorClass != "ok"
            }
            if (dFailure != null) return dFailure.errorClass ?: "failed"
            val terminalFailure = events.lastOrNull {
                it.droppedReason in TERMINAL_FAILURE_REASONS ||
                    (it.stage == VodTraceStage.D && it.droppedReason == "playback_fatal")
            }
            if (terminalFailure != null) {
                return terminalFailure.droppedReason ?: "failed"
            }
            val success = events.lastOrNull {
                (it.stage == VodTraceStage.D && (it.httpCode in 200..299 || it.errorClass == "ok")) ||
                    it.droppedReason == "first_frame" ||
                    it.droppedReason == "winner"
            }
            return if (success != null) "ok" else "running"
        }

    val winningSiteKey: String
        get() = events.lastOrNull {
            it.droppedReason == "winner" ||
                (it.stage == VodTraceStage.C && it.errorClass == "ok") ||
                (it.stage == VodTraceStage.D && (it.httpCode in 200..299 || it.errorClass == "ok" || it.droppedReason == "first_frame"))
        }?.siteKey
            ?.takeIf { it.isNotBlank() }
            ?: "-"

    companion object {
        private val TERMINAL_FAILURE_REASONS = setOf(
            "metadata_empty",
            "metadata_failed",
            "playback_fatal",
            "playback_error",
            "no_playable_source",
        )
    }
}
