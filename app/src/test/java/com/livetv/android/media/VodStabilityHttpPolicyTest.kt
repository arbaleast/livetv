package com.livetv.android.media

import androidx.media3.common.C
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import com.livetv.android.player.PlaybackError
import com.livetv.android.player.PlaybackErrorMapper
import com.livetv.android.player.RetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * P4 矩阵 #1 / #2 / #4 / #5 / #6 的纯 JVM 稳定性验证。
 *
 * 全部使用保留域名（`*.example.test`）与合成输入，不接真实站点、不抓包、不写源码行号。
 * 矩阵 #5 的「起点不一致 / 长度不一致 / 数值边界」三条按 P4 第 2.4 节写实断言，
 * 若当前实现缺口导致失败，保留断言并在报告中登记生产缺陷，不改动 app/src/main。
 */
class VodStabilityHttpPolicyTest {

    // ---------- 矩阵 #1：VodUrlSafetyPolicy 高强度绕过矩阵 ----------
    @Test
    fun `matrix 1 url safety rejects loopback private link local and encoded forms`() {
        val rejected = listOf(
            "http://cdn.example.test/v.m3u8",            // 明文 HTTP
            "ftp://cdn.example.test/v.m3u8",              // 非 http(s) 协议
            "https://user@cdn.example.test/v.m3u8",       // userinfo
            "https://127.0.0.1/v.m3u8",                   // IPv4 回环
            "https://10.0.0.1/v.m3u8",                    // IPv4 私有
            "https://172.16.0.1/v.m3u8",                  // IPv4 私有
            "https://172.31.255.255/v.m3u8",              // IPv4 私有上界
            "https://192.168.1.1/v.m3u8",                 // IPv4 私有
            "https://169.254.169.254/v.m3u8",             // 链路本地
            "https://0.0.0.0/v.m3u8",                     // 未指定
            "https://127.1/v.m3u8",                       // IPv4 缩写
            "https://10.1/v.m3u8",                        // IPv4 缩写
            "https://0x7f.1/v.m3u8",                      // 十六进制段
            "https://2130706433/v.m3u8",                  // 纯数字主机
            "https://0177.0.0.1/v.m3u8",                  // 前导零八进制
            "https://127.0.0.1./v.m3u8",                  // 末尾点号
            "https://[::]/v.m3u8",                        // IPv6 未指定
            "https://[::1]/v.m3u8",                       // IPv6 回环
            "https://[0:0:0:0:0:0:0:1]/v.m3u8",           // IPv6 回环展开
            "https://[fd00::1]/v.m3u8",                   // 唯一本地地址
            "https://[fe80::1]/v.m3u8",                   // 链路本地
            "https://[::ffff:127.0.0.1]/v.m3u8",          // IPv4 映射
            "https://[::127.0.0.1]/v.m3u8",               // IPv4 兼容
            "https://[ff02::1]/v.m3u8",                   // 组播
            "https://[::1%25lo]/v.m3u8",                  // zone id
            "https://localhost/v.m3u8",                   // localhost
            "https://x.local/v.m3u8",                     // .local
        )
        rejected.forEach { assertFalse("必须拒绝：$it", VodUrlSafetyPolicy.isAllowed(it)) }

        val allowed = listOf(
            "https://cdn.example.test/v.m3u8",
            "HTTPS://cdn.example.test:443/v.m3u8",
            "https://cdn.example.test./v.m3u8",
        )
        allowed.forEach { assertTrue("必须放行：$it", VodUrlSafetyPolicy.isAllowed(it)) }
    }

