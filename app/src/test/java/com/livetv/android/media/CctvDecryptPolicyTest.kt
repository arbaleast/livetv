package com.livetv.android.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [CctvDecryptPolicy] 纯 JVM 单测：只有 TS 分片需要解密，playlist / key 原样透传。 */
class CctvDecryptPolicyTest {

    @Test
    fun `decrypts only ts segments`() {
        assertTrue(CctvDecryptPolicy.shouldDecrypt("https://cdn.invalid/live/cctv1_1_td-449291688.ts"))
        assertTrue(CctvDecryptPolicy.shouldDecrypt("https://cdn.invalid/live/a.TS"))
    }

    @Test
    fun `ignores query and fragment when deciding`() {
        assertTrue(CctvDecryptPolicy.shouldDecrypt("https://cdn.invalid/live/a.ts?token=abc#frag"))
    }

    @Test
    fun `passes through playlists and keys`() {
        assertFalse(CctvDecryptPolicy.shouldDecrypt("https://cdn.invalid/live/index.m3u8"))
        assertFalse(CctvDecryptPolicy.shouldDecrypt("https://cdn.invalid/live/master.m3u8?a=1"))
        assertFalse(CctvDecryptPolicy.shouldDecrypt("https://cdn.invalid/live/key.bin"))
        assertFalse(CctvDecryptPolicy.shouldDecrypt("https://cdn.invalid/live/a.ts.meta"))
    }

    @Test
    fun `detects vod channels by path prefix`() {
        assertTrue(CctvDecryptPolicy.isVodChannel("https://dh5ws01.v.cntv.cn/asp/h5e/hls/main/abc/2000.m3u8"))
        assertTrue(CctvDecryptPolicy.isVodChannel("https://dhls.cntv.lxdns.com/asp/enc/hls/main/abc/0.ts"))
        assertTrue(CctvDecryptPolicy.isVodChannel("https://dhls.cntv.lxdns.com/asp/enc2/hls/main/abc/0.ts"))
        assertFalse(CctvDecryptPolicy.isVodChannel("https://cdn.invalid/live/cctv1_1_td-449291688.ts"))
        assertFalse(CctvDecryptPolicy.isVodChannel("https://cdn.invalid/live/asp/encoded/0.ts"))
    }
}
