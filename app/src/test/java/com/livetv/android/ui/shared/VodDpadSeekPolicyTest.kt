package com.livetv.android.ui.shared

import org.junit.Assert.assertEquals
import org.junit.Test

class VodDpadSeekPolicyTest {

    @Test
    fun short_press_commits_plus_minus_10s_and_clamps() {
        val policy = VodDpadSeekPolicy()
        assertEquals(
            VodDpadSeekPolicy.Action.None,
            policy.onDpadDown(direction = 1, repeatCount = 0, nowMs = 1_000L, currentPositionMs = 50_000L, durationMs = 100_000L),
        )
        assertEquals(
            VodDpadSeekPolicy.Action.Commit(60_000L),
            policy.onDpadUp(direction = 1, nowMs = 1_120L),
        )

        // 首尾限幅
        policy.onDpadDown(direction = -1, repeatCount = 0, nowMs = 2_000L, currentPositionMs = 4_000L, durationMs = 100_000L)
        assertEquals(VodDpadSeekPolicy.Action.Commit(0L), policy.onDpadUp(direction = -1, nowMs = 2_080L))
    }

    @Test
    fun long_press_accelerates_in_three_tiers_and_commits_once_on_up() {
        val policy = VodDpadSeekPolicy()
        val dur = 600_000L
        policy.onDpadDown(1, repeatCount = 0, nowMs = 0L, currentPositionMs = 100_000L, durationMs = dur)
        // Tier 1 (0..1200ms): +10s
        assertEquals(
            VodDpadSeekPolicy.Action.Preview(100_000L, 110_000L, 10_000L),
            policy.onDpadDown(1, repeatCount = 1, nowMs = 400L, currentPositionMs = 100_000L, durationMs = dur),
        )
        // Tier 2 (1200..2500ms): +30s
        assertEquals(
            VodDpadSeekPolicy.Action.Preview(100_000L, 140_000L, 40_000L),
            policy.onDpadDown(1, repeatCount = 2, nowMs = 1_300L, currentPositionMs = 100_000L, durationMs = dur),
        )
        // Tier 3 (>=2500ms): +60s
        assertEquals(
            VodDpadSeekPolicy.Action.Preview(100_000L, 200_000L, 100_000L),
            policy.onDpadDown(1, repeatCount = 3, nowMs = 2_600L, currentPositionMs = 100_000L, durationMs = dur),
        )
        // 反向切方向重置回第一档（-10s）
        assertEquals(
            VodDpadSeekPolicy.Action.Preview(100_000L, 190_000L, 90_000L),
            policy.onDpadDown(-1, repeatCount = 1, nowMs = 2_800L, currentPositionMs = 100_000L, durationMs = dur),
        )
        assertEquals(VodDpadSeekPolicy.Action.Commit(190_000L), policy.onDpadUp(-1, nowMs = 2_900L))
        assertEquals(VodDpadSeekPolicy.State.Idle, policy.state)
    }

    @Test
    fun back_cancels_preview_and_restores_origin() {
        val policy = VodDpadSeekPolicy()
        policy.onDpadDown(1, repeatCount = 0, nowMs = 0L, currentPositionMs = 80_000L, durationMs = 300_000L)
        policy.onDpadDown(1, repeatCount = 1, nowMs = 500L, currentPositionMs = 80_000L, durationMs = 300_000L)
        assertEquals(VodDpadSeekPolicy.Action.Cancel(80_000L), policy.onCancel())
        assertEquals(VodDpadSeekPolicy.State.Idle, policy.state)
        assertEquals(VodDpadSeekPolicy.Action.None, policy.onCancel())
    }
}
