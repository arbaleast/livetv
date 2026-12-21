package com.livetv.android.data.vod

/**
 * 海报内存 LRU（泛型，纯 JVM 可测；Android 侧以 Bitmap 实例化）。
 *
 * 容量按 [sizeOf] 的字节数累计，超过 [maxBytes] 从最久未使用的条目淘汰；
 * 单个条目本身超过上限时不入缓存，避免一张大图挤空全部缓存。线程安全。
 */
class VodPosterMemoryCache<V : Any>(
    private val maxBytes: Long,
    private val sizeOf: (V) -> Long,
) {
    private val map = LinkedHashMap<String, V>(16, 0.75f, true)
    private var currentBytes = 0L

    @Synchronized
    fun get(key: String): V? = map[key]

    @Synchronized
    fun put(key: String, value: V) {
        val size = sizeOf(value)
        map.remove(key)?.let { currentBytes -= sizeOf(it) }
        if (size > maxBytes) return
        map[key] = value
        currentBytes += size
        val iterator = map.entries.iterator()
        while (currentBytes > maxBytes && iterator.hasNext()) {
            val eldest = iterator.next()
            currentBytes -= sizeOf(eldest.value)
            iterator.remove()
        }
    }

    @Synchronized
    fun remove(key: String) {
        map.remove(key)?.let { currentBytes -= sizeOf(it) }
    }

    @Synchronized
    fun clear() {
        map.clear()
        currentBytes = 0L
    }

    @Synchronized
    fun sizeBytes(): Long = currentBytes

    @Synchronized
    fun size(): Int = map.size
}
