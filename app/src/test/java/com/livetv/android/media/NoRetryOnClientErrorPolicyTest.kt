package com.livetv.android.media

import androidx.media3.common.C
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class NoRetryOnClientErrorPolicyTest {

    private val policy = NoRetryOnClientErrorPolicy()

    private fun info(exception: IOException): LoadErrorHandlingPolicy.LoadErrorInfo =
        LoadErrorHandlingPolicy.LoadErrorInfo(
            LoadEventInfo(0L, dataSpec("https://cdn.example.test/seg1.ts"), 0L),
            MediaLoadData(C.DATA_TYPE_MEDIA),
            exception,
            1,
        )

    @Test
    fun `direct cache exception fast fails with time unset`() {
        val direct = Cache.CacheException("index corrupted")
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(direct)))

        val sink = CacheDataSink.CacheDataSinkException(IOException("disk full"))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(sink)))
    }

    @Test
    fun `nested cache exception fast fails with time unset`() {
        val deep = IOException("wrapper-3", IOException("wrapper-2", Cache.CacheException("lock failed")))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(deep)))

        val sinkNested = IllegalStateException("loader", CacheDataSink.CacheDataSinkException(IOException("write failed")))
        assertTrue(VodCacheExceptionMatcher.containsCacheException(sinkNested))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info(IOException("outer", sinkNested))))
    }

    @Test
    fun `ordinary io error still delegates to default retry policy`() {
        val delay = policy.getRetryDelayMsFor(info(IOException("timeout")))
        assertTrue("普通网络错误仍允许退避重试", delay != C.TIME_UNSET)
    }
}
