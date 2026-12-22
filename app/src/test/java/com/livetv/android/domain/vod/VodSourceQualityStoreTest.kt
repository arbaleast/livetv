package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VodSourceQualityStoreTest {

    private fun success(
        key: VodQualityKey,
        resolveLatencyMs: Long = 100L,
        playlistLatencyMs: Long = 50L,
        ttfbMs: Long = 900L,
        ttffMs: Long = 120L,
        videoHeight: Int = 1080,
        bitrateBps: Int = 5_000_000,
        mimeType: String = "application/vnd.apple.mpegurl",
        rebufferCount: Int = 0,
        playedMs: Long = 60_000L,
    ): VodQualityObservation = VodQualityObservation(
        key = key,
        outcome = VodQualityOutcome.SUCCESS,
        resolveLatencyMs = resolveLatencyMs,
        playlistLatencyMs = playlistLatencyMs,
        ttfbMs = ttfbMs,
        ttffMs = ttffMs,
        videoWidth = 1920,
        videoHeight = videoHeight,
        bitrateBps = bitrateBps,
        mimeType = mimeType,
        rebufferCount = rebufferCount,
        playedMs = playedMs,
    )

    @Test
    fun `success stores ttfb and ttff separately with actual video quality`() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L }, minSamples = 2)
        val key = VodQualityKey("site-a", "provider-a")

        store.record(success(key))

        val stats = requireNotNull(store.get(key))
        assertEquals(120L, stats.ttffMs)
        assertEquals(900L, stats.ttfbMs)
        assertNotNull(stats.ttffMs)
        assertTrue(stats.ttffMs != stats.ttfbMs)
        assertEquals(1920, stats.videoWidth)
        assertEquals(1080, stats.videoHeight)
        assertEquals(5_000_000, stats.bitrateBps)
        assertEquals("application/vnd.apple.mpegurl", stats.mimeType)
        assertEquals(1, stats.playAttempts)
        assertEquals(1, stats.playSuccesses)
        assertEquals(1, stats.sampleCount)
        assertEquals(1.0, stats.successRate, 0.0001)
    }

    @Test
    fun `control plane latency does not count as playback success or first frame`() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L }, minSamples = 2)
        val key = VodQualityKey("site-a", "provider-a")

        store.record(
            VodQualityObservation(
                key = key,
                outcome = VodQualityOutcome.CONTROL_PLANE,
                resolveLatencyMs = 120L,
                playlistLatencyMs = 40L,
                ttfbMs = null,
                ttffMs = null,
            ),
        )

        val stats = requireNotNull(store.get(key))
        assertEquals(120L, stats.resolveLatencyMs)
        assertEquals(40L, stats.playlistLatencyMs)
        assertNull(stats.ttffMs)
        assertNull(stats.ttfbMs)
        assertEquals(0, stats.playAttempts)
        assertEquals(0, stats.playSuccesses)
        assertEquals(0, stats.sampleCount)
        assertEquals(0.0, stats.successRate, 0.0001)
    }

    @Test
    fun `min samples separates cold start from reliable history and time decay lowers evidence`() {
        var now = 0L
        val store = InMemoryVodSourceQualityStore(
            clockMs = { now },
            halfLifeMs = 1_000L,
            minSamples = 2,
        )
        val key = VodQualityKey("site-a", "provider-a")
        store.record(success(key))
        assertEquals(1, requireNotNull(store.get(key)).sampleCount)

        store.record(success(key))
        assertEquals(2, requireNotNull(store.get(key)).sampleCount)

        now = 1_000L
        val halfLife = requireNotNull(store.get(key))
        assertEquals(1, halfLife.sampleCount)
        assertEquals(1, halfLife.playAttempts)
        assertEquals(1.0, halfLife.successRate, 0.0001)

        now = 2_000L
        val old = requireNotNull(store.get(key))
        assertEquals(0, old.sampleCount)
        assertTrue(old.sampleCount < 2)
    }

    @Test
    fun `ttfb updates do not overwrite ttff`() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L })
        val key = VodQualityKey("site-a", "provider-a")
        store.record(success(key, ttfbMs = 1_000L, ttffMs = 110L))
        store.record(success(key, ttfbMs = 200L, ttffMs = 140L))

        val stats = requireNotNull(store.get(key))
        assertTrue(stats.ttffMs!! < stats.ttfbMs!!)
        assertTrue(stats.ttffMs!! in 110L..140L)
    }

    @Test
    fun `capacity eviction removes the least recently used key`() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L }, maxEntries = 2)
        val a = VodQualityKey("site-a", "a")
        val b = VodQualityKey("site-a", "b")
        val c = VodQualityKey("site-a", "c")
        store.record(success(a))
        store.record(success(b))
        assertNotNull(store.get(a)) // a becomes most recently used; b is now least recently used.

        store.record(success(c))

        assertNull(store.get(b))
        assertNotNull(store.get(a))
        assertNotNull(store.get(c))
    }

    @Test
    fun `snapshot roundtrip keeps current schema and old schema is discarded`() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L })
        val key = VodQualityKey("site-a", "provider-a")
        store.record(success(key))
        val snapshot = store.snapshot()
        val raw = VodSourceQualitySnapshotCodec.encode(snapshot)
        val decoded = VodSourceQualitySnapshotCodec.decode(raw)

        assertEquals(snapshot.schemaVersion, decoded.schemaVersion)
        assertEquals(snapshot.entries, decoded.entries)

        val old = snapshot.copy(schemaVersion = snapshot.schemaVersion - 1)
        val oldDecoded = VodSourceQualitySnapshotCodec.decode(VodSourceQualitySnapshotCodec.encode(old))
        assertTrue(oldDecoded.entries.isEmpty())
        val restored = InMemoryVodSourceQualityStore(clockMs = { 0L })
        assertFalse(restored.restore(old))
        assertNull(restored.get(key))
    }

    @Test
    fun `network timeout cancel and switch do not pollute health statistics`() {
        val store = InMemoryVodSourceQualityStore(clockMs = { 0L }, minSamples = 2)
        val key = VodQualityKey("site-a", "provider-a")
        store.record(success(key, rebufferCount = 0, playedMs = 60_000L))
        val before = requireNotNull(store.get(key))

        listOf(
            VodQualityOutcome.NETWORK_UNAVAILABLE,
            VodQualityOutcome.TIMEOUT,
            VodQualityOutcome.USER_CANCELLED,
            VodQualityOutcome.USER_SWITCHED_EPISODE,
        ).forEach { outcome ->
            store.record(
                VodQualityObservation(
                    key = key,
                    outcome = outcome,
                    resolveLatencyMs = 10L,
                    ttffMs = 1L,
                    rebufferCount = 99,
                    playedMs = 1_000L,
                ),
            )
        }

        val after = requireNotNull(store.get(key))
        assertEquals(before, after)
        assertEquals(1, after.playAttempts)
        assertEquals(1, after.playSuccesses)
        assertEquals(1, after.sampleCount)
        assertEquals(1.0, after.successRate, 0.0001)
        assertEquals(0, after.rebufferCount)
    }

    @Test
    fun `signed urls query strings and credential fields are rejected by key and observation contracts`() {
        assertThrows(IllegalArgumentException::class.java) {
            VodQualityKey("https://cdn.example.invalid", "provider-a")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodQualityKey("site-a", "provider?token=secret")
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodQualityKey("site-a", "provider-a", "bucket=token")
        }
        val key = VodQualityKey("site-a", "provider-a")
        assertThrows(IllegalArgumentException::class.java) {
            VodQualityObservation(
                key = key,
                outcome = VodQualityOutcome.SUCCESS,
                mimeType = "https://cdn.example.invalid/list.m3u8?token=secret",
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            VodQualityObservation(
                key = key,
                outcome = VodQualityOutcome.SUCCESS,
                mimeType = "application/vnd.apple.mpegurl?token=secret",
            )
        }

        val safeStore = InMemoryVodSourceQualityStore(clockMs = { 0L })
        safeStore.record(success(key))
        val unsafeRaw = VodSourceQualitySnapshotCodec.encode(safeStore.snapshot())
            .replace("application/vnd.apple.mpegurl", "https://cdn.example.invalid/list.m3u8?token=secret")
        assertTrue(VodSourceQualitySnapshotCodec.decode(unsafeRaw).entries.isEmpty())
    }
}
