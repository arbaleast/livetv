package com.livetv.android.data.cctv

import com.livetv.android.domain.epg.CctvEpgProgram
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * [CctvEpgStore] 的纯 JVM 测试。
 *
 * 覆盖 TTL 判过期与淘汰、业务空不覆盖有效缓存、时钟回拨视为过期、
 * 多频道独立（切台不串数据、切回复用合法缓存）。
 */
class CctvEpgStoreTest {

    private fun program(title: String) =
        CctvEpgProgram(title, Instant.ofEpochSecond(100), Instant.ofEpochSecond(200))

    @Test
    fun `putValid then get returns entry within ttl`() {
        var now = 1_000L
        val store = CctvEpgStore(ttlMs = 600L, nowMs = { now })

        store.putValid("cctv1", listOf(program("A")))
        now = 1_500L

        assertEquals(listOf(program("A")), store.get("cctv1")?.programs)
        assertEquals(listOf(program("A")), store.programs("cctv1"))
    }

    @Test
    fun `entry expires at ttl boundary and is evicted`() {
        var now = 1_000L
        val store = CctvEpgStore(ttlMs = 600L, nowMs = { now })
        store.putValid("cctv1", listOf(program("A")))

        now = 1_600L // age == ttl -> 过期
        assertNull(store.get("cctv1"))
        assertTrue("expired entry should be evicted", store.programs("cctv1").isEmpty())
    }

    @Test
    fun `clock rollback is treated as expired`() {
        var now = 1_000L
        val store = CctvEpgStore(ttlMs = 600L, nowMs = { now })
        store.putValid("cctv1", listOf(program("A")))

        now = 900L // 时钟回拨，age 为负
        assertNull(store.get("cctv1"))
    }

    @Test
    fun `empty response does not overwrite a valid cache`() {
        var now = 1_000L
        val store = CctvEpgStore(ttlMs = 600L, nowMs = { now })
        store.putValid("cctv1", listOf(program("A")))

        store.recordEmptyIfAbsent("cctv1")

        assertEquals(listOf(program("A")), store.programs("cctv1"))
    }

    @Test
    fun `empty response with no cache records empty hit`() {
        val store = CctvEpgStore()
        store.recordEmptyIfAbsent("cctv1")

        assertTrue(store.get("cctv1") != null)
        assertTrue(store.programs("cctv1").isEmpty())
    }

    @Test
    fun `channels are independent and switching back reuses valid cache`() {
        val store = CctvEpgStore()
        store.putValid("cctv1", listOf(program("A")))
        store.putValid("cctv5", listOf(program("B")))

        assertEquals(listOf(program("A")), store.programs("cctv1"))
        assertEquals(listOf(program("B")), store.programs("cctv5"))

        store.clear("cctv5")
        assertTrue(store.programs("cctv5").isEmpty())
        assertEquals(listOf(program("A")), store.programs("cctv1"))
    }

    @Test
    fun `clearAll empties every channel`() {
        val store = CctvEpgStore()
        store.putValid("cctv1", listOf(program("A")))
        store.putValid("cctv5", listOf(program("B")))

        store.clearAll()

        assertTrue(store.programs("cctv1").isEmpty())
        assertTrue(store.programs("cctv5").isEmpty())
    }
}
