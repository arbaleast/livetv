package com.livetv.android.domain.vod

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * 纯本地来源质量统计库：内存聚合 + 应用私有目录下的 schema 化快照。
 *
 * 只保存 [VodQualityKey] 白名单 token、数值与白名单 MIME，不保存签名 URL、Token、
 * Cookie、请求头、完整 query 或 IP。读取时按 schema 版本隔离并逐条拒绝脏字段；
 * 半衰期衰减、LRU 容量与最小样本由委托的内存库统一实现。
 */
class FileVodSourceQualityStore(
    private val file: File,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    halfLifeMs: Long = InMemoryVodSourceQualityStore.DEFAULT_HALF_LIFE_MS,
    override val minSamples: Int = InMemoryVodSourceQualityStore.DEFAULT_MIN_SAMPLES,
    maxEntries: Int = InMemoryVodSourceQualityStore.DEFAULT_MAX_ENTRIES,
    schemaVersion: Int = VodSourceQualitySnapshotCodec.CURRENT_SCHEMA_VERSION,
) : VodSourceQualityStore {

    private val activeSchemaVersion: Int = schemaVersion

    private val delegate = InMemoryVodSourceQualityStore(
        clockMs = clockMs,
        halfLifeMs = halfLifeMs,
        minSamples = minSamples,
        maxEntries = maxEntries,
        schemaVersion = schemaVersion,
    )

    @Volatile
    private var dirtyReadRejected = false

    init {
        require(schemaVersion > 0) { "schemaVersion must be positive" }
        loadFromDisk(schemaVersion)
    }

    override fun get(key: VodQualityKey): VodSourceQualityStats? = delegate.get(key)

    @Synchronized
    override fun record(observation: VodQualityObservation) {
        delegate.record(observation)
        persist()
    }

    @Synchronized
    override fun remove(key: VodQualityKey) {
        delegate.remove(key)
        persist()
    }

    @Synchronized
    override fun clear() {
        delegate.clear()
        persist()
    }

    override fun snapshot(): VodSourceQualitySnapshot = delegate.snapshot()

    @Synchronized
    override fun restore(snapshot: VodSourceQualitySnapshot): Boolean {
        val clean = sanitize(snapshot)
        val restored = delegate.restore(clean)
        if (restored) persist()
        return restored
    }

    /** 供运维诊断：最近一次磁盘读取是否因脏字段/版本不符被拒绝。 */
    fun lastDirtyReadRejected(): Boolean = dirtyReadRejected

    private fun loadFromDisk(expectedSchema: Int) {
        val raw = try {
            if (file.exists()) file.readText(Charsets.UTF_8) else null
        } catch (_: IOException) {
            null
        } ?: return
        val decoded = VodSourceQualitySnapshotCodec.decode(raw, expectedSchema)
        if (decoded.schemaVersion != expectedSchema) {
            dirtyReadRejected = true
            delegate.clear()
            return
        }
        val clean = sanitize(decoded)
        if (clean.entries.size != decoded.entries.size) dirtyReadRejected = true
        delegate.restore(clean)
    }

    private fun sanitize(snapshot: VodSourceQualitySnapshot): VodSourceQualitySnapshot {
        if (snapshot.schemaVersion != activeSchemaVersion) {
            return VodSourceQualitySnapshot(schemaVersion = snapshot.schemaVersion)
        }
        val clean = snapshot.entries.filterNot(::isDirty)
        return snapshot.copy(entries = clean.take(MAX_RESTORE_ENTRIES))
    }

    private fun isDirty(stats: VodSourceQualityStats): Boolean {
        val tokens = listOfNotNull(
            stats.key.siteKey,
            stats.key.providerId,
            stats.key.bucket,
            stats.mimeType,
        )
        return tokens.any { token ->
            token.isBlank() ||
                token.length > 128 ||
                token.contains("://") ||
                token.contains('?') ||
                token.contains('&') ||
                token.contains('=') ||
                token.contains(' ') ||
                token.contains("token", ignoreCase = true) ||
                token.contains("secret", ignoreCase = true) ||
                token.contains("sign", ignoreCase = true) ||
                isBareIpLiteral(token)
        }
    }

    private fun isBareIpLiteral(token: String): Boolean {
        if (IPV4_LITERAL.matches(token)) return true
        return token.contains(':') && IPV6_LITERAL.matches(token)
    }

    private fun persist() {
        val dir = file.absoluteFile.parentFile ?: return
        val temp = File(dir, "${file.name}.tmp")
        try {
            dir.mkdirs()
            val payload = VodSourceQualitySnapshotCodec.encode(delegate.snapshot())
                .toByteArray(Charsets.UTF_8)
            FileOutputStream(temp).use { output ->
                output.write(payload)
                output.flush()
                output.fd.sync()
            }
            if (!temp.renameTo(file)) {
                if (file.exists() && !file.delete()) throw IOException("cannot replace quality snapshot")
                if (!temp.renameTo(file)) throw IOException("cannot publish quality snapshot")
            }
        } catch (_: IOException) {
            temp.delete()
            // 落盘失败不影响内存统计；下次启动按缺失快照处理。
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private companion object {
        const val MAX_RESTORE_ENTRIES: Int = 256
        val IPV4_LITERAL = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
        val IPV6_LITERAL = Regex("^[0-9A-Fa-f:]+$")
    }
}
