package com.livetv.android.player

import com.livetv.android.domain.model.Channel
import com.livetv.android.util.VideoEnhanceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlayerAction] → `PlayerManager` 既有能力的转发测试（纯 JVM，无需 Robolectric / Media3）。
 *
 * 断言口径：一个意图**只**触发一个能力方法，且参数原样透传；
 * 宿主层意图（切台 / 收藏）不得触碰桥接层任何能力。
 */
class PlayerActionDispatchTest {

    /** 记录型能力桩：把每次调用写成 `方法名[:参数]`，便于整体比对。 */
    private class RecordingControls : PlayerActionRouter.Controls {
        val calls = mutableListOf<String>()

        override fun togglePlayPause() {
            calls += "togglePlayPause"
        }

        override fun selectChannel(channel: Channel) {
            calls += "selectChannel:${channel.id}"
        }

        override fun reload() {
            calls += "reload"
        }

        override fun setVideoEnhanceMode(mode: VideoEnhanceMode) {
            calls += "setVideoEnhanceMode:${mode.name}"
        }

        override fun setAdAutoMuteEnabled(enabled: Boolean) {
            calls += "setAdAutoMuteEnabled:$enabled"
        }

        override fun notifyUserVolumeOverride() {
            calls += "notifyUserVolumeOverride"
        }
    }

    private fun sampleChannel(id: String = "cctv1"): Channel = Channel(
        id = id,
        name = "CCTV-1",
        description = "",
        streamUrl = "https://example.invalid/$id.m3u8",
    )

    private fun dispatchAndRecord(action: PlayerAction): List<String> {
        val controls = RecordingControls()
        PlayerActionRouter(controls).dispatch(action)
        return controls.calls
    }

    @Test
    fun `play pause maps to togglePlayPause only`() {
        assertEquals(listOf("togglePlayPause"), dispatchAndRecord(PlayerAction.PlayPause))
    }

    @Test
    fun `select channel maps to switchChannel with the same channel`() {
        val channel = sampleChannel("mgtv-9")
        assertEquals(
            listOf("selectChannel:mgtv-9"),
            dispatchAndRecord(PlayerAction.SelectChannel(channel)),
        )
    }

    @Test
    fun `reload maps to manual reset`() {
        assertEquals(listOf("reload"), dispatchAndRecord(PlayerAction.Reload))
    }

    @Test
    fun `set video enhance passes the exact mode`() {
        VideoEnhanceMode.entries.forEach { mode ->
            assertEquals(
                listOf("setVideoEnhanceMode:${mode.name}"),
                dispatchAndRecord(PlayerAction.SetVideoEnhance(mode)),
            )
        }
    }

    @Test
    fun `set ad auto mute passes both booleans`() {
        assertEquals(
            listOf("setAdAutoMuteEnabled:true"),
            dispatchAndRecord(PlayerAction.SetAdAutoMute(true)),
        )
        assertEquals(
            listOf("setAdAutoMuteEnabled:false"),
            dispatchAndRecord(PlayerAction.SetAdAutoMute(false)),
        )
    }

    @Test
    fun `notify user volume override maps to its own capability`() {
        assertEquals(
            listOf("notifyUserVolumeOverride"),
            dispatchAndRecord(PlayerAction.NotifyUserVolumeOverride),
        )
    }

    @Test
    fun `host scoped intents never reach the bridge layer`() {
        assertTrue(dispatchAndRecord(PlayerAction.SwitchChannel(direction = 1)).isEmpty())
        assertTrue(dispatchAndRecord(PlayerAction.SwitchChannel(direction = -1)).isEmpty())
        assertTrue(dispatchAndRecord(PlayerAction.ToggleFavorite).isEmpty())
    }
}
