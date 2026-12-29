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

    /**
     * 结束指定会话的活跃归属并将其封口；仅当它仍是当前活跃会话时清空活跃指针。
     * 封口后任何迟到事件都不得再追加进该会话，仅旧会话自身的 release 注入在封口前写入。
     * 旧会话的迟到 release 不得误关之后开启的新会话。
     */
    fun endSession(sessionId: String?): Unit = synchronized(lock) {
        val resolvedId = sessionId?.let(::safeSessionId) ?: return
        sessions.firstOrNull { it.sessionId == resolvedId }?.sealed = true
        if (activeSessionId == resolvedId) {
            activeSessionId = null
        }
    }

    fun clear() = synchronized(lock) {
        sessions.clear()
        totalEvents = 0
        activeSessionId = null
    }

    /**
     * 写入一条白名单事件。必须显式给出会话标识；缺少或不存在时直接丢弃，
     * 严禁回落到全局活跃会话，同时防止任意输入撑大内存。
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
        count: Int? = null,
        matchedCount: Int? = null,
        cacheHit: Boolean? = null,
        cdnHash: String? = null,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            val resolvedId = sessionId?.let(::safeSessionId) ?: return
            val session = sessions.firstOrNull { it.sessionId == resolvedId } ?: return
            if (session.sealed) return
            val safeDroppedReason = safeCode(droppedReason)
            if (safeDroppedReason == "host_stopped") {
                if (session.hostStoppedRecorded) return
                session.hostStoppedRecorded = true
            }
            // 单会话首帧只允许记账一次，避免 Seek / Surface 重建时重复 first_frame 挤爆事件窗口。
            if (stage == VodTraceStage.D && safeDroppedReason == "first_frame") {
                if (session.firstFrameRecorded) return
                session.firstFrameRecorded = true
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
                count = count?.coerceAtLeast(0),
                matchedCount = matchedCount?.coerceAtLeast(0),
                cacheHit = cacheHit,
                cdnHash = safeCdnHash(cdnHash),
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
        siteKey: String? = null,
    ) {
        record(
            stage = stage,
            sessionId = sessionId,
            generation = generation,
            siteKey = siteKey ?: hostClass,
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

    /** 注册当前会话的缓存统计活跃世代；允许同会话递增世代并保留累计字节，旧世代迟到回调将被丢弃。 */
    fun registerCacheMetricsGeneration(sessionId: String, generation: Int) {
        val safeId = safeSessionId(sessionId) ?: return
        val safeGen = generation.coerceAtLeast(0)
        synchronized(lock) {
            val session = sessions.firstOrNull { it.sessionId == safeId } ?: return
            if (safeGen > session.currentGeneration) {
                session.currentGeneration = safeGen
            }
        }
    }

    /**
     * 按 `(sessionId, generation)` 强校验累加磁盘命中与媒体网络字节；
     * 严禁回退写入全局活跃会话，旧世代迟到回调直接丢弃。
     */
    fun recordCacheBytes(
        sessionId: String,
        generation: Int,
        cachedBytesDelta: Long = 0L,
        networkMediaBytesDelta: Long = 0L,
    ) {
        if (cachedBytesDelta <= 0L && networkMediaBytesDelta <= 0L) return
        val safeId = safeSessionId(sessionId) ?: return
        val safeGen = generation.coerceAtLeast(0)
        synchronized(lock) {
            val session = sessions.firstOrNull { it.sessionId == safeId } ?: return
            if (session.sealed) return
            if (session.currentGeneration != safeGen) return
            if (cachedBytesDelta > 0L) session.cachedBytes += cachedBytesDelta
            if (networkMediaBytesDelta > 0L) session.networkMediaBytes += networkMediaBytesDelta
        }
    }

    /** 记录 `CacheDataSource.EventListener.onCacheIgnored`（与 `fallbackUsed` 分开记账）。 */
    fun recordCacheIgnored(
        sessionId: String,
        generation: Int,
        isUnsetLength: Boolean,
    ) {
        val safeId = safeSessionId(sessionId) ?: return
        val safeGen = generation.coerceAtLeast(0)
        synchronized(lock) {
            val session = sessions.firstOrNull { it.sessionId == safeId } ?: return
            if (session.sealed) return
            if (session.currentGeneration != safeGen) return
            session.cacheIgnoredCount += 1
            if (isUnsetLength) {
                session.cacheIgnoredUnsetLengthCount += 1
            } else {
                session.cacheIgnoredErrorCount += 1
            }
        }
    }

    /** 记录 `VodCacheFallbackPolicy` 实际切换纯在线流，标记本次会话统计不完整。 */
    fun recordCacheFallbackUsed(sessionId: String, generation: Int) {
        val safeId = safeSessionId(sessionId) ?: return
        val safeGen = generation.coerceAtLeast(0)
        synchronized(lock) {
            val session = sessions.firstOrNull { it.sessionId == safeId } ?: return
            if (session.sealed) return
            if (session.currentGeneration != safeGen) return
            session.fallbackUsed = true
        }
    }

    fun snapshot(): List<VodTraceSessionSnapshot> = synchronized(lock) {
        sessions.map { session ->
            VodTraceSessionSnapshot(
                sessionId = session.sessionId,
                generation = session.currentGeneration,
                startedAtMs = session.startedAtMs,
                events = session.events.toList(),
                cacheMetrics = VodCacheSessionMetrics(
                    cachedBytes = session.cachedBytes,
                    networkMediaBytes = session.networkMediaBytes,
                    cacheIgnoredCount = session.cacheIgnoredCount,
                    cacheIgnoredUnsetLengthCount = session.cacheIgnoredUnsetLengthCount,
                    cacheIgnoredErrorCount = session.cacheIgnoredErrorCount,
                    fallbackUsed = session.fallbackUsed,
                ),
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
            session.cacheMetrics.formatSummaryLine()?.let { line ->
                builder.append("  ").append(line).append('\n')
            }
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
                appendField(builder, "count", event.count?.toString())
                appendField(builder, "matched", event.matchedCount?.toString())
                appendField(builder, "cacheHit", event.cacheHit?.toString())
                appendField(builder, "cdnHash", event.cdnHash)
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

    private fun safeCdnHash(raw: String?): String? {
        val value = raw?.trim()?.lowercase(java.util.Locale.US) ?: return null
        return value.takeIf { cdnHashRegex.matches(it) }
    }

    /** 将媒体 CDN 主机名脱敏为 8 位小写 SHA-256 短哈希，禁止输出原始域名。 */
    fun hashCdnHost(host: String?): String? {
        val normalized = host?.trim()?.lowercase(java.util.Locale.US)?.takeIf { it.isNotEmpty() } ?: return null
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        return buildString(8) {
            for (i in 0 until 4) {
                val b = digest[i].toInt() and 0xff
                append(HEX_CHARS[b ushr 4])
                append(HEX_CHARS[b and 0x0f])
            }
        }
    }

    private const val HEX_CHARS = "0123456789abcdef"
    private val cdnHashRegex = Regex("^[0-9a-f]{8}$")

    private val displayValueRegex = Regex("^[A-Za-z0-9_:-]{1,64}$")

    private data class TraceSession(
        val sessionId: String,
        val generation: Int,
        val startedAtMs: Long,
        var currentGeneration: Int = generation,
        val events: ArrayDeque<VodTraceEvent> = ArrayDeque(),
        var hostStoppedRecorded: Boolean = false,
        var firstFrameRecorded: Boolean = false,
        var cachedBytes: Long = 0L,
        var networkMediaBytes: Long = 0L,
        var cacheIgnoredCount: Int = 0,
        var cacheIgnoredUnsetLengthCount: Int = 0,
        var cacheIgnoredErrorCount: Int = 0,
        var fallbackUsed: Boolean = false,
        var sealed: Boolean = false,
    )
}

/** 单次播放会话的脱敏媒体缓存命中率指标（纯内存，不含 URL / 域名 / Header）。 */
data class VodCacheSessionMetrics(
    val cachedBytes: Long = 0L,
    val networkMediaBytes: Long = 0L,
    val cacheIgnoredCount: Int = 0,
    val cacheIgnoredUnsetLengthCount: Int = 0,
    val cacheIgnoredErrorCount: Int = 0,
    val fallbackUsed: Boolean = false,
) {
    val totalMediaBytes: Long
        get() = cachedBytes + networkMediaBytes

    val hasAnyActivity: Boolean
        get() = totalMediaBytes > 0L || cacheIgnoredCount > 0 || fallbackUsed

    /** 降级绕过 CacheDataSource 后统计不完整，返回 null（诊断展示为 "—"）。 */
    val hitRatePercent: Int?
        get() {
            if (fallbackUsed) return null
            val total = totalMediaBytes
            if (total <= 0L) return null
            return ((cachedBytes.toDouble() / total.toDouble()) * 100.0).toInt().coerceIn(0, 100)
        }

    fun formatSummaryLine(): String? {
        if (!hasAnyActivity) return null
        val rateText = hitRatePercent?.let { "$it%" } ?: "—"
        return buildString {
            append("缓存命中率 ").append(rateText)
            if (fallbackUsed) append("（已降级在线）")
            append(" · 磁盘 ").append(formatCompactBytes(cachedBytes))
            append(" · 网络 ").append(formatCompactBytes(networkMediaBytes))
            if (cacheIgnoredCount > 0) {
                append(" · 忽略 ").append(cacheIgnoredCount)
            }
        }
    }

    companion object {
        fun formatCompactBytes(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
                safe >= 1024L -> String.format(java.util.Locale.US, "%.1f KB", safe / 1024.0)
                else -> "${safe} B"
            }
        }
    }
}

/** 请求发起时捕获的会话归属，供底层控制面客户端写回原会话，禁止隐式落入全局活跃会话。 */
data class VodTraceContext(
    val sessionId: String? = null,
    val generation: Int? = null,
)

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
    val count: Int? = null,
    val matchedCount: Int? = null,
    val cacheHit: Boolean? = null,
    val cdnHash: String? = null,
)

