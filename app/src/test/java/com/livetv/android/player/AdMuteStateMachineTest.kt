package com.livetv.android.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdMuteStateMachineTest {

    @Test
    fun `disabled state ignores signals and keeps full volume`() {
        val sm = AdMuteStateMachine()
        assertEquals(AdMuteStateMachine.Status.DISABLED, sm.state.status)
        assertEquals(1.0f, sm.state.targetVolume, 0.001f)

        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "立即下单", score = 0.99f, isSpeech = true, timestampMs = 1_000L),
                strongKeyword = true,
            ),
        )
        assertEquals(AdMuteStateMachine.Status.DISABLED, sm.state.status)
        assertEquals(1.0f, sm.state.targetVolume, 0.001f)
    }

    @Test
    fun `strong keyword mutes immediately and unmutes after 8s without hits`() {
        val sm = AdMuteStateMachine()
        sm.onEvent(AdMuteStateMachine.Event.SetEnabled(true))
        assertEquals(AdMuteStateMachine.Status.MONITORING, sm.state.status)

        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "拨打热线", score = 0.70f, isSpeech = true, timestampMs = 10_000L),
                strongKeyword = true,
            ),
        )
        assertEquals(AdMuteStateMachine.Status.MUTED_BY_AD, sm.state.status)
        assertEquals(0.0f, sm.state.targetVolume, 0.001f)
        assertEquals("拨打热线", sm.state.detectedKeyword)

        // 7.9s later: still muted
        sm.onEvent(AdMuteStateMachine.Event.Tick(17_900L))
        assertEquals(AdMuteStateMachine.Status.MUTED_BY_AD, sm.state.status)

        // New hit at 15s extends unmute deadline to 23s
        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "限时特惠", score = 0.90f, isSpeech = true, timestampMs = 15_000L),
                strongKeyword = true,
            ),
        )
        sm.onEvent(AdMuteStateMachine.Event.Tick(22_500L))
        assertEquals(AdMuteStateMachine.Status.MUTED_BY_AD, sm.state.status)

        // 8s after last hit (23s): unmutes back to MONITORING
        sm.onEvent(AdMuteStateMachine.Event.Tick(23_000L))
        assertEquals(AdMuteStateMachine.Status.MONITORING, sm.state.status)
        assertEquals(1.0f, sm.state.targetVolume, 0.001f)
        assertNull(sm.state.detectedKeyword)
    }

    @Test
    fun `weak keyword requires multiple hits within sliding window`() {
        val sm = AdMuteStateMachine(weakHitWindowMs = 10_000L, weakHitThreshold = 2)
        sm.onEvent(AdMuteStateMachine.Event.SetEnabled(true))

        // First weak hit at t=1000: stays MONITORING
        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "官网", score = 0.55f, isSpeech = true, timestampMs = 1_000L),
                strongKeyword = false,
            ),
        )
        assertEquals(AdMuteStateMachine.Status.MONITORING, sm.state.status)

        // Hit at t=12000 (> 10s later): first hit expired, still MONITORING
        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "官网", score = 0.55f, isSpeech = true, timestampMs = 12_000L),
                strongKeyword = false,
            ),
        )
        assertEquals(AdMuteStateMachine.Status.MONITORING, sm.state.status)

        // Hit at t=15000 (within 10s of t=12000): transitions to MUTED_BY_AD
        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "优惠", score = 0.60f, isSpeech = true, timestampMs = 15_000L),
                strongKeyword = false,
            ),
        )
        assertEquals(AdMuteStateMachine.Status.MUTED_BY_AD, sm.state.status)
        assertEquals(0.0f, sm.state.targetVolume, 0.001f)
    }

    @Test
    fun `user volume override unmutes immediately and enforces cooldown`() {
        val sm = AdMuteStateMachine(cooldownMs = 30_000L)
        sm.onEvent(AdMuteStateMachine.Event.SetEnabled(true))
        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "立即抢购", score = 0.92f, isSpeech = true, timestampMs = 5_000L),
                strongKeyword = true,
            ),
        )
        assertEquals(AdMuteStateMachine.Status.MUTED_BY_AD, sm.state.status)

        // User adjusts volume -> immediately unmuted & enters cooldown until 36_000L
        sm.onEvent(AdMuteStateMachine.Event.UserVolumeOverride(nowMs = 6_000L))
        assertEquals(AdMuteStateMachine.Status.USER_OVERRIDDEN_COOLDOWN, sm.state.status)
        assertEquals(1.0f, sm.state.targetVolume, 0.001f)

        // Strong hit during cooldown must be ignored
        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "立即抢购", score = 0.99f, isSpeech = true, timestampMs = 20_000L),
                strongKeyword = true,
            ),
        )
        assertEquals(AdMuteStateMachine.Status.USER_OVERRIDDEN_COOLDOWN, sm.state.status)
        assertEquals(1.0f, sm.state.targetVolume, 0.001f)

        // After cooldown expires -> back to MONITORING and can mute again
        sm.onEvent(AdMuteStateMachine.Event.Tick(36_000L))
        assertEquals(AdMuteStateMachine.Status.MONITORING, sm.state.status)
        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "立即抢购", score = 0.95f, isSpeech = true, timestampMs = 37_000L),
                strongKeyword = true,
            ),
        )
        assertEquals(AdMuteStateMachine.Status.MUTED_BY_AD, sm.state.status)
    }

    @Test
    fun `channel switch and stop force reset mute and cooldown`() {
        val sm = AdMuteStateMachine()
        sm.onEvent(AdMuteStateMachine.Event.SetEnabled(true))
        sm.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                AdAudioSignal(keyword = "免费领取", score = 0.90f, isSpeech = true, timestampMs = 1_000L),
                strongKeyword = true,
            ),
        )
        assertEquals(AdMuteStateMachine.Status.MUTED_BY_AD, sm.state.status)

        sm.onEvent(AdMuteStateMachine.Event.ChannelSwitched)
        assertEquals(AdMuteStateMachine.Status.MONITORING, sm.state.status)
        assertEquals(1.0f, sm.state.targetVolume, 0.001f)

        sm.onEvent(AdMuteStateMachine.Event.UserVolumeOverride(nowMs = 2_000L))
        sm.onEvent(AdMuteStateMachine.Event.Stopped)
        assertEquals(AdMuteStateMachine.Status.MONITORING, sm.state.status)
        assertEquals(1.0f, sm.state.targetVolume, 0.001f)

        sm.onEvent(AdMuteStateMachine.Event.SetEnabled(false))
        assertEquals(AdMuteStateMachine.Status.DISABLED, sm.state.status)
        assertEquals(1.0f, sm.state.targetVolume, 0.001f)
    }
}
