package com.livetv.android.player

import com.livetv.android.domain.model.Channel
import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.util.VideoEnhanceRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [NativePlayerUiState] 快照与字段级 diff 的纯 JVM 测试。
 *
 * 重点验证两件事：
 * 1. 快照字段与旧回调语义一致（播放状态 / 重试 / 广告静音 / 超分 / 播放意图）；
 * 2. 宿主用 `xxxChangedFrom` 去重时**不误触发**——没变的字段不会引发重绘。
 */
class NativePlayerUiStateTest {

    private fun channel(id: String = "cctv1"): Channel = Channel(
        id = id,
        name = "CCTV-1",
        description = "",
        streamUrl = "https://example.invalid/$id.m3u8",
    )

    private fun snapshot(
        channel: Channel? = null,
        playbackState: PlaybackState = PlaybackState.Idle,
        retryState: RetryPolicy.RetryState = RetryPolicy.RetryState(),
        adMuteState: AdMuteStateMachine.State = AdMuteStateMachine.State(),
        videoEnhanceMode: VideoEnhanceMode = VideoEnhanceMode.OFF,
        isPlaying: Boolean = false,
        videoInfo: VideoInfoSnapshot? = null,
    ) = NativePlayerUiState(
        channel = channel,
        playbackState = playbackState,
        retryState = retryState,
        adMuteState = adMuteState,
        videoEnhanceMode = videoEnhanceMode,
        isPlaying = isPlaying,
        videoInfo = videoInfo,
    )

    private fun adMutedState() = AdMuteStateMachine.State(
        status = AdMuteStateMachine.Status.MUTED_BY_AD,
        targetVolume = 0f,
        detectedKeyword = "广告",
        lastHitAtMs = 1_000L,
    )

    private fun videoInfo(renderedFrames: Int = 10) = VideoInfoSnapshot(
        inputWidth = 1920,
        inputHeight = 1080,
        outputWidth = 1920,
        outputHeight = 1080,
        formatFps = 25f,
        codecMime = "video/avc",
        videoCodecs = "avc1.640028",
        bitrateBps = 4_000_000,
        audioMime = "audio/mp4a-latm",
        audioCodecs = "mp4a.40.2",
        audioBitrateBps = 128_000,
        renderedFrames = renderedFrames,
        droppedFrames = 0,
        bufferedMs = 1_500L,
        streamHost = "example.invalid",
        streamType = "HLS",
        enhanceMode = VideoEnhanceMode.OFF,
        enhanceRuntime = VideoEnhanceRuntimeState.OFF,
    )

    @Test
    fun `snapshot keeps every field as provided`() {
        val channel = channel()
        val retryState = RetryPolicy.RetryState(sourceIndex = 1, retryCount = 2, candidateCount = 3)
        val adState = adMutedState()
        val info = videoInfo()

        val state = snapshot(
            channel = channel,
            playbackState = PlaybackState.Buffering,
            retryState = retryState,
            adMuteState = adState,
            videoEnhanceMode = VideoEnhanceMode.STRONG,
            isPlaying = true,
            videoInfo = info,
        )

        assertEquals(channel, state.channel)
        assertEquals(PlaybackState.Buffering, state.playbackState)
        assertEquals(retryState, state.retryState)
        assertEquals(adState, state.adMuteState)
        assertEquals(VideoEnhanceMode.STRONG, state.videoEnhanceMode)
        assertTrue(state.isPlaying)
        assertEquals(info, state.videoInfo)
    }

    @Test
    fun `defaults describe an idle player without channel`() {
        val state = NativePlayerUiState()

        assertEquals(null, state.channel)
        assertEquals(PlaybackState.Idle, state.playbackState)
        assertEquals(RetryPolicy.RetryState(), state.retryState)
        assertEquals(VideoEnhanceMode.OFF, state.videoEnhanceMode)
        assertFalse(state.isPlaying)
        assertEquals(null, state.videoInfo)
        assertFalse(state.isAdMuted)
        assertFalse(state.isError)
    }

    @Test
    fun `ad muted flag follows the state machine status`() {
        assertTrue(snapshot(adMuteState = adMutedState()).isAdMuted)
        assertFalse(
            snapshot(
                adMuteState = AdMuteStateMachine.State(
                    status = AdMuteStateMachine.Status.USER_OVERRIDDEN_COOLDOWN,
                    targetVolume = 1f,
                ),
            ).isAdMuted,
        )
        assertFalse(
            snapshot(
                adMuteState = AdMuteStateMachine.State(status = AdMuteStateMachine.Status.MONITORING),
            ).isAdMuted,
        )
    }

