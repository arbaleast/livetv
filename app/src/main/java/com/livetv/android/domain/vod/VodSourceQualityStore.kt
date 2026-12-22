package com.livetv.android.domain.vod

import java.util.Locale
import kotlin.math.pow
import kotlin.math.roundToLong

/** 质量统计的站点/来源维度；`bucket` 只用于同来源的不同编码桶，不绑定作品或 URL。 */
data class VodQualityKey(
    val siteKey: String,
    val providerId: String,
    val bucket: String? = null,
) {
    init {
        require(isSafeQualityToken(siteKey)) { "unsafe quality siteKey" }
        require(isSafeQualityToken(providerId)) { "unsafe quality providerId" }
        require(bucket == null || isSafeQualityToken(bucket)) { "unsafe quality bucket" }
    }
}

/** 播放结果。网络故障、单次超时、用户取消/切集不进入健康统计。 */
enum class VodQualityOutcome {
    SUCCESS,
    FAILURE,
    CONTROL_PLANE,
    NETWORK_UNAVAILABLE,
    TIMEOUT,
    USER_CANCELLED,
    USER_SWITCHED_EPISODE,
}

/** 一次可审计的观测输入；所有明文 URL、query 与凭据字段均不在契约内。 */
data class VodQualityObservation(
    val key: VodQualityKey,
    val outcome: VodQualityOutcome,
    val resolveLatencyMs: Long? = null,
    val playlistLatencyMs: Long? = null,
    val ttfbMs: Long? = null,
    val ttffMs: Long? = null,
    val videoWidth: Int? = null,
    val videoHeight: Int? = null,
    val bitrateBps: Int? = null,
    val mimeType: String? = null,
    val rebufferCount: Int = 0,
    val playedMs: Long = 0L,
) {
    init {
        require(resolveLatencyMs == null || resolveLatencyMs >= 0L) { "resolve latency must not be negative" }
        require(playlistLatencyMs == null || playlistLatencyMs >= 0L) { "playlist latency must not be negative" }
        require(ttfbMs == null || ttfbMs >= 0L) { "ttfb must not be negative" }
        require(ttffMs == null || ttffMs >= 0L) { "ttff must not be negative" }
        require(videoWidth == null || videoWidth >= 0) { "video width must not be negative" }
        require(videoHeight == null || videoHeight >= 0) { "video height must not be negative" }
        require(bitrateBps == null || bitrateBps >= 0) { "bitrate must not be negative" }
        require(rebufferCount >= 0) { "rebufferCount must not be negative" }
        require(playedMs >= 0L) { "playedMs must not be negative" }
        require(mimeType == null || isSafeMimeType(mimeType)) { "unsafe mimeType" }
    }
}

/**
 * 按时间衰减后的来源统计快照。
 *
 * `playAttempts` 等计数为当前有效值，不是永久累计值；`sampleCount` 是成功播放的
 * 质量样本数，供选择器判断历史是否达到 `minSamples`。TTFB 与 TTFF 分开保存。
 */
data class VodSourceQualityStats(
    val key: VodQualityKey,
    val resolveLatencyMs: Long? = null,
    val playlistLatencyMs: Long? = null,
    val ttfbMs: Long? = null,
    val ttffMs: Long? = null,
    val videoWidth: Int? = null,
    val videoHeight: Int? = null,
    val bitrateBps: Int? = null,
    val mimeType: String? = null,
    val playAttempts: Int = 0,
    val playSuccesses: Int = 0,
    val rebufferCount: Int = 0,
    val totalPlayMs: Long = 0L,
    val sampleCount: Int = 0,
    val lastUpdatedMs: Long = 0L,
    val successRate: Double = if (playAttempts > 0) {
        playSuccesses.toDouble() / playAttempts
    } else {
        0.0
    },
    val rebufferRatePerMinute: Double = if (totalPlayMs > 0L) {
        rebufferCount * 60_000.0 / totalPlayMs
    } else {
        0.0
    },
) {
    init {
        require(playAttempts >= 0 && playSuccesses in 0..playAttempts) { "invalid success counters" }
        require(rebufferCount >= 0 && totalPlayMs >= 0L) { "invalid playback counters" }
        require(sampleCount >= 0) { "invalid sample count" }
        require(successRate in 0.0..1.0) { "successRate out of range" }
        require(rebufferRatePerMinute >= 0.0) { "rebufferRatePerMinute must not be negative" }
        require(mimeType == null || isSafeMimeType(mimeType)) { "unsafe mimeType" }
    }
}

