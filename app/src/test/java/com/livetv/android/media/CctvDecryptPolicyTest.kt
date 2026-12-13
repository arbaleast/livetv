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
}
