package com.livetv.android.data.cctv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [CctvDnAuthResponse] 纯 JVM 解析测试，全部使用脱敏 fixture（占位 URL，非真实播放地址）。
 */
class CctvDnAuthResponseTest {

    private val hls = "https://cdn.example.invalid/vdn/index.m3u8?b=200-2100"

    @Test
    fun `parses successful ack with hls manifest`() {
        val raw = """{"ack":"yes","status":"1","play":"1","manifest":{"hls_cdrm":"$hls"}}"""

        val parsed = CctvDnAuthResponse.parse(raw)

        assertEquals("1", parsed?.status)
        assertEquals("1", parsed?.play)
        assertEquals(hls, parsed?.hlsMasterUrl)
    }

    @Test
    fun `ack is case insensitive`() {
        val raw = """{"ack":"YES","status":"1","play":"1","manifest":{"hls_cdrm":"$hls"}}"""

        assertEquals(hls, CctvDnAuthResponse.parse(raw)?.hlsMasterUrl)
    }

    @Test
    fun `rejects ack no`() {
        val raw = """{"ack":"no","status":"23","play":"0","tip_msg":"not playable"}"""

        assertNull(CctvDnAuthResponse.parse(raw))
    }

    @Test
    fun `parses status 2 mobile soft restriction when ack is yes and hls manifest is present`() {
        val raw = """{"ack":"yes","status":"2","play":"0","tip_num":"T4","manifest":{"hls_cdrm":"$hls"}}"""

        val parsed = CctvDnAuthResponse.parse(raw)

        assertEquals("2", parsed?.status)
        assertEquals("0", parsed?.play)
        assertEquals(hls, parsed?.hlsMasterUrl)
    }

    @Test
    fun `rejects failure status codes`() {
        listOf("20", "21", "25", "23").forEach { status ->
            val raw = """{"ack":"yes","status":"$status","play":"0","manifest":{"hls_cdrm":"$hls"}}"""
            assertNull("status=$status 应判失败", CctvDnAuthResponse.parse(raw))
        }
    }

    @Test
    fun `rejects missing or non http hls manifest`() {
        val noManifest = """{"ack":"yes","status":"1","play":"1"}"""
        val emptyHls = """{"ack":"yes","status":"1","play":"1","manifest":{"hls_cdrm":""}}"""
        val ftp = """{"ack":"yes","status":"1","play":"1","manifest":{"hls_cdrm":"ftp://x.invalid/a.m3u8"}}"""

        assertNull(CctvDnAuthResponse.parse(noManifest))
        assertNull(CctvDnAuthResponse.parse(emptyHls))
        assertNull(CctvDnAuthResponse.parse(ftp))
    }

    @Test
    fun `rejects malformed json`() {
        assertNull(CctvDnAuthResponse.parse("not a json"))
        assertNull(CctvDnAuthResponse.parse(""))
    }
}
