package com.livetv.android.media

import androidx.media3.common.C
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import com.livetv.android.player.RetryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * VOD 媒体层钩子的纯 JVM 行为测试。
 *
 * 从 TV 视觉守卫 TvThemeGuardTest 拆出 VOD 专属断言，职责单一：
 * - NoRetryOnClientErrorPolicy 对 410 的注入式快失败行为；
 * - VodRedirectGuard 的 302 落点判定（VOD 与直播两条分支）；
 * - P0-1 非自动跟随 DataSource 与外层逐跳校验的源码契约守卫。
 *
 * 说明：纯 JVM 下 `android.net.Uri` 构造器为包可见、`Uri.parse` 抛 "not mocked"、
 * DataSpec 无法实例化，因此 `ScopedHeaderDataSource.open()` 的端到端 302 跟随
 * 只能以源码契约守卫覆盖，行为判定由无 Uri 依赖的 [VodRedirectGuard] 纯函数承担。
 */
class VodMediaHooksTest {

    private fun source(path: String): String = File(path).readText(Charsets.UTF_8)

    // 1) NoRetry：410 仅在注入 VOD 快失败集合后才停止 Media3 重试
    @Test
    fun `http 410 stops media3 retry only when injected into vod fast fail set`() {
        val invalid = HttpDataSource.InvalidResponseCodeException::class.java
            .getDeclaredConstructor(
                Int::class.javaPrimitiveType, String::class.java, IOException::class.java,
                Map::class.java, Class.forName("androidx.media3.datasource.DataSpec"), ByteArray::class.java,
            )
            .newInstance(410, "Gone", null, emptyMap<String, List<String>>(), null, null) as IOException
        val info = LoadErrorHandlingPolicy.LoadErrorInfo::class.java
            .getDeclaredConstructor(
                Class.forName("androidx.media3.exoplayer.source.LoadEventInfo"),
                Class.forName("androidx.media3.exoplayer.source.MediaLoadData"),
                IOException::class.java, Int::class.javaPrimitiveType,
            )
            .newInstance(null, null, invalid, 0)

        // 默认直播集合不含 410 → 委托默认策略，返回有限退避而非 TIME_UNSET
        assertNotEquals(C.TIME_UNSET, NoRetryOnClientErrorPolicy().getRetryDelayMsFor(info))
        // VOD 注入含 404 与 410 的集合（与生产 VOD_FAST_FAIL_HTTP_STATUSES 一致）→ 立即放弃重试
        assertEquals(
            C.TIME_UNSET,
            NoRetryOnClientErrorPolicy(fastFailStatuses = RetryPolicy.FAST_FAIL_HTTP_STATUSES + 404 + 410)
                .getRetryDelayMsFor(info),
        )
        assertFalse(410 in RetryPolicy.FAST_FAIL_HTTP_STATUSES)
    }

    // 2) VodRedirectGuard：302 落点的 VOD/直播双分支行为判定
    @Test
    fun `vod redirect guard blocks insecure hops and keeps live host whitelist`() {
        val safety: (String) -> Boolean = { VodUrlSafetyPolicy.isAllowed(it) }
        assertNull(VodRedirectGuard.resolve("https://a.example.test/i", "/x", 200, true, safety, emptySet()))
        assertNull(VodRedirectGuard.resolve("https://a.example.test/i", "", 302, true, safety, emptySet()))
        assertNull(
            VodRedirectGuard.resolve("https://a.example.test/i", "http://a.example.test/x", 302, true, safety, emptySet())
        )
        assertNull(
            VodRedirectGuard.resolve("https://a.example.test/i", "https://127.0.0.1/x", 302, true, safety, emptySet())
        )
        assertEquals(
            "https://cdn.example.test/x",
            VodRedirectGuard.resolve("https://a.example.test/i", "https://cdn.example.test/x", 302, true, safety, setOf("a.example.test")),
        )
        assertNull(
            VodRedirectGuard.resolve("https://a.example.test/i", "https://evil.example.test/x", 302, false, null, setOf("a.example.test"))
        )
        assertEquals(
            "http://hlsal.example.test/x",
            VodRedirectGuard.resolve("https://a.example.test/i", "http://hlsal.example.test/x", 302, false, null, setOf("example.test")),
        )
    }