data class VodSourceQualitySnapshot(
    val schemaVersion: Int,
    val entries: List<VodSourceQualityStats> = emptyList(),
    val capturedAtMs: Long = 0L,
) {
    init {
        require(schemaVersion >= 0) { "schemaVersion must not be negative" }
        require(capturedAtMs >= 0L) { "capturedAtMs must not be negative" }
        require(entries.all { it.key.siteKey.isNotBlank() && it.key.providerId.isNotBlank() }) {
            "invalid snapshot key"
        }
    }
}

interface VodSourceQualityStore {
    val minSamples: Int
    fun get(key: VodQualityKey): VodSourceQualityStats?
    fun record(observation: VodQualityObservation)
    fun remove(key: VodQualityKey)
    fun clear()
    fun snapshot(): VodSourceQualitySnapshot
    fun restore(snapshot: VodSourceQualitySnapshot): Boolean
}

/**
 * 纯内存来源质量统计库。
 *
 * 计数以半衰期衰减，延迟/分辨率使用带权指数平滑；取数会更新访问顺序，容量超限时淘汰
 * 最久未访问的 key。统计键与 MIME 字段经过白名单校验，禁止 URL/query/凭据进入。
 */
class InMemoryVodSourceQualityStore(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val halfLifeMs: Long = DEFAULT_HALF_LIFE_MS,
    override val minSamples: Int = DEFAULT_MIN_SAMPLES,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val schemaVersion: Int = VodSourceQualitySnapshotCodec.CURRENT_SCHEMA_VERSION,
) : VodSourceQualityStore {
    init {
        require(halfLifeMs > 0L) { "halfLifeMs must be positive" }
        require(minSamples > 0) { "minSamples must be positive" }
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(schemaVersion > 0) { "schemaVersion must be positive" }
    }

    private data class Stored(
        var resolveLatencyMs: Long? = null,
        var playlistLatencyMs: Long? = null,
        var ttfbMs: Long? = null,
        var ttffMs: Long? = null,
        var videoWidth: Int? = null,
        var videoHeight: Int? = null,
        var bitrateBps: Int? = null,
        var mimeType: String? = null,
        var attempts: Double = 0.0,
        var successes: Double = 0.0,
        var qualitySamples: Double = 0.0,
        var rebuffers: Double = 0.0,
        var totalPlayMs: Double = 0.0,
        var lastUpdatedMs: Long = 0L,
        var lastDecayMs: Long = 0L,
    )

    private val entries = LinkedHashMap<VodQualityKey, Stored>(16, 0.75f, true)

    @Synchronized
    override fun get(key: VodQualityKey): VodSourceQualityStats? {
        val stored = entries[key] ?: return null
        decay(stored, clockMs())
        return stored.toStats(key)
    }

    @Synchronized
    override fun record(observation: VodQualityObservation) {
        val now = clockMs()
        if (observation.outcome.isPolluting() && entries[observation.key] == null) return
        val stored = entries[observation.key] ?: Stored().also {
            it.lastDecayMs = now
            entries[observation.key] = it
        }
        decay(stored, now)
        trimCapacity()

        if (observation.outcome.isPolluting()) {
            return
        }

        val oldAttemptWeight = stored.attempts
        val oldQualityWeight = stored.qualitySamples
        when (observation.outcome) {
            VodQualityOutcome.CONTROL_PLANE -> {
                // 控制面观测只记录解析/清单耗时，不计播放尝试、不计实际首帧、不计播放成功。
                stored.resolveLatencyMs = ewmaLong(
                    stored.resolveLatencyMs,
                    observation.resolveLatencyMs,
                    oldAttemptWeight,
                )
                stored.playlistLatencyMs = ewmaLong(
                    stored.playlistLatencyMs,
                    observation.playlistLatencyMs,
                    oldAttemptWeight,
                )
                stored.lastUpdatedMs = now
                return
            }
            VodQualityOutcome.SUCCESS -> {
                stored.attempts += 1.0
                stored.successes += 1.0
                if (observation.ttffMs != null ||
                    observation.videoWidth != null ||
                    observation.videoHeight != null ||
                    observation.bitrateBps != null
                ) {
                    stored.qualitySamples += 1.0
                }
            }
            VodQualityOutcome.FAILURE -> stored.attempts += 1.0
            else -> return
        }
        stored.rebuffers += observation.rebufferCount.toDouble()
        stored.totalPlayMs += observation.playedMs.toDouble()
        stored.resolveLatencyMs = ewmaLong(stored.resolveLatencyMs, observation.resolveLatencyMs, oldAttemptWeight)
        stored.playlistLatencyMs = ewmaLong(stored.playlistLatencyMs, observation.playlistLatencyMs, oldAttemptWeight)
        stored.ttfbMs = ewmaLong(stored.ttfbMs, observation.ttfbMs, oldAttemptWeight)
        stored.ttffMs = ewmaLong(stored.ttffMs, observation.ttffMs, oldQualityWeight)
        stored.videoWidth = ewmaInt(stored.videoWidth, observation.videoWidth, oldQualityWeight)
        stored.videoHeight = ewmaInt(stored.videoHeight, observation.videoHeight, oldQualityWeight)
        stored.bitrateBps = ewmaInt(stored.bitrateBps, observation.bitrateBps, oldQualityWeight)
        observation.mimeType?.let { stored.mimeType = it }
        stored.lastUpdatedMs = now
    }

    @Synchronized
    override fun remove(key: VodQualityKey) {
        entries.remove(key)
    }

    @Synchronized
    override fun clear() {
        entries.clear()
    }

    @Synchronized
    override fun snapshot(): VodSourceQualitySnapshot {
        val now = clockMs()
        val snapshotEntries = entries.map { (key, stored) ->
            decay(stored, now)
            stored.toStats(key)
        }
        return VodSourceQualitySnapshot(
            schemaVersion = schemaVersion,
            entries = snapshotEntries,
            capturedAtMs = now,
        )
    }

    @Synchronized
    override fun restore(snapshot: VodSourceQualitySnapshot): Boolean {
        entries.clear()
        if (snapshot.schemaVersion != schemaVersion) return false
        val restored = snapshot.entries.take(maxEntries)
        restored.forEach { stats ->
            val stored = Stored(
                resolveLatencyMs = stats.resolveLatencyMs,
                playlistLatencyMs = stats.playlistLatencyMs,
                ttfbMs = stats.ttfbMs,
                ttffMs = stats.ttffMs,
                videoWidth = stats.videoWidth,
                videoHeight = stats.videoHeight,
                bitrateBps = stats.bitrateBps,
                mimeType = stats.mimeType,
                attempts = stats.playAttempts.toDouble(),
                successes = stats.playSuccesses.toDouble(),
                qualitySamples = stats.sampleCount.toDouble(),
                rebuffers = stats.rebufferCount.toDouble(),
                totalPlayMs = stats.totalPlayMs.toDouble(),
                lastUpdatedMs = snapshot.capturedAtMs.coerceAtLeast(stats.lastUpdatedMs),
                lastDecayMs = snapshot.capturedAtMs.coerceAtLeast(stats.lastUpdatedMs),
            )
            entries[stats.key] = stored
        }
        return true
    }

    @Synchronized
    internal fun trackedKeyCount(): Int = entries.size

    private fun decay(stored: Stored, nowMs: Long) {
        val elapsed = (nowMs - stored.lastDecayMs).coerceAtLeast(0L)
        if (elapsed == 0L) return
        val factor = 0.5.pow(elapsed.toDouble() / halfLifeMs.toDouble())
        stored.attempts *= factor
        stored.successes *= factor
        stored.qualitySamples *= factor
        stored.rebuffers *= factor
        stored.totalPlayMs *= factor
        stored.lastDecayMs = nowMs
    }

    private fun trimCapacity() {
        while (entries.size > maxEntries) {
            val first = entries.keys.firstOrNull() ?: break
            entries.remove(first)
        }
    }

    private fun Stored.toStats(key: VodQualityKey): VodSourceQualityStats {
        val attemptValue = attempts.coerceAtLeast(0.0)
        val successValue = successes.coerceIn(0.0, attemptValue)
        val attemptsInt = attemptValue.toInt()
        val successesInt = successValue.toInt()
        val rebuffersInt = rebuffers.coerceAtLeast(0.0).toInt()
        val playMs = totalPlayMs.coerceAtLeast(0.0).toLong()
        return VodSourceQualityStats(
            key = key,
            resolveLatencyMs = resolveLatencyMs,
            playlistLatencyMs = playlistLatencyMs,
            ttfbMs = ttfbMs,
            ttffMs = ttffMs,
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            bitrateBps = bitrateBps,
            mimeType = mimeType,
            playAttempts = attemptsInt,
            playSuccesses = successesInt,
            rebufferCount = rebuffersInt,
            totalPlayMs = playMs,
            sampleCount = qualitySamples.coerceAtLeast(0.0).toInt(),
            lastUpdatedMs = lastUpdatedMs,
            successRate = if (attemptValue > 0.0) {
                (successValue / attemptValue).coerceIn(0.0, 1.0)
            } else {
                0.0
            },
            rebufferRatePerMinute = if (totalPlayMs > 0.0) {
                (rebuffers.coerceAtLeast(0.0) * 60_000.0 / totalPlayMs).coerceAtLeast(0.0)
            } else {
                0.0
            },
        )
    }

    companion object {
        const val DEFAULT_HALF_LIFE_MS: Long = 86_400_000L
        const val DEFAULT_MIN_SAMPLES: Int = 3
        const val DEFAULT_MAX_ENTRIES: Int = 256

        private fun ewmaLong(old: Long?, newValue: Long?, previousWeight: Double): Long? {
            if (newValue == null) return old
            if (old == null) return newValue
            val weight = previousWeight.coerceAtLeast(0.0)
            return ((old * weight + newValue) / (weight + 1.0)).roundToLong()
        }

        private fun ewmaInt(old: Int?, newValue: Int?, previousWeight: Double): Int? {
            if (newValue == null) return old
            if (old == null) return newValue
            val weight = previousWeight.coerceAtLeast(0.0)
            return ((old * weight + newValue) / (weight + 1.0)).roundToLong().toInt()
        }
    }
}

