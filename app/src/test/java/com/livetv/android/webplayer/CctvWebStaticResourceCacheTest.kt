package com.livetv.android.webplayer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executor

class CctvWebStaticResourceCacheTest {

    @Test
    fun `allows GET core player js and wasm from official player hosts`() {
        assertTrue(
            CctvWebStaticCachePolicy.isCacheableStaticAsset(
                method = "GET",
                host = "js.player.cntv.cn",
                path = "/creator/liveplayer.js",
            ),
        )
        assertTrue(
            CctvWebStaticCachePolicy.isCacheableStaticAsset(
                method = "get",
                host = "js.player.cntv.cn",
                path = "/creator/live.worker.wasm",
            ),
        )
        assertTrue(
            CctvWebStaticCachePolicy.isCacheableStaticAsset(
                method = "GET",
                host = "r.img.cctvpic.com",
                path = "/photoAlbum/templet/common/DEPA1486437585241505/configtoolV1.1.js",
            ),
        )
        assertFalse(
            CctvWebStaticCachePolicy.isCacheableStaticAsset(
                method = "GET",
                host = "p.cctvpic.com",
                path = "/photoalbum/templet/player.css",
            ),
        )
    }

    @Test
    fun `rejects non-GET html json auth api and unknown hosts`() {
        assertFalse(
            CctvWebStaticCachePolicy.isCacheableStaticAsset(
                method = "POST",
                host = "js.player.cntv.cn",
                path = "/creator/liveplayer.js",
            ),
        )
        assertFalse(
            CctvWebStaticCachePolicy.isCacheableStaticAsset(
                method = "GET",
                host = "tv.cctv.com",
                path = "/live/cctv1/m/",
            ),
        )
        assertFalse(
            CctvWebStaticCachePolicy.isCacheableStaticAsset(
                method = "GET",
                host = "js.player.cntv.cn",
                path = "/creator/H5player.json",
            ),
        )
        assertFalse(
            CctvWebStaticCachePolicy.isCacheableStaticAsset(
                method = "GET",
                host = "vdnx.live.cntv.cn",
                path = "/api/getLiveUrl.js",
            ),
        )
        assertFalse(
            CctvWebStaticCachePolicy.isCacheableStaticAsset(
                method = "GET",
                host = "time.tv.cctv.com",
                path = "/time.js",
            ),
        )
    }

    @Test
    fun `resolves expected mime types`() {
        assertEquals("application/javascript", CctvWebStaticCachePolicy.mimeTypeForPath("/a/b.js"))
        assertEquals("application/wasm", CctvWebStaticCachePolicy.mimeTypeForPath("/a/b.wasm"))
        assertEquals("text/css", CctvWebStaticCachePolicy.mimeTypeForPath("/a/b.css"))
    }

    @Test
    fun `getIfPresent returns null immediately on miss and records missCount`() {
        CctvWebStaticResourceCache.clear()
        CctvWebStaticResourceCache.resetStatsForTest()

        val result = CctvWebStaticResourceCache.getIfPresent(
            url = "https://js.player.cntv.cn/creator/liveplayer.js",
            method = "GET",
            host = "js.player.cntv.cn",
            path = "/creator/liveplayer.js",
        )
        assertNull(result)
        assertEquals(0L, CctvWebStaticResourceCache.hitCount)
        assertEquals(1L, CctvWebStaticResourceCache.missCount)
    }

    @Test
    fun `prefetchAsync populates cache with correct mime and rejects oversized entries`() {
        CctvWebStaticResourceCache.clear()
        CctvWebStaticResourceCache.resetStatsForTest()

        val directExecutor = Executor { it.run() }
        val jsUrl = "https://js.player.cntv.cn/creator/liveplayer.js"
        val wasmUrl = "https://js.player.cntv.cn/creator/live.worker.wasm"
        val oversizedUrl = "https://js.player.cntv.cn/creator/liveplayer_controls.js"

        val jsPayload = "console.log('ok');".toByteArray(Charsets.UTF_8)
        val wasmPayload = byteArrayOf(0x00, 0x61, 0x73, 0x6D)
        val oversizedPayload = ByteArray(CctvWebStaticResourceCache.MAX_ENTRY_BYTES + 1)

        CctvWebStaticResourceCache.prefetchAsync(
            urls = listOf(jsUrl, wasmUrl, oversizedUrl),
            executor = directExecutor,
            fetcher = { url ->
                when (url) {
                    jsUrl -> jsPayload
                    wasmUrl -> wasmPayload
                    oversizedUrl -> oversizedPayload
                    else -> null
                }
            },
        )

        val hitJs = CctvWebStaticResourceCache.getCachedBytesIfPresent(jsUrl)
        assertNotNull(hitJs)
        assertEquals("application/javascript", hitJs!!.first)
        assertArrayEquals(jsPayload, hitJs.second)

        val hitWasm = CctvWebStaticResourceCache.getCachedBytesIfPresent(wasmUrl)
        assertNotNull(hitWasm)
        assertEquals("application/wasm", hitWasm!!.first)
        assertArrayEquals(wasmPayload, hitWasm.second)

        assertNull(CctvWebStaticResourceCache.getCachedBytesIfPresent(oversizedUrl))
        assertEquals(2L, CctvWebStaticResourceCache.hitCount)
        assertEquals(1L, CctvWebStaticResourceCache.missCount)
    }
}
