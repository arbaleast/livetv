package com.livetv.android.media

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache

/**
 * 点播媒体缓存的会话级单次有界降级状态（纯 Kotlin，可直接 JVM 单测）。
 *
 * 一次 VOD 会话内只允许因 [Cache.CacheException] 降级一次；
 * 降级后再次报错沿正常错误路径上抛，绝不循环重建 MediaSource。
 * 仅在新会话入口（start / switchChannel / stop / playVod）调用 [reset]。
 */
internal class VodCacheFallbackPolicy {
    private var fallbackUsed: Boolean = false

    val isFallbackUsed: Boolean get() = fallbackUsed

    /**
     * 命中缓存异常且本会话尚未降级时返回 true，并立即锁死后续降级。
     */
    fun onCacheException(hasCacheException: Boolean): Boolean {
        if (!hasCacheException || fallbackUsed) return false
        fallbackUsed = true
        return true
    }

    fun reset() {
        fallbackUsed = false
    }
}

/** 沿 cause chain 判定是否出现 [Cache.CacheException]（含 CacheDataSinkException）。 */
internal object VodCacheExceptionMatcher {
    @UnstableApi
    fun containsCacheException(throwable: Throwable?, maxDepth: Int = 10): Boolean {
        var current = throwable
        var depth = 0
        while (current != null && depth < maxDepth) {
            if (current is Cache.CacheException) return true
            current = current.cause
            depth++
        }
        return false
    }
}