    // 3) P0-1 源码契约：VOD 底层禁止自动跟随，所有 3xx 交外层逐跳校验
    @Test
    fun `vod source disables automatic redirects and rethrows 3xx to outer loop`() {
        val scoped = source("src/main/java/com/livetv/android/media/ScopedHeaderDataSourceFactory.kt")
        assertTrue(scoped.contains("conn.instanceFollowRedirects = false"))
        assertTrue(scoped.contains("HttpDataSource.InvalidResponseCodeException("))
        assertTrue(scoped.contains("class VodNonRedirectingHttpDataSourceFactory"))
        assertTrue(scoped.contains("class ScopedHeaderDataSource"))
        // 逐跳校验：HTTPS 强制、URL 安全回调、旧请求头清空
        assertTrue(scoped.contains("VOD media URL must be HTTPS"))
        assertTrue(scoped.contains("urlSafetyCheck?.invoke(currentUrl)"))
        assertTrue(scoped.contains("setHttpRequestHeaders(emptyMap())"))
        assertTrue(scoped.contains("VodRedirectGuard.resolve("))
        // P0-A：非 2xx 一律抛异常、清 null 响应头、抛错前 close
        assertTrue(scoped.contains("!VodHttpRangeCodec.isSuccessStatus(statusCode)"))
        assertTrue(scoped.contains("VodHttpRangeCodec.sanitizeResponseHeaders(conn.headerFields)"))
        assertTrue(scoped.contains("HttpDataSource.InvalidResponseCodeException("))
        // 致命 Bug 回归：close() 会把成员 responseCode 归零，异常必须用局部捕获的
        // statusCode/statusMessage 构造，否则 InvalidResponseCodeException.statusCode 恒为 0。
        assertTrue(scoped.contains("val statusCode = conn.responseCode"))
        assertTrue(scoped.contains("val statusMessage = conn.responseMessage"))
        assertTrue(scoped.contains("                    statusCode,\n                    statusMessage,"))
        // P0-B：identity、Range 头、200 跳字节、读长封顶
        assertTrue(scoped.contains("\"Accept-Encoding\", \"identity\""))
        assertTrue(scoped.contains("VodHttpRangeCodec.rangeHeader(dataSpec.position, dataSpec.length)"))
        // open() 改走严格结构化解析：传真实 dataSpec.position，对非法 206 显式抛错
        assertTrue(scoped.contains("VodHttpRangeCodec.resolveBytesToRead("))
        assertTrue(scoped.contains("requestedPosition = dataSpec.position"))
        assertTrue(scoped.contains("is VodHttpRangeCodec.RangeResolution.Invalid"))
        assertTrue(scoped.contains("Invalid HTTP range response:"))
        assertTrue(scoped.contains("close() // 分支拒绝前先断开连接、释放流"))
        assertTrue(scoped.contains("PlaybackException.ERROR_CODE_IO_UNSPECIFIED"))
        assertTrue(scoped.contains("VodHttpRangeCodec.readLength(length, bytesRead, bytesToRead)"))
        assertTrue(scoped.contains("dataSpec.position > 0L"))
        // skipFully 替代 input.skip()：真实 EOF 才算越界，杜绝 skip() 返回 0 的误判
        assertTrue(scoped.contains("VodHttpRangeCodec.skipFully(input, dataSpec.position)"))
        assertTrue(scoped.contains("fun skipFully(input: InputStream, bytesToSkip: Long): Boolean"))
        // Accept-Encoding 大小写判重
        assertTrue(scoped.contains("it.equals(\"Accept-Encoding\", ignoreCase = true)"))
        // currentDataSpec 保存与清理
        assertTrue(scoped.contains("private var currentDataSpec: DataSpec? = null"))
        assertTrue(scoped.contains("currentDataSpec = dataSpec"))
        assertTrue(scoped.contains("currentDataSpec ?: uri?.let"))
    }

    // 5) VodHttpRangeCodec：Range 头生成（全量/半开/闭区间/零起点定长）
    @Test
    fun `range header covers unset half open closed and zero start`() {
        val unset = C.LENGTH_UNSET.toLong()
        assertNull(VodHttpRangeCodec.rangeHeader(0L, unset))
        assertEquals("bytes=100-", VodHttpRangeCodec.rangeHeader(100L, unset))
        assertEquals("bytes=100-149", VodHttpRangeCodec.rangeHeader(100L, 50L))
        assertEquals("bytes=0-1023", VodHttpRangeCodec.rangeHeader(0L, 1024L))
    }

