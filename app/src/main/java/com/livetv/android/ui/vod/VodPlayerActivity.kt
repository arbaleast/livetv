package com.livetv.android.ui.vod

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.widget.SeekBar
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.livetv.android.LiveTvApplication
import com.livetv.android.R
import com.livetv.android.databinding.ActivityVodPlayerBinding
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.perf.PlaybackPerfRecorder
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodWorkSummary
import com.livetv.android.domain.vod.ui.VodEndedAction
import com.livetv.android.domain.vod.ui.VodEndedPolicy
import com.livetv.android.domain.vod.ui.VodPlaybackEvent
import com.livetv.android.domain.vod.ui.VodPlaybackUiReducer
import com.livetv.android.domain.vod.ui.VodPlaybackUiState
import com.livetv.android.domain.vod.ui.VodPlaybackViewState
import com.livetv.android.domain.vod.ui.VodRetryTextPolicy
import com.livetv.android.player.PlaybackError
import com.livetv.android.player.PlaybackState
import com.livetv.android.player.PlayerEvent
import com.livetv.android.player.PlayerManager
import com.livetv.android.player.PlayerManagerListener
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * L3 VOD 播放页（ui/vod，方案 B 独立领域，P5-2A-2）。
 *
 * 会话世代、重解析、切线与播放器生命周期仍归属 P1/P3；本页只把底层状态映射为
 * [VodPlaybackUiReducer] 的展示态，并在进程内切集时触发一次新的播放会话世代。
 * 播完态独立处理：不复用直播的断流重试或轮播连播，直播路径永不进入本页。
 */
class VodPlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVodPlayerBinding
    private lateinit var work: VodWorkSummary
    private lateinit var ordered: List<VodEpisode>
    private lateinit var playerManager: PlayerManager

    private var currentIndex: Int = 0
    private var sessionGeneration: Long = 0L
    private var state: VodPlaybackUiState = VodPlaybackUiReducer.initial(0L)
    private var progressJob: Job? = null
    private var seekingByUser = false

    private val exoPlayerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            dispatch(VodPlaybackEvent.FirstFrame(sessionGeneration))
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_ENDED -> dispatch(VodPlaybackEvent.Ended(sessionGeneration))
                Player.STATE_BUFFERING -> dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
                Player.STATE_READY -> Unit // 就绪由底层 onStateChanged 处理，保持首帧分离
                else -> Unit
            }
        }
    }

    private val managerListener = object : PlayerManagerListener {
        override fun onStateChanged(uiState: com.livetv.android.player.NativePlayerUiState) {
            when (val playback = uiState.playbackState) {
                is PlaybackState.Loading, PlaybackState.Idle -> Unit
                PlaybackState.Buffering -> dispatch(VodPlaybackEvent.Buffering(sessionGeneration))
                PlaybackState.Playing, PlaybackState.Paused -> {
                    dispatch(VodPlaybackEvent.Ready(sessionGeneration))
                    syncPlayPauseIcon(uiState.isPlaying)
                }
                is PlaybackState.Error -> {
                    if (playback.fatal) {
                        dispatch(
                            VodPlaybackEvent.Fatal(
                                sessionGeneration,
                                toStreamResolveError(playback.error),
                            ),
                        )
                    }
                }
            }
        }

        override fun onEvent(event: PlayerEvent) {
            if (event is PlayerEvent.Retrying) {
                dispatch(VodPlaybackEvent.Retrying(sessionGeneration))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val context = VodNavigationHolder.takePlayer(intent.getLongExtra(EXTRA_NAV_TOKEN, -1L))
            ?: run {
                finish()
                return
            }
        work = context.work
        ordered = context.ordered
        val selectedRef = context.selectedRef
        currentIndex = if (selectedRef != null) {
            ordered.indexOfFirst { it.ref == selectedRef }.coerceAtLeast(0)
        } else {
            0
        }

        binding = ActivityVodPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val logSink = (application as? LiveTvApplication)?.logSink ?: NoOpLogSink
        playerManager = PlayerManager(
            context = applicationContext,
            logSink = logSink,
            perfRecorder = PlaybackPerfRecorder(
                clockMs = { SystemClock.elapsedRealtime() },
                logSink = logSink,
            ),
        )
        playerManager.listener = managerListener

        binding.vodPlayerView.player = null
        playerManager.onPlayerChanged = { exo ->
            binding.vodPlayerView.player = exo
            exo?.addListener(exoPlayerListener)
        }
        // 先创建 player，再起播 VOD，保证 onPlayerChanged 回调先于首帧事件到达。
        playerManager.start(null)
        bindControls()
        playCurrent()
        startProgressLoop()
    }

    private fun bindControls() {
        binding.vodPlayerBack.setOnClickListener { finish() }
        binding.vodPlayPause.setOnClickListener {
            playerManager.togglePlayPause()
        }
        binding.vodSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = Unit
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                seekingByUser = true
            }
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekingByUser = false
                val duration = state.durationMs
                if (duration != null && duration > 0L) {
                    val target = VodPlaybackUiReducer.clampSeek(
                        seekBar?.progress?.toLong() ?: 0L,
                        duration,
                    ) ?: 0L
                    // Seek 直接作用于当前 ExoPlayer：桥接层刻意不暴露直播无关的定位能力。
                    (binding.vodPlayerView.player as? ExoPlayer)?.seekTo(target)
                }
            }
        })
        binding.vodNextEpisode.setOnClickListener { moveToEpisode(currentIndex + 1) }
        binding.vodReplay.setOnClickListener { playCurrent() }
        binding.vodBackToDetail.setOnClickListener { finish() }
    }

    /** 首次进入与切集一律从头播放（传空起始位置）；当前版本无跨进程恢复，进程内重试也从起点。 */
    private fun playCurrent() {
        if (currentIndex !in ordered.indices) return
        sessionGeneration++
        state = VodPlaybackUiReducer.initial(sessionGeneration)
        dispatch(VodPlaybackEvent.LoadStarted(sessionGeneration))
        val ref = ordered[currentIndex].ref
        playerManager.playVod(ref, VodHostWiring.sessionResolver, null)
        render()
    }

    private fun moveToEpisode(index: Int) {
        if (index !in ordered.indices) return
        currentIndex = index
        playCurrent()
    }

    private fun dispatch(event: VodPlaybackEvent) {
        state = VodPlaybackUiReducer.reduce(state, event)
        render()
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            while (isActive) {
                delay(PROGRESS_TICK_MS)
                val exo: ExoPlayer? = binding.vodPlayerView.player as? ExoPlayer
                if (exo != null && state.view != VodPlaybackViewState.ENDED) {
                    val durationRaw = exo.duration
                    val duration = if (durationRaw == androidx.media3.common.C.TIME_UNSET) null else durationRaw
                    dispatch(
                        VodPlaybackEvent.Progress(
                            sessionGeneration,
                            exo.currentPosition.coerceAtLeast(0L),
                            duration,
                        ),
                    )
                }
            }
        }
    }

    private fun render() {
        when (state.view) {
            VodPlaybackViewState.LOADING -> {
                showHint("加载中…")
                binding.vodEndedPanel.visibility = View.GONE
                binding.vodControlBar.visibility = View.VISIBLE
            }
            VodPlaybackViewState.PLAYING, VodPlaybackViewState.REBUFFERING, VodPlaybackViewState.RETRYING -> {
                showHint(
                    when (state.view) {
                        VodPlaybackViewState.REBUFFERING -> "缓冲中…"
                        VodPlaybackViewState.RETRYING -> VodRetryTextPolicy.retryingHint()
                        else -> null
                    },
                )
                binding.vodEndedPanel.visibility = View.GONE
                binding.vodControlBar.visibility = View.VISIBLE
            }
            VodPlaybackViewState.FATAL -> {
                showHint(VodRetryTextPolicy.textFor(state.fatalError), retry = { playCurrent() })
                binding.vodEndedPanel.visibility = View.GONE
                binding.vodControlBar.visibility = View.GONE
            }
            VodPlaybackViewState.ENDED -> {
                showHint(null)
                binding.vodControlBar.visibility = View.GONE
                renderEndedPanel()
            }
        }
        renderProgress()
    }

    private fun renderEndedPanel() {
        val actions = VodEndedPolicy.actions(currentIndex < ordered.lastIndex)
        binding.vodNextEpisode.visibility =
            if (VodEndedAction.NEXT_EPISODE in actions) View.VISIBLE else View.GONE
        binding.vodReplay.visibility =
            if (VodEndedAction.REPLAY in actions) View.VISIBLE else View.GONE
        binding.vodBackToDetail.visibility =
            if (VodEndedAction.BACK in actions) View.VISIBLE else View.GONE
        binding.vodEndedPanel.visibility = View.VISIBLE
    }

    private fun renderProgress() {
        val duration = state.durationMs
        val position = state.positionMs
        if (duration != null && duration > 0L && position != null) {
            binding.vodSeekBar.isEnabled = true
            val maxProgress = duration.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            binding.vodSeekBar.max = maxProgress
            if (!seekingByUser) {
                binding.vodSeekBar.progress = position.coerceAtMost(maxProgress.toLong()).toInt()
            }
            binding.vodProgressText.text = "${formatTime(position)} / ${formatTime(duration)}"
        } else {
            binding.vodSeekBar.isEnabled = false
            binding.vodProgressText.text = "--:--"
        }
    }

    private fun syncPlayPauseIcon(isPlaying: Boolean) {
        binding.vodPlayPause.setImageResource(
            if (isPlaying) R.drawable.ic_player_pause else R.drawable.ic_player_play,
        )
    }

    private fun showHint(text: String?, retry: (() -> Unit)? = null) {
        binding.vodPlayerHint.visibility = if (text == null) View.GONE else View.VISIBLE
        binding.vodPlayerHint.text = text.orEmpty()
        binding.vodPlayerHint.setOnClickListener { if (retry != null) retry() }
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = ms / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return "%02d:%02d".format(minutes, seconds)
    }

    private fun toStreamResolveError(error: PlaybackError): StreamResolveError = when (error) {
        PlaybackError.Network -> StreamResolveError.NETWORK_ERROR
        is PlaybackError.HttpStatus -> when (error.code) {
            403 -> StreamResolveError.HTTP_FORBIDDEN
            404 -> StreamResolveError.HTTP_NOT_FOUND
            429 -> StreamResolveError.HTTP_RATE_LIMITED
            else -> StreamResolveError.UNSUPPORTED_SOURCE
        }
        PlaybackError.SourceParsing -> StreamResolveError.PARSE_ERROR
        PlaybackError.Timeout -> StreamResolveError.NETWORK_ERROR
        is PlaybackError.Unknown -> StreamResolveError.PARSE_ERROR
    }

    override fun onDestroy() {
        progressJob?.cancel()
        playerManager.onPlayerChanged = null
        playerManager.listener = null
        playerManager.release()
        super.onDestroy()
    }

    companion object {
        private const val PROGRESS_TICK_MS = 500L
        const val EXTRA_NAV_TOKEN = "com.livetv.android.ui.vod.NAV_TOKEN"

        fun createIntent(context: Context, navToken: Long): Intent =
            Intent(context, VodPlayerActivity::class.java).putExtra(EXTRA_NAV_TOKEN, navToken)
    }
}