    @Test
    fun `error flag covers fatal and non fatal errors`() {
        assertTrue(
            snapshot(playbackState = PlaybackState.Error(PlaybackError.Network)).isError,
        )
        assertTrue(
            snapshot(
                playbackState = PlaybackState.Error(PlaybackError.HttpStatus(403), fatal = true),
            ).isError,
        )
        assertFalse(snapshot(playbackState = PlaybackState.Loading).isError)
    }

    @Test
    fun `channel diff only fires for a different channel value`() {
        val first = snapshot(channel = channel("cctv1"))
        val same = snapshot(channel = channel("cctv1"))
        val other = snapshot(channel = channel("cctv2"))

        assertFalse(same.channelChangedFrom(first))
        assertTrue(other.channelChangedFrom(first))
        // 首次推送（previous == null）且频道仍为空时不触发频道渲染
        assertFalse(snapshot().channelChangedFrom(null))
        assertTrue(first.channelChangedFrom(null))
    }

    @Test
    fun `playback diff ignores retry only and ad mute only changes`() {
        val base = snapshot(playbackState = PlaybackState.Playing, isPlaying = true)

        val retryOnly = base.copy(retryState = RetryPolicy.RetryState(retryCount = 1))
        val adOnly = base.copy(adMuteState = adMutedState())
        val modeOnly = base.copy(videoEnhanceMode = VideoEnhanceMode.STRONG)

        assertFalse(retryOnly.playbackChangedFrom(base))
        assertFalse(adOnly.playbackChangedFrom(base))
        assertFalse(modeOnly.playbackChangedFrom(base))
        assertTrue(base.playbackChangedFrom(null))
    }

    @Test
    fun `playback diff fires when state or play intent changes`() {
        val playing = snapshot(playbackState = PlaybackState.Playing, isPlaying = true)
        val paused = snapshot(playbackState = PlaybackState.Paused, isPlaying = false)
        val sameStateOtherIntent = snapshot(playbackState = PlaybackState.Playing, isPlaying = false)

        assertTrue(paused.playbackChangedFrom(playing))
        assertTrue(sameStateOtherIntent.playbackChangedFrom(playing))
        assertFalse(playing.playbackChangedFrom(playing))
    }

    @Test
    fun `ad mute diff only fires when the muted verdict flips`() {
        val monitoring = snapshot(
            adMuteState = AdMuteStateMachine.State(status = AdMuteStateMachine.Status.MONITORING),
        )
        val muted = snapshot(adMuteState = adMutedState())
        val mutedAgain = snapshot(
            adMuteState = adMutedState().copy(detectedKeyword = "促销"),
        )

        assertTrue(muted.adMuteChangedFrom(monitoring))
        assertTrue(monitoring.adMuteChangedFrom(muted))
        // 仍是"被广告静音"，只是命中词变了：胶囊不需要重绘
        assertFalse(mutedAgain.adMuteChangedFrom(muted))
        assertTrue(monitoring.adMuteChangedFrom(null))
    }

    @Test
    fun `video info diff only fires when the snapshot really changes`() {
        val first = snapshot(videoInfo = videoInfo(renderedFrames = 10))
        val sameValues = snapshot(videoInfo = videoInfo(renderedFrames = 10))
        val advanced = snapshot(videoInfo = videoInfo(renderedFrames = 25))

        assertFalse(sameValues.videoInfoChangedFrom(first))
        assertTrue(advanced.videoInfoChangedFrom(first))
        assertTrue(first.videoInfoChangedFrom(null))
        // 首次推送一律视为"变化"，与其它 diff 判定口径一致（宿主侧对空信息条天然幂等）
        assertTrue(snapshot().videoInfoChangedFrom(null))
    }

    @Test
    fun `video enhance mode is carried by the snapshot`() {
        val off = snapshot(videoEnhanceMode = VideoEnhanceMode.OFF)
        val strong = snapshot(videoEnhanceMode = VideoEnhanceMode.STRONG)

        assertEquals(VideoEnhanceMode.OFF, off.videoEnhanceMode)
        assertEquals(VideoEnhanceMode.STRONG, strong.videoEnhanceMode)
        // 超分档位不属于播放状态 diff 的判据：切档不应触发整页重绘
        assertFalse(strong.playbackChangedFrom(off))
    }
}
