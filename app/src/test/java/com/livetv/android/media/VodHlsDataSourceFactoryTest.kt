package com.livetv.android.media

import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import com.livetv.android.domain.vod.VodUrlSafetyPolicy

class VodHlsDataSourceFactoryTest {

    private class CountingDataSource(val name: String) : DataSource {
        var openCount: Int = 0
        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long {
            openCount++
            throw IOException("stop-before-network")
        }
        override fun getUri() = android.net.TestUri("https://cdn.example.test/seg.ts")
        override fun close() = Unit
        override fun read(target: ByteArray, offset: Int, length: Int): Int = -1
    }

    private class CountingFactory(val name: String) : DataSource.Factory {
        var created: Int = 0
        val sources = mutableListOf<CountingDataSource>()
        override fun createDataSource(): DataSource {
            created++
            return CountingDataSource(name).also { sources += it }
        }
    }

    @Test
    fun `only media data type routes through validating cached factory`() {
        val cached = CountingFactory("cached")
        val upstream = CountingFactory("upstream")
        val factory = VodHlsDataSourceFactory(cached, upstream)

        assertEquals(0, cached.created)
        assertEquals(0, upstream.created)

        val media = factory.createDataSource(C.DATA_TYPE_MEDIA)
        assertEquals(1, cached.created)
        assertEquals(0, upstream.created)
        assertEquals("cached", cached.sources.single().name)
        assertEquals(VodUrlValidatingDataSource::class.java, media.javaClass)
    }

    @Test
    fun `manifest drm and unknown data types bypass cache completely`() {
        val cached = CountingFactory("cached")
        val upstream = CountingFactory("upstream")
        val factory = VodHlsDataSourceFactory(cached, upstream)

        listOf(C.DATA_TYPE_MANIFEST, C.DATA_TYPE_DRM, C.DATA_TYPE_UNKNOWN, 99).forEach { dataType ->
            val source = factory.createDataSource(dataType)
            assertEquals("upstream", upstream.sources.last().name)
            assertEquals(false, source is VodUrlValidatingDataSource)
        }
        assertEquals(0, cached.created)
        assertEquals(4, upstream.created)
    }

    @Test
    fun `media source rejects unsafe url before cached source open`() {
        val cached = CountingFactory("cached")
        val upstream = CountingFactory("upstream")
        val factory = VodHlsDataSourceFactory(
            cachedDataSourceFactory = cached,
            upstreamDataSourceFactory = upstream,
            urlSafetyCheck = { VodUrlSafetyPolicy.isAllowed(it) && it.contains("allowed") },
        )
        val media = factory.createDataSource(C.DATA_TYPE_MEDIA)

        val rejected = listOf(
            "http://cdn.example.test/allowed/seg.ts",
            "https://127.0.0.1/allowed/seg.ts",
            "https://cdn.example.test/blocked/seg.ts",
        )
        rejected.forEach { url ->
            try {
                media.open(dataSpec(url))
                throw AssertionError("必须拒绝：$url")
            } catch (_: IOException) {
                // 预期快失败
            }
        }
        assertEquals("底层 CacheDataSource.open 调用计数必须为 0", 0, cached.sources.single().openCount)
    }
}