    // 6) VodHttpRangeCodec：Content-Range 解析与 bytesToRead 计算
    @Test
    fun `content range and bytes to read compute per status`() {
        val unset = C.LENGTH_UNSET.toLong()
        assertEquals(50L, VodHttpRangeCodec.contentRangeLength("bytes 100-149/2534"))
        assertEquals(1L, VodHttpRangeCodec.contentRangeLength("bytes 0-0/*"))
        assertNull(VodHttpRangeCodec.contentRangeLength("garbage"))
        // 200 + position：扣减已跳过字节
        assertEquals(900L, VodHttpRangeCodec.bytesToRead(200, 100L, unset, 1000L, null))
        // 206：取 Content-Range 区间长度
        assertEquals(50L, VodHttpRangeCodec.bytesToRead(206, 0L, unset, 50L, "bytes 100-149/2534"))
        // length 上限优先，取较小值
        assertEquals(20L, VodHttpRangeCodec.bytesToRead(200, 0L, 20L, 1000L, null))
        // 未知长度返回 LENGTH_UNSET；但请求指定 length 时以请求为准
        assertEquals(unset, VodHttpRangeCodec.bytesToRead(200, 0L, unset, -1L, null))
        assertEquals(64L, VodHttpRangeCodec.bytesToRead(200, 0L, 64L, -1L, null))
        // 读长封顶：剩余为 0 返回 0（调用方转 END_OF_INPUT）
        assertEquals(0, VodHttpRangeCodec.readLength(4096, 100L, 100L))
        assertEquals(50, VodHttpRangeCodec.readLength(4096, 50L, 100L))
        assertEquals(4096, VodHttpRangeCodec.readLength(4096, 0L, unset))
    }

    // 7) VodHttpRangeCodec：响应头清洗过滤 JDK 状态行 null 键，保留 Location 大小写
    @Test
    fun `sanitize response headers drops null keys and keeps location casing`() {
        val raw: Map<String?, List<String>?> = linkedMapOf(
            null to listOf("HTTP/1.1 302 Found"),
            "Location" to listOf("https://cdn.example.test/x"),
            "X-Empty" to null,
            "Server" to listOf("nginx"),
        )
        val cleaned = VodHttpRangeCodec.sanitizeResponseHeaders(raw)
        assertEquals(setOf("Location", "Server"), cleaned.keys)
        assertEquals(listOf("https://cdn.example.test/x"), cleaned["Location"])
        // 大小写不敏感查找仍命中（locationOf 的语义）
        assertNotNull(cleaned.entries.firstOrNull { it.key.equals("location", ignoreCase = true) })
        assertEquals(emptyMap<String, List<String>>(), VodHttpRangeCodec.sanitizeResponseHeaders(null))
    }

    // 8) VodHttpRangeCodec：仅 2xx 成功，其余必须抛 InvalidResponseCodeException
    @Test
    fun `only 2xx counts as success status`() {
        assertTrue(VodHttpRangeCodec.isSuccessStatus(200))
        assertTrue(VodHttpRangeCodec.isSuccessStatus(206))
        listOf(302, 401, 403, 404, 410, 429, 500).forEach {
            assertFalse(VodHttpRangeCodec.isSuccessStatus(it))
        }
    }

    // 9) skipFully：逐字节读取跳过，不依赖 skip() 返回值；真实 EOF 返回 false
    @Test
    fun `skip fully advances stream and detects real eof`() {
        // (a) 正常跳过指定字节后，后续读取从目标偏移开始
        val stream = ByteArrayInputStream(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7))
        assertTrue(VodHttpRangeCodec.skipFully(stream, 5L))
        assertEquals(5, stream.read()) // 跳过 0..4，下一字节是 5
        assertTrue(VodHttpRangeCodec.skipFully(stream, 0L)) // 零字节恒真

        // (b) skip() 恒返回 0、每次仅吐 1 字节的流：skipFully 仍能准确推进，不误判 EOF
        val oneBytePerRead = object : InputStream() {
            private val data = byteArrayOf(10, 11, 12, 13, 14)
            private var index = 0
            override fun read(): Int = if (index < data.size) data[index++].toInt() else -1
            override fun skip(n: Long): Long = 0L // 故意永远报告 0
        }
        assertTrue(VodHttpRangeCodec.skipFully(oneBytePerRead, 4L))
        assertEquals(14, oneBytePerRead.read()) // 跳过 10..13，下一字节是 14

        // (c) 流长度不足返回 false
        val short = ByteArrayInputStream(byteArrayOf(1, 2, 3))
        assertFalse(VodHttpRangeCodec.skipFully(short, 10L))
    }

    // 4) 直播零回归契约：PlayerManager 直播分支保持 DefaultHttpDataSource，VOD 用非跟随工厂
    @Test
    fun `player manager keeps live datasource and wires non redirecting factory for vod`() {
        val pm = source("src/main/java/com/livetv/android/player/PlayerManager.kt")
        assertTrue(pm.contains("VodNonRedirectingHttpDataSourceFactory(CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)"))
        assertTrue(pm.contains("baseFactory.setAllowCrossProtocolRedirects(false)"))
        assertTrue(pm.contains("setAllowCrossProtocolRedirects(true)"))
        assertTrue(pm.contains("requireHttps = isVod"))
        assertTrue(pm.contains("VodUrlSafetyPolicy.isAllowed(candidateUrl)"))
        assertTrue(pm.contains("VOD_FAST_FAIL_HTTP_STATUSES"))
    }
}
