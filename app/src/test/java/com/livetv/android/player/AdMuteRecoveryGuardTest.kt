package com.livetv.android.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** R-02 源码契约守卫：播放失败/重置/重建路径不得把广告静音 tick 一并清掉。 */
class AdMuteRecoveryGuardTest {

    private val source: String by lazy {
        File("src/main/java/com/livetv/android/player/PlayerManager.kt").readText(Charsets.UTF_8)
    }

    @Test
    fun `player manager never clears all retry handler callbacks`() {
        assertFalse(source.contains("removeCallbacksAndMessages(null)"))
        assertTrue(source.contains("removeCallbacksAndMessages(playbackTaskToken)"))
        assertTrue(source.contains("postAtTime("))
    }

    @Test
    fun `reset and rebuild paths resynchronize mute state and volume`() {
        assertTrue(source.contains("resetAdMuteState(AdMuteStateMachine.Event.ChannelSwitched)"))
        assertTrue(source.contains("resyncAdMuteState()"))

        val manualReset = source.substringAfter("fun manualReset()", "")
            .substringBefore("\n    }", "")
        assertTrue(manualReset.contains("cancelPendingPlaybackTasks()"))
        assertTrue(manualReset.contains("resetAdMuteState(AdMuteStateMachine.Event.ChannelSwitched)"))

        val fastFail = source.substringAfter("private fun handleFastFail(", "")
            .substringBefore("\n    }", "")
        assertTrue(fastFail.contains("cancelPendingPlaybackTasks()"))
        assertTrue(fastFail.contains("resetAdMuteState(AdMuteStateMachine.Event.ChannelSwitched)"))

        val dispatch = source.substringAfter("private fun dispatch(event: PlaybackEvent)", "")
            .substringBefore("\n    }", "")
        assertTrue(dispatch.contains("if (event is PlaybackEvent.Fatal)"))
        assertTrue(dispatch.contains("resetAdMuteState(AdMuteStateMachine.Event.ChannelSwitched)"))

        val reset = source.substringAfter("private fun resetAdMuteState(", "")
            .substringBefore("\n    }", "")
        assertTrue(reset.contains("player?.volume = next.targetVolume"))
        assertTrue(reset.contains("retryHandler.removeCallbacks(adMuteTickRunnable)"))
    }

    @Test
    fun `ad mute state machine restores full volume after fatal and channel switch`() {
        val sm = AdMuteStateMachine()
        sm.onEvent(AdMuteStateMachine.Event.SetEnabled(true))
        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "立即下单", score = 0.99f, isSpeech = true, timestampMs = 1_000L),
                strongKeyword = true,
            ),
        )
        assertEquals(AdMuteStateMachine.Status.MUTED_BY_AD, sm.state.status)
        sm.onEvent(AdMuteStateMachine.Event.ChannelSwitched)
        assertEquals(AdMuteStateMachine.Status.MONITORING, sm.state.status)
        assertEquals(AdMuteStateMachine.VOLUME_FULL, sm.state.targetVolume, 0.001f)
    }
}
