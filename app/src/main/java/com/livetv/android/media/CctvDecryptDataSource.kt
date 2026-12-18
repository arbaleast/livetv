package com.livetv.android.media

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import java.io.IOException

/**
 * 在分片字节进入播放器前，对央视加密 TS 分片做一次本地解密的 `DataSource`。
 *
 * 工作路径：
 * - open：判断 URL 是否 `.ts` 分片；非分片（playlist / key）直接委托给 delegate 流式读取；
 *   分片则一次性读完整片，交给 [CctvNativeDecryptor] 解密，结果常驻内存，再按读取游标供播放器消费。
 * - 为什么一次性读完整片：底层 wasm 解密器需要一个完整 TS 分片才能逐 NAL 还原，无法按
 *   Media3 的分段 `read()` 增量解密。单个分片通常 1–2 MB，常驻内存可接受。
 * - 降级：native 不可用或解密返回 null 时，透传原始分片，保证播放链路不中断（此时画面可能花屏，
 *   由上层 WebView 兜底接管）。
 */
@UnstableApi
class CctvDecryptDataSource(
    private val delegate: DataSource,
    private val decrypt: (ByteArray) -> ByteArray? = { CctvNativeDecryptor.decrypt(it) },
    private val decryptVod: (ByteArray) -> ByteArray? = { CctvNativeDecryptor.decryptVod(it) },
    private val policy: CctvDecryptPolicy = CctvDecryptPolicy,
    private val logSink: LogSink = NoOpLogSink,
) : DataSource {

    private var decryptBuffer: CctvDecryptBuffer? = null
    private var decryptUri: Uri? = null
    private var decryptMode = false

    override fun open(dataSpec: DataSpec): Long {
        val url = dataSpec.uri.toString()
        if (!policy.shouldDecrypt(url)) {
            decryptMode = false
            return delegate.open(dataSpec)
        }

        // 读完整片再解密：分段 read 无法满足 wasm 需要完整 TS 的约束。
        val openedLength = delegate.open(dataSpec)
        val raw = try {
            readAll(delegate, openedLength)
        } catch (e: Throwable) {
            delegate.close()
            throw e
        }
        delegate.close()

        val plain = if (policy.isVodChannel(url)) decryptVod(raw) else decrypt(raw)
        decryptMode = true
        decryptUri = dataSpec.uri
        decryptBuffer = CctvDecryptBuffer(raw, plain)
        if (plain == null) {
            // 解密不可用：透传原始分片，不抛错、不阻塞。
            logSink.w(LogTag.CCTV) { "解密不可用，透传原始分片 url=$url bytes=${raw.size}" }
        } else {
            logSink.i(LogTag.CCTV) { "分片解密完成 url=$url bytes=${raw.size}->${plain.size}" }
        }
        return decryptBuffer!!.size.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!decryptMode) return delegate.read(buffer, offset, length)
        return decryptBuffer?.read(buffer, offset, length) ?: -1
    }

    override fun getUri(): Uri? = if (decryptMode) decryptUri else delegate.uri

    override fun close() {
        decryptBuffer?.close()
        decryptBuffer = null
        decryptUri = null
        decryptMode = false
        delegate.close()
    }

    override fun addTransferListener(transferListener: TransferListener) {
        delegate.addTransferListener(transferListener)
    }

    private fun readAll(source: DataSource, expectedLength: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = source.read(buf, 0, buf.size)
            if (n == -1) break
            if (n == 0) {
                // 防御：某些 DataSource 在流未结束时会返回 0；避免死循环，按已知长度判断。
                if (expectedLength >= 0 && total >= expectedLength) break
                continue
            }
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}
