package com.livetv.android.media

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import java.io.File
import java.util.NavigableSet
import java.util.TreeSet

/** 纯 JVM 内存 Cache 替身：记录元数据下发与资源移除，供缓存包装与清理单测使用。 */
internal class TestCache(
    private val initialKeys: Set<String> = emptySet(),
    private val initialMetadata: Map<String, ContentMetadata> = emptyMap(),
    private val perKeyBytes: Long = 100L,
) : Cache {
    val keysState: MutableSet<String> = initialKeys.toMutableSet()
    val mutationsLog: MutableList<Pair<String, ContentMetadataMutations>> = mutableListOf()
    val removedKeys: MutableList<String> = mutableListOf()
    val metadataState: MutableMap<String, MutableMap<String, Any>> = initialMetadata.mapValues { (_, metadata) ->
        val map = mutableMapOf<String, Any>()
        val length = metadata.get(ContentMetadata.KEY_CONTENT_LENGTH, C_TIME_UNSET)
        if (length != C_TIME_UNSET) map[ContentMetadata.KEY_CONTENT_LENGTH] = length
        val redir = metadata.get(ContentMetadata.KEY_REDIRECTED_URI, null as String?)
        if (redir != null) map[ContentMetadata.KEY_REDIRECTED_URI] = redir
        map
    }.toMutableMap()

    override fun getUid(): Long = 1L
    override fun release() = Unit
    override fun addListener(key: String, listener: Cache.Listener): NavigableSet<CacheSpan> = TreeSet()
    override fun removeListener(key: String, listener: Cache.Listener) = Unit
    override fun getCachedSpans(key: String): NavigableSet<CacheSpan> = TreeSet()
    override fun getKeys(): MutableSet<String> = keysState.toMutableSet()

    override fun getCacheSpace(): Long = keysState.size * perKeyBytes

    override fun startReadWrite(key: String, position: Long, length: Long): CacheSpan =
        throw UnsupportedOperationException()

    override fun startReadWriteNonBlocking(key: String, position: Long, length: Long): CacheSpan =
        throw UnsupportedOperationException()

    override fun startFile(key: String, position: Long, length: Long): File =
        throw UnsupportedOperationException()

    override fun commitFile(file: File, length: Long) = Unit
    override fun releaseHoleSpan(holeSpan: CacheSpan) = Unit

    override fun removeResource(key: String) {
        removedKeys += key
        keysState -= key
        metadataState -= key
    }

    override fun removeSpan(span: CacheSpan) = Unit
    override fun isCached(key: String, position: Long, length: Long): Boolean = false
    override fun getCachedLength(key: String, position: Long, length: Long): Long = 0L
    override fun getCachedBytes(key: String, position: Long, length: Long): Long = 0L

    override fun applyContentMetadataMutations(key: String, mutations: ContentMetadataMutations) {
        mutationsLog += key to mutations
        val stored = metadataState.getOrPut(key) { mutableMapOf() }
        mutations.removedValues.forEach { stored.remove(it) }
        stored.putAll(mutations.editedValues)
    }

    override fun getContentMetadata(key: String): ContentMetadata {
        val stored = metadataState[key].orEmpty()
        return object : ContentMetadata {
            override fun get(name: String, defaultValue: ByteArray?): ByteArray? = defaultValue
            override fun get(name: String, defaultValue: String?): String? =
                stored[name] as? String ?: defaultValue
            override fun get(name: String, defaultValue: Long): Long =
                stored[name] as? Long ?: defaultValue
            override fun contains(name: String): Boolean = stored.containsKey(name)
        }
    }

    companion object {
        private const val C_TIME_UNSET = -9223372036854775807L
    }
}
