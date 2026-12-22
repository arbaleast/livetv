package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class VodTimelineContinuityPolicyTest {

    private fun input(
        identityExactMatch: Boolean = true,
        sameSourceRefetch: Boolean = false,
        oldDurationMs: Long? = 100_000L,
        newDurationMs: Long? = 110_000L,
        positionMs: Long = 50_000L,
        toleranceMs: Long = 15_000L,
        evidence: Boolean = false,
    ): VodTimelineContinuityInput = VodTimelineContinuityInput(
        identityExactMatch = identityExactMatch,
        sameSourceRefetch = sameSourceRefetch,
        oldDurationMs = oldDurationMs,
        newDurationMs = newDurationMs,
        positionMs = positionMs,
        durationToleranceMs = toleranceMs,
        timelineEvidenceVerified = evidence,
    )

    @Test
    fun `same source refetch within duration tolerance resumes with notice`() {
        val action = VodTimelineContinuityPolicy.decide(
            input(sameSourceRefetch = true, evidence = false),
        )
        assertEquals(VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE, action)
    }

    @Test
    fun `cross source with only close total duration and no timeline evidence does not silently seek`() {
        val action = VodTimelineContinuityPolicy.decide(
            input(sameSourceRefetch = false, evidence = false),
        )
        assertNotEquals(VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE, action)
        assertEquals(VodTimelineContinuityAction.REQUIRE_USER_CONFIRM, action)
    }

    @Test
    fun `cross source with verified timeline evidence resumes only when position is valid`() {
        val valid = VodTimelineContinuityPolicy.decide(
            input(sameSourceRefetch = false, evidence = true),
        )
        assertEquals(VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE, valid)

        val beyondNewDuration = VodTimelineContinuityPolicy.decide(
            input(
                sameSourceRefetch = false,
                evidence = true,
                positionMs = 110_000L,
            ),
        )
        assertNotEquals(VodTimelineContinuityAction.RESUME_AT_POSITION_WITH_NOTICE, beyondNewDuration)
        assertEquals(VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE, beyondNewDuration)
    }

    @Test
    fun `duration mismatch or missing duration never resumes cross source`() {
        val mismatch = VodTimelineContinuityPolicy.decide(
            input(
                sameSourceRefetch = false,
                oldDurationMs = 200_000L,
                newDurationMs = 110_000L,
                evidence = true,
            ),
        )
        val missing = VodTimelineContinuityPolicy.decide(
            input(
                sameSourceRefetch = false,
                oldDurationMs = null,
                evidence = true,
            ),
        )
        assertEquals(VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE, mismatch)
        assertEquals(VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE, missing)
    }

    @Test
    fun `non exact identity refuses automatic failover or resume`() {
        val action = VodTimelineContinuityPolicy.decide(
            input(identityExactMatch = false, sameSourceRefetch = true, evidence = true),
        )
        assertEquals(VodTimelineContinuityAction.REQUIRE_USER_CONFIRM, action)
    }

    @Test
    fun `same source with duration outside tolerance restarts instead of seeking`() {
        val action = VodTimelineContinuityPolicy.decide(
            input(
                sameSourceRefetch = true,
                oldDurationMs = 100_000L,
                newDurationMs = 130_000L,
            ),
        )
        assertEquals(VodTimelineContinuityAction.RESTART_FROM_START_WITH_NOTICE, action)
    }
}