/** 质量快照的纯文本编解码；旧 schema 解码为空状态，字段中的 URL/query/凭据按非法处理。 */
object VodSourceQualitySnapshotCodec {
    const val CURRENT_SCHEMA_VERSION: Int = 1
    private const val MAGIC = "VOD_SOURCE_QUALITY"
    private const val ENTRY = "E"

    fun encode(snapshot: VodSourceQualitySnapshot): String = buildString {
        append(MAGIC).append('|')
        append(snapshot.schemaVersion).append('|')
        append(snapshot.capturedAtMs).append('\n')
        snapshot.entries.forEach { stats ->
            append(ENTRY).append('|')
            append(stats.key.siteKey).append('|')
            append(stats.key.providerId).append('|')
            append(stats.key.bucket ?: "-").append('|')
            append(stats.resolveLatencyMs?.toString() ?: "-").append('|')
            append(stats.playlistLatencyMs?.toString() ?: "-").append('|')
            append(stats.ttfbMs?.toString() ?: "-").append('|')
            append(stats.ttffMs?.toString() ?: "-").append('|')
            append(stats.videoWidth?.toString() ?: "-").append('|')
            append(stats.videoHeight?.toString() ?: "-").append('|')
            append(stats.bitrateBps?.toString() ?: "-").append('|')
            append(stats.mimeType ?: "-").append('|')
            append(stats.playAttempts).append('|')
            append(stats.playSuccesses).append('|')
            append(stats.rebufferCount).append('|')
            append(stats.totalPlayMs).append('|')
            append(stats.sampleCount).append('|')
            append(stats.lastUpdatedMs).append('|')
            append(stats.successRate).append('|')
            append(stats.rebufferRatePerMinute).append('\n')
        }
    }

