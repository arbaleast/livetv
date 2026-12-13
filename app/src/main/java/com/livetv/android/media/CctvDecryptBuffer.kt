package com.livetv.android.media

/**
 * 一段已完成解密的分片字节缓冲，按游标供 `DataSource.read()` 分段消费。
 *
 * 纯 Kotlin、无 Android / Media3 依赖，便于 JVM 单测覆盖分段读取与透传降级。
 *
 * @param raw 原始密文字节（解密不可用时的透传内容）。
 * @param decrypted 解密结果；`null` 表示解密不可用，此时整体退化为透传 [raw]。
 */
internal class CctvDecryptBuffer(
    private val raw: ByteArray,
    decrypted: ByteArray?,
) {
    /** 播放器应看到的字节：解密成功取解密结果，否则透传原文。 */
    private val data: ByteArray = decrypted ?: raw
    val size: Int = data.size
    val decryptedOk: Boolean = decrypted != null

    private var position: Int = 0

    /** 从当前游标读取最多 [length] 字节写入 [buffer] 的 [offset] 处，返回实际读取数，-1 表示结束。 */
    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (position >= size) return -1
        val count = minOf(length, size - position)
        System.arraycopy(data, position, buffer, offset, count)
        position += count
        return count
    }

    fun close() {
        position = 0
    }
}