    // ---------- 矩阵 #2：VodRedirectGuard 的 VOD / 直播双分支 ----------
    @Test
    fun `matrix 2 redirect guard covers vod and live branches`() {
        val safety: (String) -> Boolean = { VodUrlSafetyPolicy.isAllowed(it) }
        val noHosts = emptySet<String>()

        // VOD 分支：非 3xx / 空 Location / 明文 / 内网 / 非法 scheme 一律拒绝
        assertNull(VodRedirectGuard.resolve("https://a.example.test/i", "/v", 200, true, safety, noHosts))
        assertNull(VodRedirectGuard.resolve("https://a.example.test/i", null, 302, true, safety, noHosts))
        assertNull(
            VodRedirectGuard.resolve("https://a.example.test/i", "http://a.example.test/v", 302, true, safety, noHosts)
        )
        assertNull(
            VodRedirectGuard.resolve("https://a.example.test/i", "https://10.0.0.1/v", 302, true, safety, noHosts)
        )
        assertNull(
            VodRedirectGuard.resolve("https://a.example.test/i", "ftp://cdn.example.test/v", 302, true, safety, noHosts)
        )
        // 相对路径解析；跨 Host 合法 HTTPS 放行，不受窄 Host 白名单阻断
        assertEquals(
            "https://a.example.test/v/seg1.ts",
            VodRedirectGuard.resolve(
                "https://a.example.test/v/index.m3u8", "seg1.ts", 302, true, safety, setOf("a.example.test")
            ),
        )
        assertEquals(
            "https://cdn.example.test/v/index.m3u8",
            VodRedirectGuard.resolve(
                "https://a.example.test/v/index.m3u8", "https://cdn.example.test/v/index.m3u8",
                302, true, safety, setOf("a.example.test")
            ),
        )
        // 直播分支：允许跳转到白名单外，但专用头在下一跳清空；白名单内明文回源例外保留
        assertEquals(
            "https://evil.example.test/v",
            VodRedirectGuard.resolve(
                "https://a.example.test/i", "https://evil.example.test/v", 302, false, null, setOf("a.example.test")
            )
        )
        assertEquals(
            "http://hlsal.example.test/v",
            VodRedirectGuard.resolve(
                "https://a.example.test/i", "http://hlsal.example.test/v", 302, false, null, setOf("example.test")
            ),
        )
    }

    // ---------- 矩阵 #4：VodHttpRangeCodec 生成 / 解析 / 封顶 / 跳字节 ----------
    @Test
    fun `matrix 4 range codec generates parses caps and skips`() {
        val unset = C.LENGTH_UNSET.toLong()
        assertNull(VodHttpRangeCodec.rangeHeader(0L, unset))
        assertEquals("bytes=100-", VodHttpRangeCodec.rangeHeader(100L, unset))
        assertEquals("bytes=100-149", VodHttpRangeCodec.rangeHeader(100L, 50L))
        assertEquals("bytes=0-1023", VodHttpRangeCodec.rangeHeader(0L, 1024L))
        assertNull(VodHttpRangeCodec.rangeHeader(-1L, 10L))
        assertNull(VodHttpRangeCodec.rangeHeader(0L, 0L))

        assertEquals(50L, VodHttpRangeCodec.contentRangeLength("bytes 100-149/2534"))
        assertEquals(1L, VodHttpRangeCodec.contentRangeLength("bytes=0-0/*"))
        assertNull(VodHttpRangeCodec.contentRangeLength("garbage"))

        assertEquals(900L, VodHttpRangeCodec.bytesToRead(200, 100L, unset, 1000L, null))
        assertEquals(50L, VodHttpRangeCodec.bytesToRead(206, 0L, unset, 50L, "bytes 100-149/2534"))
        assertEquals(20L, VodHttpRangeCodec.bytesToRead(200, 0L, 20L, 1000L, null))
        assertEquals(0, VodHttpRangeCodec.readLength(4096, 100L, 100L))
        assertEquals(50, VodHttpRangeCodec.readLength(4096, 50L, 100L))

        // skipFully 正常推进
        val stream = ByteArrayInputStream(byteArrayOf(0, 1, 2, 3, 4, 5))
        assertTrue(VodHttpRangeCodec.skipFully(stream, 4L))
        assertEquals(4, stream.read())
        // skip() 恒返回 0 的慢流仍准确推进
        val slow = object : InputStream() {
            private val data = byteArrayOf(10, 11, 12, 13, 14)
            private var index = 0
            override fun read(): Int = if (index < data.size) data[index++].toInt() else -1
            override fun skip(n: Long): Long = 0L
        }
        assertTrue(VodHttpRangeCodec.skipFully(slow, 3L))
        assertEquals(13, slow.read())
        // 提前文件尾返回 false
        assertFalse(VodHttpRangeCodec.skipFully(ByteArrayInputStream(byteArrayOf(1, 2)), 5L))
    }