    fun decode(
        raw: String,
        currentSchemaVersion: Int = CURRENT_SCHEMA_VERSION,
    ): VodSourceQualitySnapshot {
        val lines = raw.trim().lines().filter { it.isNotEmpty() }
        if (lines.isEmpty()) return empty(currentSchemaVersion)
        val header = lines.first().split('|')
        if (header.size != 3 || header[0] != MAGIC) return empty(currentSchemaVersion)
        val version = header[1].toIntOrNull() ?: return empty(currentSchemaVersion)
        val capturedAtMs = header[2].toLongOrNull() ?: return empty(currentSchemaVersion)
        if (version != currentSchemaVersion || capturedAtMs < 0L) return empty(currentSchemaVersion)

        val entries = mutableListOf<VodSourceQualityStats>()
        for (line in lines.drop(1)) {
            val fields = line.split('|')
            if (fields.size != 20 || fields[0] != ENTRY) return empty(currentSchemaVersion)
            val stats = runCatching {
                VodSourceQualityStats(
                    key = VodQualityKey(
                        siteKey = fields[1],
                        providerId = fields[2],
                        bucket = fields[3].takeUnless { it == "-" },
                    ),
                    resolveLatencyMs = fields[4].parseNullableLong(),
                    playlistLatencyMs = fields[5].parseNullableLong(),
                    ttfbMs = fields[6].parseNullableLong(),
                    ttffMs = fields[7].parseNullableLong(),
                    videoWidth = fields[8].parseNullableInt(),
                    videoHeight = fields[9].parseNullableInt(),
                    bitrateBps = fields[10].parseNullableInt(),
                    mimeType = fields[11].takeUnless { it == "-" },
                    playAttempts = fields[12].toIntOrNull() ?: return@runCatching null,
                    playSuccesses = fields[13].toIntOrNull() ?: return@runCatching null,
                    rebufferCount = fields[14].toIntOrNull() ?: return@runCatching null,
                    totalPlayMs = fields[15].toLongOrNull() ?: return@runCatching null,
                    sampleCount = fields[16].toIntOrNull() ?: return@runCatching null,
                    lastUpdatedMs = fields[17].toLongOrNull() ?: return@runCatching null,
                    successRate = fields[18].toDoubleOrNull() ?: return@runCatching null,
                    rebufferRatePerMinute = fields[19].toDoubleOrNull() ?: return@runCatching null,
                )
            }.getOrNull() ?: return empty(currentSchemaVersion)
            entries += stats
        }
        return VodSourceQualitySnapshot(
            schemaVersion = version,
            entries = entries,
            capturedAtMs = capturedAtMs,
        )
    }

