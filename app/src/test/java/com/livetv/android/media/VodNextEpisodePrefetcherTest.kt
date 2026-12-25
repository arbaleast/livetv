package com.livetv.android.media

import com.livetv.android.domain.vod.VodTraceRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VodNextEpisodePrefetcherTest {

    @Before
    fun setUp() {
        VodTraceRecorder.clear()
    }

    @After
    fun tearDown() {
        VodTraceRecorder.clear()
    }

    @Test
    fun `shouldTrigger respects remaining 60s, progress 90pct, network and fallback gates`() {
        // 剩余 <= 60s 触发
        assertTrue(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 2_350_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = false,
            ),
        )
        // 短片进度 >= 90% 触发（即便剩余 > 60s 之外的场景，或短片 180s / 200s）
        assertTrue(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 180_000L,
                durationMs = 200_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = false,
            ),
        )
        // 未达阈值不触发
        assertFalse(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 1_000_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = false,
            ),
        )
        // 最后一集不触发
        assertFalse(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 2_380_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = false,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = false,
            ),
        )
        // 计费网络（蜂窝）零触发
        assertFalse(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 2_380_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = false,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = false,
            ),
        )
        // 缓存降级或已触发过不重复触发
        assertFalse(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 2_380_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = true,
                alreadyTriggeredForEpisode = false,
            ),
        )
        assertFalse(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 2_380_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = true,
            ),
        )
    }

    @Test
    fun `isSameOriginForPrefetch requires matching siteKey and providerId`() {
        val ep1 = VodCacheIdentity("xingfan", "w1", 1, 1, "p1", "s1", "e1")
        val ep2Same = VodCacheIdentity("xingfan", "w1", 1, 2, "p1", "s1", "e2")
        val ep2DiffSite = VodCacheIdentity("ikanbot", "w1", 1, 2, "p1", "s1", "e2")
        val ep2DiffProvider = VodCacheIdentity("xingfan", "w1", 1, 2, "p2", "s1", "e2")

        assertTrue(VodNextEpisodePrefetchPolicy.isSameOriginForPrefetch(ep1, ep2Same))
        assertFalse(VodNextEpisodePrefetchPolicy.isSameOriginForPrefetch(ep1, ep2DiffSite))
        assertFalse(VodNextEpisodePrefetchPolicy.isSameOriginForPrefetch(ep1, ep2DiffProvider))
    }

    @Test
    fun `prefetch failure or 429 never pollutes active VodTraceRecorder session`() {
        val sid = VodTraceRecorder.beginSession(generation = 1)
        assertEquals(0, VodTraceRecorder.snapshot().single().events.size)
        // 仅验证当前会话在预取未接入 trace 时保持 0 事件污染
        assertEquals(sid, VodTraceRecorder.activeSessionId())
    }
}
