package com.livetv.android.domain.vod

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag

/** 单次起播四段 TTFF 快照（仅耗时与脱敏来源标签，不含 URL/Token/域名）。 */
data class VodTtffSnapshot(
    val clickAtMs: Long? = null,
    val pageShownAtMs: Long? = null,
    val firstCandidateAtMs: Long? = null,
    val mediaUrlResolvedAtMs: Long? = null,
    val firstFrameAtMs: Long? = null,
    val sourceLabel: String? = null,
    val cacheHit: Boolean? = null,
) {
    val stageAMs: Long? get() = diff(clickAtMs, pageShownAtMs)
    val stageBMs: Long? get() = diff(clickAtMs, firstCandidateAtMs)
    val stageCMs: Long? get() = diff(firstCandidateAtMs, mediaUrlResolvedAtMs)
    val stageDMs: Long? get() = diff(mediaUrlResolvedAtMs, firstFrameAtMs)
    val totalMs: Long? get() = diff(clickAtMs, firstFrameAtMs)

    private fun diff(from: Long?, to: Long?): Long? {
        if (from == null || to == null) return null
        return (to - from).coerceAtLeast(0L)
    }
}

/**
 * 单次起播四段 TTFF 统计（纯 Kotlin，脱敏输出到 `LTV.Vod`）：
 * - A：点击剧集 → 播放页显示；
 * - B：点击剧集 → 首个有效候选返回（附命中来源与缓存命中标记）；
 * - C：候选返回 → 媒体地址解析成功；
 * - D：媒体地址成功 → Media3 `onFirstFrameRendered`。
 *
 * 每段只记录首次值；日志只输出毫秒数与规范化展示名，严禁输出媒体 URL、Token 或域名。
 */
class VodTtffRecorder(
    private val logSink: LogSink,
    private val clockMs: () -> Long,
    private val clickAtMs: Long? = null,
) {
    private val lock = Any()
    private var pageShownAtMs: Long? = null
    private var firstCandidateAtMs: Long? = null
    private var mediaUrlResolvedAtMs: Long? = null
    private var firstFrameAtMs: Long? = null
    private var sourceLabel: String? = null
    private var cacheHit: Boolean? = null
    private var summaryLogged: Boolean = false
    private var sessionId: String? = null
    private var generation: Long = 0L

    fun bindSession(sessionId: String?, generation: Long) {
        synchronized(lock) {
            this.sessionId = sessionId
            this.generation = generation
        }
    }

    fun onPlayerPageShown(nowMs: Long = clockMs()) {
        synchronized(lock) {
            if (pageShownAtMs != null) return
            pageShownAtMs = nowMs
            val a = diff(clickAtMs, nowMs)
            logSink.i(LogTag.VOD) {
                "vod_ttff sid=${sessionId ?: "-"} gen=$generation stage=A pageShownMs=${a ?: -1L}"
            }
        }
    }

    fun onFirstCandidate(displayName: String, fromCache: Boolean, nowMs: Long = clockMs()) {
        synchronized(lock) {
            if (firstCandidateAtMs != null) return
            firstCandidateAtMs = nowMs
            sourceLabel = sanitizeLabel(displayName)
            cacheHit = fromCache
            val b = diff(clickAtMs, nowMs)
            logSink.i(LogTag.VOD) {
                "vod_ttff sid=${sessionId ?: "-"} gen=$generation stage=B firstCandidateMs=${b ?: -1L} source=${sourceLabel ?: "自动线路"} cacheHit=$fromCache"
            }
        }
    }

    fun onMediaUrlResolved(nowMs: Long = clockMs()) {
        synchronized(lock) {
            if (mediaUrlResolvedAtMs != null) return
            if (firstCandidateAtMs == null) return
            mediaUrlResolvedAtMs = nowMs
            val c = diff(firstCandidateAtMs, nowMs)
            logSink.i(LogTag.VOD) {
                "vod_ttff sid=${sessionId ?: "-"} gen=$generation stage=C mediaResolveMs=${c ?: -1L}"
            }
        }
    }

    fun onFirstFrameRendered(
        nowMs: Long = clockMs(),
        lineSwitchCount: Int = 0,
        siteSwitchCount: Int = 0,
        watchdogFired: Boolean = false,
    ) {
        synchronized(lock) {
            if (summaryLogged) return
            firstFrameAtMs = nowMs
            summaryLogged = true
            val snap = snapshotLocked()
            logSink.i(LogTag.VOD) {
                "vod_ttff sid=${sessionId ?: "-"} gen=$generation stage=D firstFrameMs=${snap.stageDMs ?: -1L} " +
                    "stageA=${snap.stageAMs ?: -1L} stageB=${snap.stageBMs ?: -1L} " +
                    "stageC=${snap.stageCMs ?: -1L} stageD=${snap.stageDMs ?: -1L} " +
                    "totalMs=${snap.totalMs ?: -1L} source=${snap.sourceLabel ?: "自动线路"} " +
                    "cacheHit=${snap.cacheHit ?: false} lineSwitches=$lineSwitchCount " +
                    "siteSwitches=$siteSwitchCount watchdog=$watchdogFired"
            }
        }
    }

    fun snapshot(): VodTtffSnapshot = synchronized(lock) { snapshotLocked() }

    private fun snapshotLocked(): VodTtffSnapshot = VodTtffSnapshot(
        clickAtMs = clickAtMs,
        pageShownAtMs = pageShownAtMs,
        firstCandidateAtMs = firstCandidateAtMs,
        mediaUrlResolvedAtMs = mediaUrlResolvedAtMs,
        firstFrameAtMs = firstFrameAtMs,
        sourceLabel = sourceLabel,
        cacheHit = cacheHit,
    )

    private fun diff(from: Long?, to: Long?): Long? {
        if (from == null || to == null) return null
        return (to - from).coerceAtLeast(0L)
    }

    private fun sanitizeLabel(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "自动线路"
        val unsafe = trimmed.contains("://") || trimmed.contains('/') || trimmed.contains('?') ||
            trimmed.contains('&') || trimmed.contains('=') || trimmed.contains("tmdb", ignoreCase = true)
        if (unsafe) return "自动线路"
        return trimmed.take(24)
    }
}
