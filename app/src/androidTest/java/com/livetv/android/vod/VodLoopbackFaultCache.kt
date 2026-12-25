package com.livetv.android.vod

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 包装真实 [SimpleCache][androidx.media3.datasource.cache.SimpleCache] 的故障注入与计数代理。
 *
 * 仅在指定调用序号抛出 [Cache.CacheException]（或其子类 [CacheDataSink.CacheDataSinkException]），
 * 其余调用全部委托真实磁盘缓存，以便验证单测中的快失败与单次有界降级链路。
 */
@UnstableApi
internal class VodLoopbackFaultCache(
    private val delegate: Cache,
) : Cache by delegate {
    val startReadWriteCount = AtomicInteger(0)
    val startFileCount = AtomicInteger(0)
    val metadataReadCount = AtomicInteger(0)
    val metadataWriteCount = AtomicInteger(0)

    /** 第 N 次 startReadWrite / startReadWriteNonBlocking 抛异常；0 表示不注入。 */
    @Volatile
    var failStartReadWriteOnCall: Int = 0

    /** 第 N 次 startFile 抛异常；0 表示不注入。 */
    @Volatile
    var failStartFileOnCall: Int = 0

    @Volatile
    var failWithDataSinkException: Boolean = false

    override fun startReadWrite(key: String, position: Long, length: Long): CacheSpan {
        val n = startReadWriteCount.incrementAndGet()
        if (n == failStartReadWriteOnCall) throw injectedException()
        return delegate.startReadWrite(key, position, length)
    }

    override fun startReadWriteNonBlocking(key: String, position: Long, length: Long): CacheSpan? {
        val n = startReadWriteCount.incrementAndGet()
        if (n == failStartReadWriteOnCall) throw injectedException()
        return delegate.startReadWriteNonBlocking(key, position, length)
    }

    override fun startFile(key: String, position: Long, length: Long): File {
        val n = startFileCount.incrementAndGet()
        if (n == failStartFileOnCall) throw injectedException()
        return delegate.startFile(key, position, length)
    }

    override fun applyContentMetadataMutations(key: String, mutations: ContentMetadataMutations) {
        metadataWriteCount.incrementAndGet()
        delegate.applyContentMetadataMutations(key, mutations)
    }

    override fun getContentMetadata(key: String): ContentMetadata {
        metadataReadCount.incrementAndGet()
        return delegate.getContentMetadata(key)
    }

    private fun injectedException(): Cache.CacheException =
        if (failWithDataSinkException) {
            CacheDataSink.CacheDataSinkException(IOException("injected cache data sink failure"))
        } else {
            Cache.CacheException("injected cache failure")
        }
}