    private fun empty(currentSchemaVersion: Int): VodSourceQualitySnapshot =
        VodSourceQualitySnapshot(schemaVersion = currentSchemaVersion)

    private fun String.parseNullableLong(): Long? =
        if (this == "-") null else requireNotNull(toLongOrNull())

    private fun String.parseNullableInt(): Int? =
        if (this == "-") null else requireNotNull(toIntOrNull())
}

private fun VodQualityOutcome.isPolluting(): Boolean = when (this) {
    VodQualityOutcome.NETWORK_UNAVAILABLE,
    VodQualityOutcome.TIMEOUT,
    VodQualityOutcome.USER_CANCELLED,
    VodQualityOutcome.USER_SWITCHED_EPISODE,
    -> true
    VodQualityOutcome.SUCCESS,
    VodQualityOutcome.CONTROL_PLANE,
    VodQualityOutcome.FAILURE,
    -> false
}

private val SAFE_QUALITY_TOKEN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
private val IPV4_LITERAL = Regex("(?:\\d{1,3}\\.){3}\\d{1,3}")
private val SAFE_MIME_TYPE = Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")

private fun isSafeQualityToken(value: String): Boolean {
    if (value.isEmpty() || value.length > 64) return false
    if (value.equals("localhost", ignoreCase = true)) return false
    if (IPV4_LITERAL.matches(value)) return false
    return SAFE_QUALITY_TOKEN.matches(value)
}

private fun isSafeMimeType(value: String): Boolean =
    SAFE_MIME_TYPE.matches(value) && !value.contains("://", ignoreCase = true)
