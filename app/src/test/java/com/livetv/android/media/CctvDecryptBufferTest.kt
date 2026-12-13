package com.livetv.android.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [CctvDecryptBuffer] 纯 JVM 单测：解密成功按游标分段读出，失败整体透传原文。 */
class CctvDecryptBufferTest {

    private val raw = byteArrayOf(1, 2, 3, 4, 5)
    private val plain = byteArrayOf(9, 8, 7, 6)

    @Test
    fun `reads decrypted bytes in segments then ends`() {
        val buffer = CctvDecryptBuffer(raw, plain)
        assertTrue(buffer.decryptedOk)
        assertEquals(4, buffer.size)

        val out = ByteArray(16)
        assertEquals(2, buffer.read(out, 0, 2))
        assertEquals(2, buffer.read(out, 2, 2))
        assertEquals(-1, buffer.read(out, 4, 4))
        assertArrayEquals(byteArrayOf(9, 8, 7, 6, 0, 0), out.copyOf(6))
    }

    @Test
    fun `falls back to raw when decryption unavailable`() {
        val buffer = CctvDecryptBuffer(raw, null)
        assertFalse(buffer.decryptedOk)
        assertEquals(5, buffer.size)

        val out = ByteArray(5)
        assertEquals(5, buffer.read(out, 0, 5))
        assertArrayEquals(raw, out)
        assertEquals(-1, buffer.read(out, 0, 1))
    }

    @Test
    fun `close resets cursor for reuse`() {
        val buffer = CctvDecryptBuffer(raw, plain)
        val out = ByteArray(4)
        buffer.read(out, 0, 4)
        buffer.close()
        assertEquals(4, buffer.read(out, 0, 4))
        assertArrayEquals(plain, out)
    }

    @Test
    fun `read honors offset`() {
        val buffer = CctvDecryptBuffer(raw, plain)
        val out = ByteArray(10)
        assertEquals(4, buffer.read(out, 3, 8))
        assertArrayEquals(plain, out.copyOfRange(3, 7))
    }
}
