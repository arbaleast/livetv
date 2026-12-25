package com.livetv.android.media

import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class VodUrlValidatingDataSourceTest {

    private class CountingCacheDataSource : DataSource {
        var openCount: Int = 0
        var lastUrl: String? = null
        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long {
            openCount++
            lastUrl = dataSpec.uri.toString()
            return 0L
        }
        override fun getUri() = android.net.TestUri(lastUrl.orEmpty())
        override fun close() = Unit
        override fun read(target: ByteArray, offset: Int, length: Int): Int = -1
    }

    @Test
    fun `plaintext and safety rejected urls fail before delegate open`() {
        val delegate = CountingCacheDataSource()
        val source = VodUrlValidatingDataSource(
            delegate = delegate,
            requireHttps = true,
            urlSafetyCheck = { VodUrlSafetyPolicy.isAllowed(it) },
        )
        val rejected = listOf(
            "http://cdn.example.test/seg1.ts",
            "ftp://cdn.example.test/seg1.ts",
            "https://127.0.0.1/seg1.ts",
            "https://[::1]/seg1.ts",
            "https://localhost/seg1.ts",
            "https://192.168.1.10/seg1.ts",
        )
        val expectedMessages = listOf(
            "VOD media URL must be HTTPS",
            "VOD media URL must be HTTPS",
            "VOD media URL rejected by safety policy",
            "VOD media URL rejected by safety policy",
            "VOD media URL rejected by safety policy",
            "VOD media URL rejected by safety policy",
        )
        rejected.forEachIndexed { index, url ->
            try {
                source.open(dataSpec(url))
                fail("必须拒绝：$url")
            } catch (error: IOException) {
                assertTrue("异常文案须与上游同源：$url", error.message.orEmpty().startsWith(expectedMessages[index]))
            }
        }
        assertEquals("底层 CacheDataSource.open 调用计数必须为 0", 0, delegate.openCount)
    }

    @Test
    fun `safe https url passes through to delegate open`() {
        val delegate = CountingCacheDataSource()
        val source = VodUrlValidatingDataSource(
            delegate = delegate,
            urlSafetyCheck = { VodUrlSafetyPolicy.isAllowed(it) },
        )
        val url = "https://cdn.example.test/hls/seg1.ts"
        assertEquals(0L, source.open(dataSpec(url)))
        assertEquals(1, delegate.openCount)
        assertEquals(url, delegate.lastUrl)
    }
}