    // ---------- 矩阵 #5：Range 响应合法性与数值边界 ----------
    private fun invalidReason(responseCode: Int, position: Long, contentLength: Long, contentRange: String?): String? =
        (VodHttpRangeCodec.resolveBytesToRead(
            responseCode, position, C.LENGTH_UNSET.toLong(), contentLength, contentRange,
        ) as? VodHttpRangeCodec.RangeResolution.Invalid)?.reason

    @Test
    fun `matrix 5 malformed content range and 416 status are rejected`() {
        assertNull(VodHttpRangeCodec.contentRangeLength("100-149/2534"))       // 缺 bytes
        assertNull(VodHttpRangeCodec.contentRangeLength("bytes 100 149/2534")) // 缺横杠
        assertNull(VodHttpRangeCodec.contentRangeLength("bytes abc-def/2534")) // 非数字
        assertNull(VodHttpRangeCodec.contentRangeLength(""))                   // 空串
        assertNull(VodHttpRangeCodec.contentRangeLength("bytes 200-100/1000")) // 终点小于起点
        assertFalse(VodHttpRangeCodec.isSuccessStatus(416))                    // 416 非成功态

        // 结构化判定：格式非法、终点小于起点、终点不小于 total、0..Long.MAX_VALUE 长度溢出
        // 全部返回 Invalid（真正拒绝，不退化为 LENGTH_UNSET）。
        assertEquals(
            "malformed Content-Range",
            invalidReason(206, 0L, -1L, "garbage"),
        )
        assertEquals(
            "malformed Content-Range",
            invalidReason(206, 0L, -1L, "bytes 200-100/1000"),
        )
        assertEquals(
            "malformed Content-Range",
            invalidReason(206, 0L, -1L, "bytes 0-100/100"),
        )
        assertEquals(
            "malformed Content-Range",
            invalidReason(206, 0L, -1L, "bytes 0-9223372036854775807/*"),
        )
    }

    @Test
    fun `matrix 5 206 start mismatch with requested position is rejected`() {
        // P4 2.4：206 返回区间起点与请求起点不一致属于非法区间，必须 Invalid 拒绝。
        val resolution = VodHttpRangeCodec.resolveBytesToRead(
            responseCode = 206,
            requestedPosition = 100L,
            requestedLength = C.LENGTH_UNSET.toLong(),
            contentLength = 200L,
            contentRange = "bytes 0-199/1000",
        )
        assertTrue(
            "起点 0 与请求 position=100 不一致必须拒绝",
            resolution is VodHttpRangeCodec.RangeResolution.Invalid,
        )
        assertEquals(
            "Content-Range start mismatch",
            (resolution as VodHttpRangeCodec.RangeResolution.Invalid).reason,
        )
    }

    @Test
    fun `matrix 5 content length and content range length mismatch is rejected`() {
        // Content-Range 声明 100 字节，Content-Length 却只有 50，二者冲突，必须 Invalid 拒绝。
        val resolution = VodHttpRangeCodec.resolveBytesToRead(
            responseCode = 206,
            requestedPosition = 0L,
            requestedLength = C.LENGTH_UNSET.toLong(),
            contentLength = 50L,
            contentRange = "bytes 0-99/100",
        )
        assertTrue(
            "长度冲突必须拒绝，不能静默采信 Content-Range",
            resolution is VodHttpRangeCodec.RangeResolution.Invalid,
        )
        assertEquals(
            "Content-Length mismatch Content-Range",
            (resolution as VodHttpRangeCodec.RangeResolution.Invalid).reason,
        )
    }

