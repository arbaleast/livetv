package com.livetv.android.data.cctv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CctvDnSigner] 纯 JVM 单元测试。
 *
 * 已知向量来自官方网页播放器现场抓包（脱敏后仅保留签名算法的结构），
 * 用于锁定 auth-key 的拼接顺序、rand 三位补零与小写 MD5 行为。
 */
class CctvDnSignerTest {

    @Test
    fun `auth key matches known vector with fixed rand`() {
        val key = CctvDnSigner.authKey("cctv1", 1_797_157_455_829L, rand3 = 888)

        assertEquals("1797157455829-888-9ceb48e5f96f31d510d93b671b18ded9", key)
    }

    @Test
    fun `auth key matches another known vector per channel`() {
        val key = CctvDnSigner.authKey("cctv5", 1_797_157_455_829L, rand3 = 888)

        assertEquals("1797157455829-888-a50781b0a67c17416c5c444fdc32b548", key)
    }

    @Test
    fun `rand is normalized to exactly three digits`() {
        // rand3=7 必须补零成 "007"，而不是 "7"，否则被服务端拒绝。
        val key = CctvDnSigner.authKey("cctv1", 1_797_157_455_829L, rand3 = 7)

        assertTrue(key.startsWith("1797157455829-007-"))
        assertEquals("1797157455829-007-251619c69fb909b6bdafa2acb75b29bd", key)
    }

    @Test
    fun `newHbss returns the injected wall clock unchanged`() {
        assertEquals(1_700_000_000_000L, CctvDnSigner.newHbss(1_700_000_000_000L))
    }
}
