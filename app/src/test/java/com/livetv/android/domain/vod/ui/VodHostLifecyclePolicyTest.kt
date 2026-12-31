package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodHostLifecyclePolicyTest {

    @Test
    fun `background stop excludes configuration changes and picture in picture`() {
        assertTrue(VodHostLifecyclePolicy.shouldRunBackgroundStop(false, false))
        assertFalse(VodHostLifecyclePolicy.shouldRunBackgroundStop(true, false))
        assertFalse(VodHostLifecyclePolicy.shouldRunBackgroundStop(false, true))
    }

    @Test
    fun `render and progress ticks require foreground and started lifecycle`() {
        assertTrue(VodHostLifecyclePolicy.shouldRender(hostForeground = true, lifecycleStarted = true))
        assertFalse(VodHostLifecyclePolicy.shouldRender(hostForeground = false, lifecycleStarted = true))
        assertFalse(VodHostLifecyclePolicy.shouldRender(hostForeground = true, lifecycleStarted = false))
        assertTrue(VodHostLifecyclePolicy.shouldRunProgressTicks(hostForeground = true, lifecycleStarted = true))
        assertFalse(VodHostLifecyclePolicy.shouldRunProgressTicks(hostForeground = false, lifecycleStarted = true))
    }

    @Test
    fun `only searching metadata path without active episode ref is recorded as interrupted`() {
        assertTrue(
            VodHostLifecyclePolicy.shouldInterruptMetadataLookup(
                progressiveSearching = true,
                progressiveSessionActive = true,
                hasActiveEpisodeRef = false,
                hasTerminalFailure = false,
            ),
        )
        assertFalse(
            VodHostLifecyclePolicy.shouldInterruptMetadataLookup(
                progressiveSearching = false,
                progressiveSessionActive = true,
                hasActiveEpisodeRef = false,
                hasTerminalFailure = false,
            ),
        )
        assertFalse(
            VodHostLifecyclePolicy.shouldInterruptMetadataLookup(
                progressiveSearching = true,
                progressiveSessionActive = true,
                hasActiveEpisodeRef = true,
                hasTerminalFailure = false,
            ),
        )
        assertFalse(
            VodHostLifecyclePolicy.shouldInterruptMetadataLookup(
                progressiveSearching = true,
                progressiveSessionActive = true,
                hasActiveEpisodeRef = false,
                hasTerminalFailure = true,
            ),
        )
    }

    @Test
    fun `foreground resume prefers prepared playback then interrupted lookup then direct resolve`() {
        assertEquals(
            VodHostLifecyclePolicy.ForegroundResumeAction.NONE,
            VodHostLifecyclePolicy.decideForegroundResume(
                hostWasBackgrounded = false,
                hasTerminalFailure = false,
                playerResumedPreparedPlayback = false,
                interruptedMetadataLookup = true,
                interruptedLookupSessionMatches = true,
                hasActiveEpisodeRef = false,
                sessionCurrent = true,
            ),
        )
        assertEquals(
            VodHostLifecyclePolicy.ForegroundResumeAction.RESPECT_PLAYER_RESUME,
            VodHostLifecyclePolicy.decideForegroundResume(
                hostWasBackgrounded = true,
                hasTerminalFailure = false,
                playerResumedPreparedPlayback = true,
                interruptedMetadataLookup = true,
                interruptedLookupSessionMatches = true,
                hasActiveEpisodeRef = true,
                sessionCurrent = true,
            ),
        )
        assertEquals(
            VodHostLifecyclePolicy.ForegroundResumeAction.RESTART_METADATA_LOOKUP,
            VodHostLifecyclePolicy.decideForegroundResume(
                hostWasBackgrounded = true,
                hasTerminalFailure = false,
                playerResumedPreparedPlayback = false,
                interruptedMetadataLookup = true,
                interruptedLookupSessionMatches = true,
                hasActiveEpisodeRef = false,
                sessionCurrent = true,
            ),
        )
        assertEquals(
            VodHostLifecyclePolicy.ForegroundResumeAction.RESTART_DIRECT_RESOLUTION,
            VodHostLifecyclePolicy.decideForegroundResume(
                hostWasBackgrounded = true,
                hasTerminalFailure = false,
                playerResumedPreparedPlayback = false,
                interruptedMetadataLookup = true,
                interruptedLookupSessionMatches = true,
                hasActiveEpisodeRef = true,
                sessionCurrent = true,
            ),
        )
        assertEquals(
            VodHostLifecyclePolicy.ForegroundResumeAction.NONE,
            VodHostLifecyclePolicy.decideForegroundResume(
                hostWasBackgrounded = true,
                hasTerminalFailure = true,
                playerResumedPreparedPlayback = false,
                interruptedMetadataLookup = true,
                interruptedLookupSessionMatches = true,
                hasActiveEpisodeRef = true,
                sessionCurrent = true,
            ),
        )
    }

    @Test
    fun `preparation outcome is accepted only for same current session and episode`() {
        assertTrue(
            VodHostLifecyclePolicy.shouldAcceptPreparationOutcome(
                sessionCurrent = true,
                currentEpisodeIndex = 1,
                preparationEpisodeIndex = 1,
            ),
        )
        assertFalse(
            VodHostLifecyclePolicy.shouldAcceptPreparationOutcome(
                sessionCurrent = true,
                currentEpisodeIndex = 2,
                preparationEpisodeIndex = 1,
            ),
        )
        assertFalse(
            VodHostLifecyclePolicy.shouldAcceptPreparationOutcome(
                sessionCurrent = false,
                currentEpisodeIndex = 1,
                preparationEpisodeIndex = 1,
            ),
        )
    }
}