    @Test
    fun `matrix 5 near long max values never overflow into negative ranges`() {
        val header = VodHttpRangeCodec.rangeHeader(Long.MAX_VALUE - 10L, 20L)
        assertNotNull(header)
        val end = header!!.removePrefix("bytes=").substringAfter('-').toLong()
        assertTrue("区间终点不得为负：$header", end >= 0L)
        assertEquals(Long.MAX_VALUE, end) // 溢出被封顶到 Long.MAX_VALUE，闭合区间合法

        // 0..Long.MAX_VALUE 长度溢出的 Content-Range 必须被 Invalid 拒绝
        assertEquals(
            "malformed Content-Range",
            invalidReason(206, 0L, -1L, "bytes 0-9223372036854775807/*"),
        )

        // bytesToRead 便捷入口在极大偏移下也不得产出负数
        val bytes = VodHttpRangeCodec.bytesToRead(
            200, Long.MAX_VALUE - 10L, C.LENGTH_UNSET.toLong(), Long.MAX_VALUE, null,
        )
        assertTrue("bytesToRead 必须非负", bytes >= 0L)
    }

    // ---------- 矩阵 #6：NoRetryOnClientErrorPolicy / PlaybackErrorMapper ----------
    private fun httpException(code: Int): IOException =
        HttpDataSource.InvalidResponseCodeException::class.java
            .getDeclaredConstructor(
                Int::class.javaPrimitiveType, String::class.java, IOException::class.java,
                Map::class.java, Class.forName("androidx.media3.datasource.DataSpec"), ByteArray::class.java,
            )
            .newInstance(code, "HTTP $code", null, emptyMap<String, List<String>>(), null, null) as IOException

    private fun loadInfo(code: Int): LoadErrorHandlingPolicy.LoadErrorInfo =
        LoadErrorHandlingPolicy.LoadErrorInfo::class.java
            .getDeclaredConstructor(
                Class.forName("androidx.media3.exoplayer.source.LoadEventInfo"),
                Class.forName("androidx.media3.exoplayer.source.MediaLoadData"),
                IOException::class.java, Int::class.javaPrimitiveType,
            )
            .newInstance(null, null, httpException(code), 0)

    @Test
    fun `matrix 6 no retry policy default and vod injected fast fail sets`() {
        val defaultPolicy = NoRetryOnClientErrorPolicy()
        val vodPolicy = NoRetryOnClientErrorPolicy(fastFailStatuses = RetryPolicy.FAST_FAIL_HTTP_STATUSES + 404 + 410)
        listOf(401, 403, 404, 410, 429, 500).forEach { code ->
            val info = loadInfo(code)
            val defaultStops = defaultPolicy.getRetryDelayMsFor(info) == C.TIME_UNSET
            val vodStops = vodPolicy.getRetryDelayMsFor(info) == C.TIME_UNSET
            when (code) {
                401, 403, 429 -> {
                    assertTrue("直播默认应快失败：$code", defaultStops)
                    assertTrue("VOD 注入应快失败：$code", vodStops)
                }
                404 -> {
                    assertFalse("直播默认不应快失败：404，仍走退避重试", defaultStops)
                    assertTrue("VOD 注入应快失败：404", vodStops)
                }
                410 -> {
                    assertFalse("直播默认不应快失败：410", defaultStops)
                    assertTrue("VOD 注入应快失败：410", vodStops)
                }
                500 -> {
                    assertFalse("不应快失败：$code", defaultStops)
                    assertFalse("不应快失败：$code", vodStops)
                }
            }
        }
    }

    @Test
    fun `matrix 6 playback error mapper maps http and non http causes`() {
        listOf(401, 403, 404, 410, 429, 500).forEach { code ->
            assertEquals(
                PlaybackError.HttpStatus(code),
                PlaybackErrorMapper.map(code, PlaybackErrorMapper.CauseKind.HTTP_STATUS)
            )
        }
        assertEquals(PlaybackError.Network, PlaybackErrorMapper.map(null, PlaybackErrorMapper.CauseKind.NETWORK))
        assertEquals(PlaybackError.Timeout, PlaybackErrorMapper.map(null, PlaybackErrorMapper.CauseKind.TIMEOUT))
        assertEquals(
            PlaybackError.SourceParsing,
            PlaybackErrorMapper.map(null, PlaybackErrorMapper.CauseKind.SOURCE_PARSING)
        )
        assertEquals(PlaybackError.Unknown(), PlaybackErrorMapper.map(null, PlaybackErrorMapper.CauseKind.UNKNOWN))
        assertTrue(
            PlaybackErrorMapper.map(null, PlaybackErrorMapper.CauseKind.HTTP_STATUS) is PlaybackError.Unknown
        )
    }
}