data class VodTraceSessionSnapshot(
    val sessionId: String,
    val generation: Int,
    val startedAtMs: Long,
    val events: List<VodTraceEvent>,
    val cacheMetrics: VodCacheSessionMetrics = VodCacheSessionMetrics(),
) {
    val totalDurationMs: Long
        get() = (events.maxOfOrNull { it.timestampMs } ?: startedAtMs) - startedAtMs

    val outcomeSummary: String
        get() {
            val explicitTerminal = events.lastOrNull {
                it.droppedReason == "terminal_failure" && !it.errorClass.isNullOrBlank()
            }
            if (explicitTerminal != null) return explicitTerminal.errorClass ?: "failed"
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
            if (success != null) return "ok"
            if (events.any { it.droppedReason == "session_released" }) return "stopped"
            return "running"
        }

    val winningSiteKey: String
        get() {
            if (outcomeSummary != "ok") return "-"
            val firstFrameWinner = events.lastOrNull {
                it.stage == VodTraceStage.D &&
                    it.droppedReason == "first_frame" &&
                    !it.siteKey.isNullOrBlank()
            }
            if (firstFrameWinner != null) return firstFrameWinner.siteKey!!
            val confirmedWinner = events.lastOrNull {
                it.stage == VodTraceStage.D &&
                    it.errorClass == "ok" &&
                    it.droppedReason == null &&
                    !it.siteKey.isNullOrBlank()
            }
            return confirmedWinner?.siteKey ?: "-"
        }

    companion object {
        private val TERMINAL_FAILURE_REASONS = setOf(
            "metadata_empty",
            "metadata_failed",
            "playback_fatal",
            "playback_error",
            "no_playable_source",
            "terminal_failure",
            "blocked",
        )
    }
}
