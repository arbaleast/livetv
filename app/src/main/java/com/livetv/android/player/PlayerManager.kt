package com.livetv.android.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.effect.GlEffect
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.livetv.android.domain.logging.LogSanitizer
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.perf.PerfEngine
import com.livetv.android.domain.perf.PlaybackPerfRecorder
import com.livetv.android.domain.perf.SelfHealEvent
import com.livetv.android.domain.stream.SessionGenerationGate
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.stream.AutoAdvanceDecision
import com.livetv.android.domain.stream.Clock
import com.livetv.android.domain.stream.MonotonicClock
import com.livetv.android.domain.stream.StaticStreamResolver
import com.livetv.android.domain.stream.StreamRefreshCoordinator
import com.livetv.android.domain.stream.StreamResolver
import com.livetv.android.domain.stream.StreamTypeDetector
import com.livetv.android.domain.stream.VodAutoAdvancePolicy
import com.livetv.android.media.AdAudioTapProcessor
import com.livetv.android.media.Anime4kCnnGlEffect
import com.livetv.android.media.CasGlEffect
import com.livetv.android.media.CctvDecryptDataSourceFactory
import com.livetv.android.media.CctvNativeDecryptor
import com.livetv.android.media.NoRetryOnClientErrorPolicy
import com.livetv.android.media.ScopedHeaderDataSourceFactory
import com.livetv.android.media.VodCacheIdentity
import com.livetv.android.media.VodCacheKeyFactory
import com.livetv.android.media.VodCacheProjectionContext
import com.livetv.android.media.VodCacheProjectionSnapshot
import com.livetv.android.media.VodCacheExceptionMatcher
import com.livetv.android.media.VodCacheFallbackPolicy
import com.livetv.android.media.VodCacheStreamClassifier
import com.livetv.android.media.VodHlsDataSourceFactory
import com.livetv.android.media.VodMediaCache
import com.livetv.android.media.VodNonRedirectingHttpDataSourceFactory
import com.livetv.android.media.VodUrlValidatingDataSourceFactory
import com.livetv.android.util.VideoEnhanceBypassReason
import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.util.VideoEnhancePolicy
import com.livetv.android.util.VideoEnhanceRuntimeState
import com.livetv.android.util.VideoEnhanceRuntimeStatus
import com.livetv.android.util.VideoEnhanceRuntimeTracker
import com.livetv.android.util.resolveInitializingBypass
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodLineSelectionPolicy
import com.livetv.android.domain.vod.VodOneShotManifestHandoff
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodSessionController
import com.livetv.android.domain.vod.VodSourceResolver
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import com.livetv.android.domain.vod.ui.VodBackgroundPlaybackGate
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Media3 桥接层（Android / Media3 专用）。
 *
 * 职责：
 * - 持有并复用**同一个** `ExoPlayer` 实例（`onStart` → `onStop` 期间切台/切源/重试**不重建**）；
 * - 按频道的 `headers` 构建 `DataSource`（请求头只走 DataSource 层，不走 `setMediaItem`）；
 * - 把 Media3 回调翻译成纯策略层事件，交给 [PlaybackReducer]；
 * - 用独立的 `retryHandler` 调度重试延时，切台 / 手动重连 / `onStop` 时清理待执行任务。
 *
 * 对外只有**一个观察口** [listener]（[NativePlayerUiState] 快照 + [PlayerEvent] 一次性事件）
 * 与**一个控制口** [dispatch]（[PlayerAction]）。旧的 5 个状态/提示回调已删除，
 * 仅保留 [onPlayerChanged]（Surface 绑定必需，是唯一携带 Media3 类型的回调）。
 *
 * 纯策略逻辑（重试与主备源切换）全部在 [RetryPolicy] 中，本类只负责调度。
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlayerManager(
    context: Context,
    /**
     * 播放会话解析器：普通 IPTV 用 [StaticStreamResolver]（行为与改造前一致），
     * 动态签名地址（如 MGTV）由具体实现解析出带有效期的会话。
     */
    private val streamResolver: StreamResolver = StaticStreamResolver,
    private val clock: Clock = MonotonicClock,
    adAudioDetector: AdAudioDetector = NoOpAdAudioDetector,
    private val logSink: LogSink = NoOpLogSink,
    /** 播放性能采集器：宿主注入带 `SystemClock::elapsedRealtime` 的实例；默认空实现供纯 JVM 场景使用。 */
    private val perfRecorder: PlaybackPerfRecorder = PlaybackPerfRecorder(clockMs = { 0L }),
    /**
     * 测试接缝：仪器化回环测试对 VOD 单连接注入自签 TLS 配置；生产为 null，行为零变化。
     * 纯 JDK 类型（java.net.HttpURLConnection），不向调用方暴露 @UnstableApi。
     */
    private val vodConnectionConfigurator: ((java.net.HttpURLConnection) -> Unit)? = null,
    /** 测试接缝：仪器化回环测试放行本机回环地址的 URL 安全校验；生产为 null，仍走 VodUrlSafetyPolicy。 */
    private val vodUrlSafetyCheckOverride: ((String) -> Boolean)? = null,
    /** 可选自定义 LoadControl；直播路径保持 null（Media3 默认），VOD 播放页注入低首帧配置。 */
    private val loadControl: androidx.media3.exoplayer.LoadControl? = null,
    /** 测试接缝：Step 3b/单测注入自定义 VodMediaCache（目录、容量、故障 Cache）；生产为 null 走进程单例。 */
    private val vodMediaCache: VodMediaCache? = null,
) {

    companion object {
        /** 连接超时（毫秒）。 */
        const val CONNECT_TIMEOUT_MS = 10_000

        /** 读取超时（毫秒）。 */
        const val READ_TIMEOUT_MS = 10_000

        /** 切源后的等待时间（毫秒），给播放器一点缓冲再加载下一条源。 */
        const val SWITCH_SOURCE_DELAY_MS = 500L

        /**
         * 快速失败（401 / 403 / 429）后切备用源的等待时间（毫秒）。
         *
         * 这类错误重试也不会变好，因此不再走 1500ms / 3000ms 退避，直接换源。
         */
        const val FAST_FAIL_SWITCH_DELAY_MS = 0L

        /**
         * VOD 会话的快失败集合：在直播 `401 / 403 / 429` 基础上补 `404`（点播资源不存在）与 `410`（地址过期）。
         * 静态点播资源的 `404` 首次命中即上抛切线，不在 Media3 底层退避重试。
         * 注入给 [NoRetryOnClientErrorPolicy] 的会话级判定，直播集合保持不变，直播 `404` 仍走退避重试。
         */
        val VOD_FAST_FAIL_HTTP_STATUSES: Set<Int> =
            RetryPolicy.FAST_FAIL_HTTP_STATUSES + 404 + 410

        /**
         * Media3 中唯一代表"服务端返回了错误状态码"的错误码
         * （`PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS`）。
         *
         * 注意：不能把 `2000..2999` 整段当成 HTTP 状态码——该区间是 Media3 的 IO 错误段，
         * 其中 2001 是"网络连接失败"、2002 是"连接超时"，都不是 HTTP 响应码。
         * 阶段 5.5 真机实测发现过"网络故障被显示成 HTTP 2001"的错误提示，故收窄。
         */
        const val ERROR_CODE_IO_BAD_HTTP_STATUS = 2004

        /** 遍历 cause 链的最大深度，防止异常成环时死循环。 */
        const val MAX_CAUSE_DEPTH = 10

        /** 向动态源（如 MGTV）请求首选清晰度编号（3=720P），服务端未开放时自动回退至最高可用清晰度。 */
        private const val DEFAULT_PREFERRED_DEFINITION = "3"

        /** VOD 专用低首帧 LoadControl 参数（直播路径保持 Media3 默认值零改动）。 */
        const val VOD_MIN_BUFFER_MS = 50_000
        const val VOD_MAX_BUFFER_MS = 50_000
        const val VOD_BUFFER_FOR_PLAYBACK_MS = 1_000
        const val VOD_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 2_500

        /** 构造 VOD 专用低首帧 DefaultLoadControl。 */
        fun createVodLoadControl(): androidx.media3.exoplayer.DefaultLoadControl =
            androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    VOD_MIN_BUFFER_MS,
                    VOD_MAX_BUFFER_MS,
                    VOD_BUFFER_FOR_PLAYBACK_MS,
                    VOD_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
                )
                .build()

        private const val AD_VOLUME_FADE_MS = 200L
        private const val AD_VOLUME_FADE_STEPS = 10
        private const val AD_MUTE_TICK_INTERVAL_MS = 1_000L
        private const val VIDEO_ENHANCE_LOG_TAG = "VideoEnhance"

    }

    private val appContext: Context = context.applicationContext

    /** 独立的重试调度器（不复用主线程默认 Handler）。 */
    private val retryHandler = Handler(Looper.getMainLooper())
    private val playbackTaskToken = Any()

    private var player: ExoPlayer? = null
    private var videoEnhanceMode: VideoEnhanceMode = VideoEnhanceMode.OFF
    private val enhanceRuntimeTracker = VideoEnhanceRuntimeTracker()
    private var enhanceRuntimeToken: Long = 0L
    private var currentInputIsHdr: Boolean = false
    private var currentInputWidth: Int = 0
    private var currentInputHeight: Int = 0
    private var lastEnhanceLogSignature: String? = null

    /** 当前性能会话的世代号（切台时由 generationGate.next() 同步开启）。0 表示无会话。 */
    private var perfTraceId: Long = 0L

    /** VOD 起播诊断事件回调与当前请求世代（仅 VOD 会话使用，主线程派发）。 */
    var onVodStartupEvent: ((com.livetv.android.domain.vod.ui.VodStartupEvent) -> Unit)? = null

    /** 播放源解析完成、真正进入 [prepareVod] 时回调，携带 VOD 会话世代号；用于首帧看门狗起算。 */
    var onVodPrepareStarted: ((Long) -> Unit)? = null

    /** VOD 来源解析失败时回调，携带 VOD 会话世代号、失败结果与解析耗时；用于 C 阶段诊断。 */
    var onVodResolveFailed: ((Long, VodResolveResult.Failure, Long) -> Unit)? = null

    @Volatile
    private var vodStartupGeneration: Long = 0L
    @Volatile
    private var vodStartupAttemptId: Int = 0
    @Volatile
    private var vodFirstMediaDataEmitted: Boolean = false
    private val vodSpeedMeter = com.livetv.android.domain.vod.ui.VodTransferSpeedMeter()

    fun currentVodSpeedBytesPerSec(): Long = vodSpeedMeter.bytesPerSecond()

    fun setVodStartupGeneration(generation: Long, attemptId: Int = 0) {
        vodStartupGeneration = generation
        vodStartupAttemptId = attemptId
        vodFirstMediaDataEmitted = false
    }

    fun setVodStartupAttemptId(attemptId: Int) {
        vodStartupAttemptId = attemptId
    }

    /**
     * 播放性能分析回调集：首帧、二次缓冲、掉帧与解码器初始化由 Media3 原生事件源采集，
     * 全部绑定当前会话世代号，切台后的迟到回调因世代号失配自动被Recorder丢弃。
     */
    private val perfAnalyticsListener = object : AnalyticsListener {
        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            val width = format.width
            val height = format.height
            if (width > 0) currentInputWidth = width
            if (height > 0) currentInputHeight = height
            currentInputIsHdr = format.colorInfo?.let { ColorInfo.isTransferHdr(it) } == true
            if (videoEnhanceMode == VideoEnhanceMode.OFF) return
            if (width <= 0 || height <= 0) return
            val reason = when {
                currentInputIsHdr -> VideoEnhanceBypassReason.HDR_UNSUPPORTED
                VideoEnhancePolicy.shouldBypassForMode(videoEnhanceMode, width, height) ->
                    VideoEnhanceBypassReason.HIGH_RESOLUTION
                else -> return
            }
            // 高清源在 isNoOp 阶段就被 Media3 跳过，不会进入 shader configure；
            // 这里补报真实运行态，避免信息面板一直停在 INITIALIZING。
            enhanceRuntimeTracker.onBypassed(reason, width, height)
            videoInfo = getVideoInfoSnapshot()
            emitState()
        }

        override fun onRenderedFirstFrame(
            eventTime: AnalyticsListener.EventTime,
            output: Any,
            renderTimeMs: Long,
        ) {
            if (perfTraceId != 0L) {
                perfRecorder.markFirstFrame(perfTraceId)
            }
            if (activeSession?.isVod == true && vodStartupGeneration > 0L) {
                val gen = vodStartupGeneration
                postPlaybackTask {
                    onVodStartupEvent?.invoke(
                        com.livetv.android.domain.vod.ui.VodStartupEvent.FirstFrameRendered(
                            generation = gen,
                            attemptId = vodStartupAttemptId,
                        ),
                    )
                }
            }
        }

        override fun onLoadCompleted(
            eventTime: AnalyticsListener.EventTime,
            loadEventInfo: androidx.media3.exoplayer.source.LoadEventInfo,
            mediaLoadData: androidx.media3.exoplayer.source.MediaLoadData,
        ) {
            if (activeSession?.isVod != true || vodStartupGeneration <= 0L) return
            val gen = vodStartupGeneration
            when (mediaLoadData.dataType) {
                C.DATA_TYPE_MANIFEST -> {
                    postPlaybackTask {
                        onVodStartupEvent?.invoke(
                            com.livetv.android.domain.vod.ui.VodStartupEvent.HlsManifestLoaded(
                                generation = gen,
                                loadDurationMs = loadEventInfo.loadDurationMs.coerceAtLeast(0L),
                                attemptId = vodStartupAttemptId,
                            ),
                        )
                    }
                }
                C.DATA_TYPE_MEDIA -> {
                    if (!vodFirstMediaDataEmitted) {
                        vodFirstMediaDataEmitted = true
                        val trackKind = when (mediaLoadData.trackType) {
                            C.TRACK_TYPE_VIDEO -> com.livetv.android.domain.vod.ui.VodMediaTrackKind.VIDEO
                            C.TRACK_TYPE_AUDIO -> com.livetv.android.domain.vod.ui.VodMediaTrackKind.AUDIO
                            else -> com.livetv.android.domain.vod.ui.VodMediaTrackKind.UNKNOWN
                        }
                        postPlaybackTask {
                            onVodStartupEvent?.invoke(
                                com.livetv.android.domain.vod.ui.VodStartupEvent.MediaDataLoaded(
                                    generation = gen,
                                    trackKind = trackKind,
                                    bytesLoaded = loadEventInfo.bytesLoaded.coerceAtLeast(0L),
                                    loadDurationMs = loadEventInfo.loadDurationMs.coerceAtLeast(0L),
                                    attemptId = vodStartupAttemptId,
                                ),
                            )
                        }
                    }
                }
            }
        }

        override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
            if (perfTraceId == 0L) return
            // 状态变化只记符号事件供 Debug HUD 参考；二次缓冲计数统一由 onIsPlayingChanged
            // 状态机驱动，避免两个回调同时开缓冲窗口造成重复计数。
            val symbol = when (state) {
                Player.STATE_BUFFERING -> "buffering"
                Player.STATE_READY -> "ready"
                Player.STATE_ENDED -> "ended"
                Player.STATE_IDLE -> "idle"
                else -> return
            }
            perfRecorder.logEvent(perfTraceId, "player", symbol)
        }

        override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) {
            if (perfTraceId == 0L) return
            if (isPlaying) {
                perfRecorder.markPlaying(perfTraceId)
            } else {
                // playWhenReady=false 表示用户主动暂停，剔除出二次缓冲；
                // 网络抖动导致的停播 playWhenReady 仍为 true，计入二次缓冲。
                val userInitiated = player?.playWhenReady != true
                perfRecorder.markBufferingStart(perfTraceId, userInitiated = userInitiated)
            }
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long,
        ) {
            if (perfTraceId == 0L) return
            perfRecorder.addDroppedFrames(perfTraceId, droppedFrames)
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            if (perfTraceId != 0L) {
                // 解码器名称属自由文本，只记事件名，不写名称，避免携带设备/实现细节。
                perfRecorder.logEvent(perfTraceId, "decode", "initialized")
            }
            if (activeSession?.isVod == true && vodStartupGeneration > 0L) {
                val gen = vodStartupGeneration
                postPlaybackTask {
                    onVodStartupEvent?.invoke(
                        com.livetv.android.domain.vod.ui.VodStartupEvent.DecoderInitialized(
                            generation = gen,
                            decoderName = decoderName,
                            initializationDurationMs = initializationDurationMs.coerceAtLeast(0L),
                            attemptId = vodStartupAttemptId,
                        ),
                    )
                }
            }
        }
    }

    /** 最近一次采样的视频信息快照（由 Media3 回调触发更新，随状态一起推送）。 */
    private var videoInfo: VideoInfoSnapshot? = null

    /**
     * **单一观察口**：状态快照 + 一次性事件。
     *
     * 取代旧的 `onStateChanged` / `onChannelChanged` 构造参数与 5 个可变回调。
     * 允许为空：宿主在 `onCreate` 里创建完实例后立刻赋值，早于任何 `start()`。
     */
    var listener: PlayerManagerListener? = null

    /** 播放控制意图 → 既有能力的纯转发器（不含业务判断）。 */
    private val actionRouter = PlayerActionRouter(
        object : PlayerActionRouter.Controls {
            override fun togglePlayPause() {
                this@PlayerManager.togglePlayPause()
            }

            override fun selectChannel(channel: Channel) {
                switchChannel(channel)
            }

            override fun reload() {
                manualReset()
            }

            override fun setVideoEnhanceMode(mode: VideoEnhanceMode) {
                this@PlayerManager.setVideoEnhanceMode(mode)
            }

            override fun setAdAutoMuteEnabled(enabled: Boolean) {
                this@PlayerManager.setAdAutoMuteEnabled(enabled)
            }

            override fun notifyUserVolumeOverride() {
                this@PlayerManager.notifyUserVolumeOverride()
            }
        },
    )

    /** 当前播放的频道。 */
    var currentChannel: Channel? = null
        private set

    /** 当前重试状态（纯策略层数据）。 */
    var retryState: RetryPolicy.RetryState = RetryPolicy.RetryState()
        private set

    /** 当前播放状态。 */
    var playbackState: PlaybackState = PlaybackState.Idle
        private set

    /** 动态会话协调器：负责地址到期刷新与 HTTP 403 单次重解析。 */
    private val streamCoordinator = StreamRefreshCoordinator(streamResolver, clock)

    /** 点播轮播续播与连续短结束保护（纯 Kotlin；仅 autoAdvanceOnEnd 会话启用）。 */
    private val vodAutoAdvancePolicy = VodAutoAdvancePolicy(clock = clock)

    /** 点播宿主前后台播放门控：后台拦截迟到 prepare/playVod，回前台按保存位置恢复。 */
    private val vodBackgroundGate = VodBackgroundPlaybackGate()

    /**
     * 会话解析后台线程（单线程，保证解析与协调器状态串行访问）。
     *
     * 之所以必须有它：`StreamResolver.resolve()` 对动态源（MGTV）会发起真实 HTTP 请求，
     * 在主线程调用会直接抛 `NetworkOnMainThreadException`。
     */
    private val resolutionExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "livetv-session-resolve").apply { isDaemon = true }
        }

    /** VOD 解析专用受控有界线程池：快速切集/重播时不排在旧集阻塞请求之后，直播路径不共用。 */
    private val vodResolutionExecutor: ExecutorService =
        Executors.newFixedThreadPool(3) { runnable ->
            Thread(runnable, "livetv-vod-resolve").apply { isDaemon = true }
        }
    @Volatile
    private var activeVodResolveFuture: java.util.concurrent.Future<*>? = null
    private var activeVodResolveToken: com.livetv.android.domain.vod.VodPreparationToken? = null

    /** 会话代际号：切台时递增，用于丢弃过期的解析结果。 */
    private val generationGate = SessionGenerationGate()

    /** 当前生效的播放会话（静态频道为 null，动态频道为解析结果）。 */
    private var activeSession: PlaybackSession? = null

    // ---- VOD 方案 B 会话态（仅 playVod 入口写入，直播路径不读）----
    /** 当前 VOD 单集会话控制器；非 null 表示当前处于 VOD 会话。 */
    private var vodController: VodSessionController? = null
    /** 当前 VOD 单集引用与解析委托，供播放期 forceRefresh 重解析使用。 */
    private var vodRef: VodEpisodeRef? = null
    private var vodResolver: VodSourceResolver? = null

    /** 当前点播会话的一次性预读清单交接槽，由宿主在 playVod 前注入。 */
    private var vodOneShotHandoff: VodOneShotManifestHandoff? = null
    private var vodOneShotGeneration: Long = -1L
    private var vodOneShotSessionKey: String? = null
    private var vodOneShotPlaylistUrl: String? = null
    /**
     * 当前 VOD 线路是否真正进入过 READY（即取到首帧、可采样有效位置）。
     * 未 READY 时 `currentPosition` 恒为 0，此时采样会把已有续播点清零；
     * 因此只有 READY 后才允许 `notePosition`。切集/切线/停止时重置。
     */
    private var vodCurrentLineReady: Boolean = false

    /** 当前点播会话的缓存身份；直播链路恒为 null。 */
    private var vodCacheIdentity: VodCacheIdentity? = null
    private var vodTraceContext: com.livetv.android.domain.vod.VodTraceContext? = null
    /** 会话级单次媒体缓存降级标记；仅随 start / switchChannel / stop / playVod 复位，markPlaying 绝不复位。 */
    private val vodCacheFallback = VodCacheFallbackPolicy()
    /** 当前活跃缓存会话 ID，供清理时跳过活跃 key。 */
    private var vodCacheSessionId: String? = null

    private val adMuteStateMachine = AdMuteStateMachine()
    private val adAudioTapProcessor = AdAudioTapProcessor(adAudioDetector) { signal ->
        postPlaybackTask { handleAdAudioSignal(signal) }
    }
    private var volumeFadeRunnable: Runnable? = null
    private val adMuteTickRunnable = object : Runnable {
        override fun run() {
            val prev = adMuteStateMachine.state
            val next = adMuteStateMachine.onEvent(AdMuteStateMachine.Event.Tick(clock.nowMs()))
            applyAdMuteTransition(prev, next)
            if (next.status == AdMuteStateMachine.Status.MUTED_BY_AD ||
                next.status == AdMuteStateMachine.Status.USER_OVERRIDDEN_COOLDOWN
            ) {
                retryHandler.postDelayed(this, AD_MUTE_TICK_INTERVAL_MS)
            }
        }
    }

    /**
     * 解析后的播放会话快照。
     *
     * @param url 实际播放地址
     * @param headers 该会话专用的请求头
     * @param mimeType 显式 MIME（用于无 `.m3u8` 后缀的 HLS 识别）；`null` 表示交给 Media3 自动识别
     * @param allowedHeaderHosts 请求头允许出现的域名白名单（空集合表示不限制）
     * @param expiresAtMs 地址过期时间戳；`null` 表示静态地址
     * @param dynamic 是否为动态会话（动态会话不走主备源切换，只按会话重新解析）
     * @param autoAdvanceOnEnd 播完是否自动续播（4K 点播轮播为 true，其余为 false）
     * @param vodPageUrl 4K 点播当期官方页面 URL，供同实例后台恢复复用；其余为 null
     * @param isVod 是否为通用 VOD 会话；正常播完不重试、不切线、不复用 [autoAdvanceOnEnd]
     */
    private data class PlaybackSession(
        val url: String,
        val headers: Map<String, String>,
        val mimeType: String?,
        val allowedHeaderHosts: Set<String>,
        val expiresAtMs: Long?,
        val dynamic: Boolean,
        val requiresDecrypt: Boolean = false,
        val autoAdvanceOnEnd: Boolean = false,
        val vodPageUrl: String? = null,
        val isVod: Boolean = false,
        val oneShotGeneration: Long = -1L,
        val oneShotSessionKey: String? = null,
        val oneShotPlaylistUrl: String? = null,
        val vodCacheIdentity: VodCacheIdentity? = null,
    )

    /**
     * `ExoPlayer` 实例创建或释放时的回调，供 UI 绑定/解绑 `PlayerView.player`。
     *
     * 这是**唯一**允许携带 Media3 类型的回调（Surface 绑定必需）；
     * 其余状态与事件一律走 [listener]。
     */
    var onPlayerChanged: ((ExoPlayer?) -> Unit)? = null

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            emitVideoMetadata()
            when (playbackState) {
                Player.STATE_BUFFERING -> dispatch(PlaybackEvent.Buffering)
                Player.STATE_READY -> {
                    // 点播续播的有效播放时长以进入 READY 起算；直播会话 markReady 只记时点，不启用续播。
                    vodAutoAdvancePolicy.markReady()
                    // 只有真正进入 READY（取到首帧）后 currentPosition 才可信，才允许采样续播点。
                    if (activeSession?.isVod == true) vodCurrentLineReady = true
                    dispatch(PlaybackEvent.Ready)
                }
                Player.STATE_ENDED -> {
                    val session = activeSession
                    if (session != null && session.isVod) {
                        // 通用 VOD 单集正常播完：不重试、不切线、不复用直播 autoAdvance 轮播。
                        vodController?.onEnded()?.let { applyVodDecision(it) }
                        // 增量播完事件：仅 VOD 会话派发，宿主据此进入播完态操作区；
                        // 直播路径永不进入本分支，零回归。
                        dispatch(PlaybackEvent.Ended)
                    } else if (session != null && session.autoAdvanceOnEnd) {
                        when (vodAutoAdvancePolicy.evaluateEnd(autoAdvanceOnEnd = true)) {
                            AutoAdvanceDecision.ADVANCE -> advanceToNextVodEpisode()
                            AutoAdvanceDecision.PROTECT -> handlePlaybackError(
                                PlaybackException(
                                    "Vod auto advance protected after consecutive short ends",
                                    null,
                                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                                ),
                            )
                            AutoAdvanceDecision.NOT_APPLICABLE -> Unit
                        }
                    } else {
                        // 直播 / 静态源：保持原有「ended 当错误处理」。
                        handlePlaybackError(
                            PlaybackException(
                                "Live stream ended unexpectedly",
                                null,
                                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                            ),
                        )
                    }
                }
                else -> return
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                markPlaying()
            }
            emitVideoMetadata()
            dispatch(if (isPlaying) PlaybackEvent.Playing else PlaybackEvent.Paused)
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            emitVideoMetadata()
        }

        override fun onTracksChanged(tracks: Tracks) {
            emitVideoMetadata()
        }

        override fun onPlayerError(error: PlaybackException) {
            handlePlaybackError(error)
        }
    }

    // ---------------- 生命周期 ----------------

    /**
     * 创建播放器（若尚未创建）并准备播放指定频道。
     *
     * @param channel 要播放的频道；为 null 时仅创建播放器不加载媒体。
     */
    fun start(channel: Channel?, reusePageUrl: String? = null) {
        // start 是新的播放会话入口（即便只创建播放器不加载媒体），也必须清掉上一轮 VOD 会话态；
        // start(channel) 随后走 switchChannel 再清一次是幂等的。
        vodController = null
        vodRef = null
        vodResolver = null
        vodOneShotHandoff = null
        vodOneShotGeneration = -1L
        vodOneShotSessionKey = null
        vodOneShotPlaylistUrl = null
        vodCurrentLineReady = false
        resetVodCacheSession()
        if (player == null) {
            enhanceRuntimeTracker.onModeSelected(videoEnhanceMode)
            logCurrentEnhanceRuntime()
            val renderersFactory = object : DefaultRenderersFactory(appContext) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(adAudioTapProcessor))
                    .build()
            }
            val builder = ExoPlayer.Builder(appContext, renderersFactory)
            if (loadControl != null) {
                builder.setLoadControl(loadControl)
            }
            player = builder.build().apply {
                playWhenReady = true
                volume = AdMuteStateMachine.VOLUME_FULL
                addListener(playerListener)
                addAnalyticsListener(perfAnalyticsListener)
                if (VideoEnhancePolicy.shouldApplyOnPlayerStart(videoEnhanceMode)) {
                    enhanceRuntimeToken++
                    applyEffectsToPlayer(this, videoEnhanceMode, enhanceRuntimeToken)
                }
            }
        }
        onPlayerChanged?.invoke(player)
        emitEvent(PlayerEvent.PlayerChanged)
        if (channel != null) {
            // 切台链路自己会推一次状态（Loading），这里不再额外推 Idle：
            // 保留"start → 直接进入 Loading"的既有渲染时序（遮罩/尾帧交接依赖它）。
            switchChannel(channel, reusePageUrl = reusePageUrl)
        } else {
            emitState()
        }
    }

    /**
     * 当前活跃 4K 点播会话的官方页面 URL，供 `NativePlayerHostActivity.onStop` 保存。
     *
     * 非点播会话返回 null；`stop()` 后 activeSession 被清空，同样返回 null。
     */
    fun currentVodPageUrl(): String? = activeSession?.vodPageUrl

    /**
     * 释放播放器与待执行的重试任务。
     *
     * `onStop` 之后再次 `onStart` 会重新创建播放器实例（符合 Android 生命周期预期）。
     */
    fun stop() {
        cancelPendingPlaybackTasks()
        generationGate.next()
        resetAdMuteState(AdMuteStateMachine.Event.Stopped)
        onPlayerChanged?.invoke(null)
        emitEvent(PlayerEvent.PlayerChanged)
        player?.let {
            it.volume = AdMuteStateMachine.VOLUME_FULL
            it.removeListener(playerListener)
            it.removeAnalyticsListener(perfAnalyticsListener)
            it.release()
        }
        player = null
        enhanceRuntimeToken++
        enhanceRuntimeTracker.onOff()
        currentInputIsHdr = false
        currentInputWidth = 0
        currentInputHeight = 0
        logCurrentEnhanceRuntime()
        videoInfo = null
        currentChannel = null
        retryState = RetryPolicy.RetryState()
        activeSession = null
        vodController = null
        vodRef = null
        vodResolver = null
        vodOneShotHandoff = null
        vodOneShotGeneration = -1L
        vodOneShotSessionKey = null
        vodOneShotPlaylistUrl = null
        vodCurrentLineReady = false
        resetVodCacheSession()
        activeVodResolveToken?.cancel()
        activeVodResolveToken = null
        activeVodResolveFuture?.cancel(true)
        activeVodResolveFuture = null
        CctvNativeDecryptor.releaseNativeThreadContext()
        if (!resolutionExecutor.isShutdown) {
            resolutionExecutor.execute { streamCoordinator.resetSession() }
        }
        if (perfTraceId != 0L) {
            perfRecorder.abort(perfTraceId)
            perfTraceId = 0L
        }
        dispatch(PlaybackEvent.Released)
    }

    /** VOD 终态清理：清空在列的媒体项，避免.stop()后迟到的首帧或错误回调。 */
    fun clearVodMediaItems() {
        player?.clearMediaItems()
    }

    /**
     * 点播宿主退后台收口（仅非配置变更/非 PiP 调用）。
     *
     * 先采样可恢复位置并登记门控，再取消在途解析与退避任务、暂停并停止播放器。
     * 门控打开后，迟到的 `applyVodDecision`/`prepareVod()` 与新 `playVod()` 都不会在后台起播。
     */
    fun onVodHostStopped() {
        val exoPlayer = player
        val ready = vodCurrentLineReady
        val sampledPosition = exoPlayer?.currentPosition?.takeIf { it > 0L }
        val resumePosition = sampledPosition ?: vodController?.resumePositionMs
        val hasVodSession = activeSession?.isVod == true || vodController != null || vodRef != null
        val resolveInFlight = activeVodResolveFuture?.isDone == false
        val accepted = vodBackgroundGate.onHostStopped(
            positionMs = resumePosition,
            playWhenReady = exoPlayer?.playWhenReady == true,
            // 在途解析尚未形成可恢复线路：交给协调器回前台按 ref 幂等重启，
            // 不复用可能已失效的旧线路地址。
            hasVodSession = hasVodSession && !resolveInFlight,
        )
        if (!accepted) return
        if (vodController != null && (ready || sampledPosition != null)) {
            resumePosition?.let { vodController?.notePosition(it) }
        }
        cancelPendingPlaybackTasks()
        activeVodResolveToken?.cancel()
        activeVodResolveToken = null
        activeVodResolveFuture?.cancel(true)
        activeVodResolveFuture = null
        vodCurrentLineReady = false
        resetAdMuteState(AdMuteStateMachine.Event.Stopped)
        exoPlayer?.let {
            it.pause()
            it.stop()
        }
    }

    /**
     * 点播宿主回前台：解除门控并恢复既有会话；返回 true 表示已按保存位置重新 prepare。
     *
     * 若退后台期间留下了线路决策的待执行 prepare，优先执行它；否则按保存位置恢复当前会话。
     * 没有可恢复会话时返回 false，由协调器按元数据反查/直连解析路径重启。
     */
    fun onVodHostStarted(resumePreparedPlayback: Boolean = true): Boolean {
        val result = vodBackgroundGate.onHostStarted() ?: return false
        // 终态错误期间只解除门控，不自动恢复旧会话；避免错误页背后重新出声。
        if (!resumePreparedPlayback) return false
        // 播放器实例已不存在时交给协调器按 ref 重启，不能空转报“已恢复”。
        if (player == null) return false
        val deferred = result.deferredPrepare
        val plan = result.resumePlan
        if (deferred != null) {
            val position = plan?.positionMs?.takeIf { it > 0L } ?: deferred.startPositionMs ?: 0L
            prepareVod(deferred.url, position, deferred.isRetry)
            player?.playWhenReady = plan?.playWhenReady ?: true
            return true
        }
        if (plan != null) {
            val url = activeSession?.takeIf { it.isVod }?.url
            if (url.isNullOrBlank()) return false
            prepareVod(url, plan.positionMs, isRetry = false)
            player?.playWhenReady = plan.playWhenReady
            return true
        }
        return false
    }

    /** 销毁后台解析线程池，应在 `Activity.onDestroy()` 调用。 */
    fun release() {
        stop()
        vodBackgroundGate.reset()
        resolutionExecutor.shutdownNow()
        vodResolutionExecutor.shutdownNow()
        adAudioTapProcessor.release()
    }

    // ---------------- 广告语音自动静音 ----------------

    fun setAdAutoMuteEnabled(enabled: Boolean) {
        adAudioTapProcessor.setEnabled(enabled)
        val prev = adMuteStateMachine.state
        val next = adMuteStateMachine.onEvent(AdMuteStateMachine.Event.SetEnabled(enabled))
        applyAdMuteTransition(prev, next)
    }

    fun notifyUserVolumeOverride() {
        val prev = adMuteStateMachine.state
        val next = adMuteStateMachine.onEvent(AdMuteStateMachine.Event.UserVolumeOverride(clock.nowMs()))
        if (prev.status != next.status || prev.targetVolume != next.targetVolume) {
            perfRecorder.addSelfHeal(perfTraceId, SelfHealEvent.AD_MUTE_OVERRIDE)
        }
        logSink.i(LogTag.AD_KWS) {
            "UserVolumeOverride state=${prev.status}->${next.status} vol=${prev.targetVolume}->${next.targetVolume}"
        }
        applyAdMuteTransition(prev, next)
    }

    fun isMutedByAd(): Boolean =
        adMuteStateMachine.state.status == AdMuteStateMachine.Status.MUTED_BY_AD

    private fun handleAdAudioSignal(signal: AdAudioSignal) {
        val prev = adMuteStateMachine.state
        val next = adMuteStateMachine.onEvent(
            AdMuteStateMachine.Event.SignalReceived(
                signal = signal,
                strongKeyword = signal.score >= AdMuteStateMachine.DEFAULT_STRONG_SCORE_THRESHOLD,
            ),
        )
        if (prev.status != AdMuteStateMachine.Status.MUTED_BY_AD &&
            next.status == AdMuteStateMachine.Status.MUTED_BY_AD
        ) {
            perfRecorder.addSelfHeal(perfTraceId, SelfHealEvent.AD_MUTE)
        }
        applyAdMuteTransition(prev, next)
    }

    private fun resetAdMuteState(event: AdMuteStateMachine.Event) {
        retryHandler.removeCallbacks(adMuteTickRunnable)
        volumeFadeRunnable?.let { retryHandler.removeCallbacks(it) }
        volumeFadeRunnable = null
        adAudioTapProcessor.resetForPlayback()
        val prev = adMuteStateMachine.state
        val next = adMuteStateMachine.onEvent(event)
        player?.volume = next.targetVolume
        if (prev != next) {
            logSink.i(LogTag.AD_KWS) {
                "adMute state=${prev.status}->${next.status} vol=${prev.targetVolume}->${next.targetVolume}"
            }
            emitState()
        }
    }

    /** 投递可被 [cancelPendingPlaybackTasks] 统一取消的播放/重试任务，不触碰广告静音 tick。 */
    private fun postPlaybackTask(delayMs: Long = 0L, task: Runnable) {
        retryHandler.postAtTime(
            task,
            playbackTaskToken,
            android.os.SystemClock.uptimeMillis() + delayMs.coerceAtLeast(0L),
        )
    }

    private fun cancelPendingPlaybackTasks() {
        retryHandler.removeCallbacksAndMessages(playbackTaskToken)
    }

    /** 重连/重建线路时按当前静音状态同步音量，并确保静音自动恢复 tick 仍然存活。 */
    private fun resyncAdMuteState() {
        val state = adMuteStateMachine.state
        player?.volume = state.targetVolume
        retryHandler.removeCallbacks(adMuteTickRunnable)
        if (state.status == AdMuteStateMachine.Status.MUTED_BY_AD ||
            state.status == AdMuteStateMachine.Status.USER_OVERRIDDEN_COOLDOWN
        ) {
            retryHandler.postDelayed(adMuteTickRunnable, AD_MUTE_TICK_INTERVAL_MS)
        }
    }

    private fun applyAdMuteTransition(
        prev: AdMuteStateMachine.State,
        next: AdMuteStateMachine.State,
    ) {
        if (prev.targetVolume != next.targetVolume) {
            fadePlayerVolumeTo(next.targetVolume)
        }
        retryHandler.removeCallbacks(adMuteTickRunnable)
        if (next.status == AdMuteStateMachine.Status.MUTED_BY_AD ||
            next.status == AdMuteStateMachine.Status.USER_OVERRIDDEN_COOLDOWN
        ) {
            retryHandler.postDelayed(adMuteTickRunnable, AD_MUTE_TICK_INTERVAL_MS)
        }
        if (prev != next) {
            logSink.i(LogTag.AD_KWS) {
                "adMute state=${prev.status}->${next.status} vol=${prev.targetVolume}->${next.targetVolume}"
            }
            emitState()
        }
    }

    private fun fadePlayerVolumeTo(target: Float) {
        volumeFadeRunnable?.let { retryHandler.removeCallbacks(it) }
        val activePlayer = player ?: return
        val start = activePlayer.volume
        if (kotlin.math.abs(start - target) < 0.01f) {
            activePlayer.volume = target
            return
        }
        val stepIntervalMs = AD_VOLUME_FADE_MS / AD_VOLUME_FADE_STEPS
        var step = 0
        val runnable = object : Runnable {
            override fun run() {
                val p = player ?: return
                step++
                val progress = (step.toFloat() / AD_VOLUME_FADE_STEPS).coerceIn(0f, 1f)
                p.volume = start + (target - start) * progress
                if (step < AD_VOLUME_FADE_STEPS) {
                    retryHandler.postDelayed(this, stepIntervalMs)
                } else {
                    volumeFadeRunnable = null
                }
            }
        }
        volumeFadeRunnable = runnable
        retryHandler.post(runnable)
    }

    // ---------------- 频道 / 源操作 ----------------

    fun getVideoInfoSnapshot(): VideoInfoSnapshot? {
        val activePlayer = player ?: return null
        val format = activePlayer.videoFormat
        val audioFormat = activePlayer.audioFormat
        val size = activePlayer.videoSize
        val inputW = format?.width?.takeIf { it > 0 } ?: size.width
        val inputH = format?.height?.takeIf { it > 0 } ?: size.height
        val counters = activePlayer.videoDecoderCounters
        val activeUrl = activeSession?.url ?: currentChannel?.streamUrl
        val host = activeUrl?.let { runCatching { Uri.parse(it).host }.getOrNull() }
        val isHls = activeUrl != null &&
            (activeSession?.mimeType == StreamTypeDetector.MIME_HLS || StreamTypeDetector.isLikelyHlsUrl(activeUrl))
        val enhanceRuntime = effectiveEnhanceRuntime(inputW, inputH)
        logEnhanceRuntime(enhanceRuntime)
        return VideoInfoSnapshot(
            inputWidth = inputW,
            inputHeight = inputH,
            outputWidth = size.width,
            outputHeight = size.height,
            formatFps = format?.frameRate ?: -1f,
            codecMime = format?.sampleMimeType,
            videoCodecs = format?.codecs,
            bitrateBps = format?.bitrate ?: -1,
            audioMime = audioFormat?.sampleMimeType,
            audioCodecs = audioFormat?.codecs,
            audioBitrateBps = audioFormat?.bitrate ?: -1,
            renderedFrames = counters?.renderedOutputBufferCount ?: 0,
            droppedFrames = counters?.droppedBufferCount ?: 0,
            bufferedMs = activePlayer.totalBufferedDuration.coerceAtLeast(0L),
            streamHost = host,
            streamType = if (isHls) "HLS" else "Progressive",
            enhanceMode = videoEnhanceMode,
            enhanceRuntime = enhanceRuntime,
        )
    }

    fun setVideoEnhanceMode(mode: VideoEnhanceMode) {
        videoEnhanceMode = mode
        perfRecorder.logEvent(perfTraceId, "enhance", mode.name)
        val activePlayer = player
        if (mode == VideoEnhanceMode.OFF) {
            enhanceRuntimeToken++
            enhanceRuntimeTracker.onOff()
            if (activePlayer != null) {
                applyEffectsToPlayer(activePlayer, VideoEnhanceMode.OFF, enhanceRuntimeToken)
            }
            videoInfo = getVideoInfoSnapshot()
            logCurrentEnhanceRuntime()
            emitState()
            return
        }
        if (activePlayer == null) {
            enhanceRuntimeTracker.onModeSelected(mode)
            videoInfo = getVideoInfoSnapshot()
            logCurrentEnhanceRuntime()
            emitState()
            return
        }
        enhanceRuntimeTracker.onModeSelected(mode)
        enhanceRuntimeToken++
        val token = enhanceRuntimeToken
        applyEffectsToPlayer(activePlayer, mode, token)
        videoInfo = getVideoInfoSnapshot()
        logCurrentEnhanceRuntime()
        emitState()
    }

    private fun applyEffectsToPlayer(targetPlayer: ExoPlayer, mode: VideoEnhanceMode, token: Long) {
        if (mode == VideoEnhanceMode.OFF) {
            targetPlayer.setVideoEffects(emptyList())
        } else {
            val onRuntimeState: (VideoEnhanceRuntimeState) -> Unit = { state ->
                postPlaybackTask {
                    if (token != enhanceRuntimeToken) return@postPlaybackTask
                    enhanceRuntimeTracker.onEffectState(state)
                    videoInfo = getVideoInfoSnapshot()
                    emitState()
                }
            }
            val effect: GlEffect = if (mode == VideoEnhanceMode.FILM) {
                val (displayLongEdge, displayShortEdge) = displayEdgeCaps()
                CasGlEffect(
                    mode = mode,
                    displayLongEdgePx = displayLongEdge,
                    displayShortEdgePx = displayShortEdge,
                    onRuntimeState = onRuntimeState,
                )
            } else {
                val (displayLongEdge, displayShortEdge) = displayEdgeCaps()
                Anime4kCnnGlEffect(
                    mode = mode,
                    displayLongEdgePx = displayLongEdge,
                    displayShortEdgePx = displayShortEdge,
                    onRuntimeState = onRuntimeState,
                )
            }
            targetPlayer.setVideoEffects(listOf(effect))
        }
    }

    /**
     * 运行态只反映真实管线状态：未挂载或已关闭时为 OFF；源达到直通阈值且 effect 被
     * [Anime4kCnnGlEffect.isNoOp] 跳过时，补充 HIGH_RESOLUTION 原因。
     */
    private fun effectiveEnhanceRuntime(inputWidth: Int, inputHeight: Int): VideoEnhanceRuntimeState {
        if (videoEnhanceMode == VideoEnhanceMode.OFF) return VideoEnhanceRuntimeState.OFF
        return enhanceRuntimeTracker.state.resolveInitializingBypass(
            inputWidth = inputWidth,
            inputHeight = inputHeight,
            inputIsHdr = currentInputIsHdr,
            mode = videoEnhanceMode,
        )
    }

    private fun logCurrentEnhanceRuntime() {
        logEnhanceRuntime(effectiveEnhanceRuntime(currentInputWidth, currentInputHeight))
    }

    private fun logEnhanceRuntime(runtime: VideoEnhanceRuntimeState) {
        val signature = buildString {
            append(videoEnhanceMode.name).append('|')
            append(runtime.status.name).append('|')
            append(runtime.reason?.name).append('|')
            append(runtime.inputWidth).append('x').append(runtime.inputHeight).append('|')
            append(runtime.outputWidth).append('x').append(runtime.outputHeight).append('|')
            append(runtime.scale)
        }
        if (signature == lastEnhanceLogSignature) return
        lastEnhanceLogSignature = signature
        val message = "mode=${videoEnhanceMode.name} state=${runtime.status.name} " +
            "reason=${runtime.reason?.name ?: "NONE"} " +
            "input=${runtime.inputWidth}x${runtime.inputHeight} " +
            "output=${runtime.outputWidth}x${runtime.outputHeight} " +
            "scale=${runtime.scale}x"
        when (runtime.status) {
            VideoEnhanceRuntimeStatus.BYPASSED,
            VideoEnhanceRuntimeStatus.FAILED_FALLBACK,
            -> Log.w(VIDEO_ENHANCE_LOG_TAG, message)
            else -> Log.i(VIDEO_ENHANCE_LOG_TAG, message)
        }
    }

    private fun displayEdgeCaps(): Pair<Int?, Int?> {
        val metrics = appContext.resources.displayMetrics
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        if (width <= 0 || height <= 0) return null to null
        return maxOf(width, height) to minOf(width, height)
    }

    /**
     * 切换到指定频道：**丢弃旧频道的重试状态**，从主源重新开始。
     *
     * 会话解析（可能包含网络请求）在后台线程完成，回到主线程前用代际号校验，
     * 保证快速连点时旧频道的解析结果不会覆盖新频道。
     */
    fun switchChannel(channel: Channel, reusePageUrl: String? = null) {
        cancelPendingPlaybackTasks()
        resetAdMuteState(AdMuteStateMachine.Event.ChannelSwitched)
        // 切台 / 新会话清零点播短结束计数，避免跨台串计数。
        vodAutoAdvancePolicy.reset()
        currentChannel = channel
        activeSession = null
        currentInputIsHdr = false
        currentInputWidth = 0
        currentInputHeight = 0
        if (videoEnhanceMode != VideoEnhanceMode.OFF) {
            enhanceRuntimeTracker.onInitialize()
            logCurrentEnhanceRuntime()
        }
        // 切入直播频道即退出 VOD 会话，避免旧 VOD 控制器被错误处理分支读到。
        vodController = null
        vodRef = null
        vodResolver = null
        vodOneShotHandoff = null
        vodOneShotGeneration = -1L
        vodOneShotSessionKey = null
        vodOneShotPlaylistUrl = null
        vodCurrentLineReady = false
        resetVodCacheSession()
        val generation = generationGate.next()
        // 开启性能会话：世代号与解析代际号同源，切台后的迟到回调按世代号被 Recorder 丢弃。
        // startSession 会自动把上一会话记为 aborted。
        perfTraceId = perfRecorder.startSession(generation.toLong(), PerfEngine.NATIVE, channel.id)
        perfRecorder.markResolveStart(perfTraceId)
        // 切台即刻停止旧频道并切入 Loading，避免后台解析动态源（1~3 秒）期间
        // 画面仍停留在旧频道或旧错误提示上导致“切台无响应”的错觉。
        player?.let {
            it.volume = AdMuteStateMachine.VOLUME_FULL
            it.stop()
            it.clearMediaItems()
        }
        dispatch(PlaybackEvent.SwitchChannel)
        emitEvent(PlayerEvent.ChannelSwitched(channel))
        resolutionExecutor.execute {
            streamCoordinator.resetSession()
            val resolution = resolveSession(channel, reusePageUrl = reusePageUrl)
            postPlaybackTask {
                if (!generationGate.isCurrent(generation) || currentChannel !== channel) return@postPlaybackTask
                applySessionResolution(channel, resolution, PlaybackEvent.SwitchChannel)
            }
        }
    }

    /**
     * 手动重置（用户按 OK）：回到主源，计数归零，重新开始。
     */
    fun manualReset() {
        val channel = currentChannel ?: return
        cancelPendingPlaybackTasks()
        resetAdMuteState(AdMuteStateMachine.Event.ChannelSwitched)
        retryState = RetryPolicy.onManualReset(retryState)
        val generation = generationGate.next()
        val previousSession = activeSession
        dispatch(PlaybackEvent.ManualReset)
        resolutionExecutor.execute {
            val session = if (previousSession?.dynamic == true) {
                // 动态地址可能已过期：重新解析一次再重连
                streamCoordinator.resetSession()
                resolveSession(channel)
            } else {
                SessionResolution.Ready(previousSession)
            }
            postPlaybackTask {
                if (!generationGate.isCurrent(generation) || currentChannel !== channel) return@postPlaybackTask
                applySessionResolution(channel, session, PlaybackEvent.Retry)
            }
        }
    }

    /**
     * 点播轮播播完自动续播下一期：`STATE_ENDED` 且会话 `autoAdvanceOnEnd = true` 时调用。
     *
     * 重新解析时**不传** `reusePageUrl`，解析器推进进程级洗牌袋取下一期；
     * 清缓存确保不命中同一期。世代号递增，切台后的迟到结果被丢弃。
     */
    private fun advanceToNextVodEpisode() {
        val channel = currentChannel ?: return
        val generation = generationGate.next()
        dispatch(PlaybackEvent.Retry)
        resolutionExecutor.execute {
            streamCoordinator.resetSession()
            val resolution = resolveSession(channel, reusePageUrl = null)
            postPlaybackTask {
                if (!generationGate.isCurrent(generation) || currentChannel !== channel) return@postPlaybackTask
                applySessionResolution(channel, resolution, PlaybackEvent.Retry)
            }
        }
    }

    // ---------------- 通用 VOD（方案 B）会话入口 ----------------

    /**
     * 播放一集 VOD（方案 B 通用入口，与直播 [switchChannel] 完全隔离）。
     *
     * - 解析走注入的 [VodSourceResolver]（内部可带缓存），首播 `forceRefresh=false`；
     * - 线路游标、失败去重、切线与重解析裁决全部交给 [VodSessionController]，本类只执行决策；
     * - 两级世代：会话世代由 [generationGate] 管理（切集/stop 销毁旧控制器），
     *   加载世代由控制器管理（同集切线/重解析校验异步回包）。
     *
     * @param ref 单集稳定引用
     * @param resolver 解析委托（用合成 Fake 适配器即可在 JVM/真机验证，无需真实站点）
     * @param startPositionMs 起播位置；null 表示从头播放
     */
    fun playVod(
        ref: VodEpisodeRef,
        resolver: VodSourceResolver,
        startPositionMs: Long? = null,
        vodCacheIdentity: VodCacheIdentity? = null,
        traceContext: com.livetv.android.domain.vod.VodTraceContext? = null,
    ) {
        // 宿主已退后台：不启动新解析；回前台由协调器按 ref/会话幂等重启。
        if (!vodBackgroundGate.isForeground()) return
        cancelPendingPlaybackTasks()
        // 同一会话世代内可能再次起播（换线/同源重取/故障转移/5xx 重试），
        // 首帧上报必须按“单次播放尝试”重置，否则第二次出画不会触发淡出。
        vodFirstMediaDataEmitted = false
        resetAdMuteState(AdMuteStateMachine.Event.ChannelSwitched)
        vodAutoAdvancePolicy.reset()
        // VOD 不占用直播频道槽位：currentChannel 置空，直播重试分支不会误触发。
        currentChannel = null
        activeSession = null
        vodController = null
        vodCurrentLineReady = false
        currentInputIsHdr = false
        currentInputWidth = 0
        currentInputHeight = 0
        if (player == null) {
            // 故障转移/重连会先 stop 清空播放器；VOD 入口必须自行重建，不能依赖直播入口。
            start(null)
        }
        resetVodCacheSession()
        this.vodCacheIdentity = vodCacheIdentity
        this.vodTraceContext = traceContext
        vodCacheSessionId = if (vodCacheIdentity != null) cacheManager().registerActiveSession() else null
        vodRef = ref
        vodResolver = resolver
        val generation = generationGate.next()
        perfTraceId = perfRecorder.startSession(generation.toLong(), PerfEngine.NATIVE, ref.episodeId)
        perfRecorder.markResolveStart(perfTraceId)
        player?.let {
            it.volume = AdMuteStateMachine.VOLUME_FULL
            it.stop()
            it.clearMediaItems()
        }
        dispatch(PlaybackEvent.SwitchChannel)
        activeVodResolveToken?.cancel()
        val resolveToken = com.livetv.android.domain.vod.VodPreparationToken()
        activeVodResolveToken = resolveToken
        activeVodResolveFuture?.cancel(true)
        activeVodResolveFuture = vodResolutionExecutor.submit {
            // 解析委托来自外部注入，任何未捕获异常都必须转成 Failure，
            // 否则播放线程异常终止会让播放器永久停在 Loading。
            val resolveStartMs = clock.nowMs()
            val (result, sessionCacheHit) = com.livetv.android.domain.vod.VodControlCancellation.withScope(
                com.livetv.android.domain.vod.VodControlCancellation.Scope(
                    token = resolveToken,
                    trace = traceContext,
                ),
            ) {
                try {
                    resolver.resolveWithMeta(ref, forceRefresh = false)
                } catch (e: InterruptedException) {
                    return@submit
                } catch (e: java.util.concurrent.CancellationException) {
                    return@submit
                } catch (e: Throwable) {
                    if (!generationGate.isCurrent(generation)) return@submit
                    VodResolveResult.Failure(
                        com.livetv.android.domain.stream.StreamResolveError.NETWORK_ERROR,
                        e.message.orEmpty(),
                    ) to false
                }
            }
            val resolveElapsedMs = (clock.nowMs() - resolveStartMs).coerceAtLeast(0L)
            val startupGen = vodStartupGeneration
            postPlaybackTask {
                if (!vodBackgroundGate.isForeground()) return@postPlaybackTask
                if (!generationGate.isCurrent(generation) || vodResolver !== resolver) return@postPlaybackTask
                when (result) {
                    is VodResolveResult.Failure -> {
                        if (startupGen > 0L) {
                            onVodResolveFailed?.invoke(startupGen, result, resolveElapsedMs)
                        }
                        dispatch(PlaybackEvent.Fatal(mapResolveError(
                            com.livetv.android.domain.stream.StreamResolveResult.Failure(result.error, result.message)
                        )))
                    }

                    is VodResolveResult.Success -> {
                        if (startupGen > 0L) {
                            onVodStartupEvent?.invoke(
                                com.livetv.android.domain.vod.ui.VodStartupEvent.MediaResolveCompleted(
                                    generation = startupGen,
                                    elapsedMs = resolveElapsedMs,
                                    sessionCacheHit = sessionCacheHit,
                                    attemptId = vodStartupAttemptId,
                                ),
                            )
                        }
                        val controller = VodSessionController(
                            result.session.candidates,
                            sessionGeneration = generation.toLong(),
                        )
                        vodController = controller
                        applyVodDecision(controller.initial(startPositionMs))
                    }
                }
            }
        }
    }

    /**
     * 当前 VOD 会话的有序可用线路只读快照（供 L3 线路抽屉展示）。
     * 非 VOD 会话或线路已全部失败时返回空列表。
     */
    /**
     * 注入当前点播会话的一次性清单交接参数。宿主必须在 [playVod] 前调用；
     * 未注入或世代/sessionKey 非法时 DataSource 一律走正常网络路径。
     */
    fun configureVodOneShot(
        handoff: VodOneShotManifestHandoff?,
        generation: Long,
        sessionKey: String?,
        expectedPlaylistUrl: String? = null,
    ) {
        vodOneShotHandoff = handoff
        vodOneShotGeneration = generation
        vodOneShotSessionKey = sessionKey
        vodOneShotPlaylistUrl = expectedPlaylistUrl
    }

    fun currentVodLines(): List<VodLineCandidate> = vodController?.candidatesSnapshot() ?: emptyList()

    /** 当前在播线路在可用快照中的索引；非 VOD 会话或未起播返回 -1。 */
    fun currentVodLineIndex(): Int = vodController?.currentIndex() ?: -1

    /**
     * 手动切到指定地址的 VOD 线路（同集、单次切线，不重建会话世代）。
     * **必须在主线程调用**。目标不可用或会话已切换时静默忽略，避免产生可点的死按钮。
     * 直播分支、重试策略与既有回调零改动。
     */
    fun switchVodLine(url: String) {
        val controller = vodController ?: return
        if (!generationGate.isCurrent(controller.sessionGeneration.toInt())) return
        // 手动切线复用同一会话世代，也必须让这一次的新线路重新上报首帧。
        vodFirstMediaDataEmitted = false
        // 只在线路真正 READY 时采样位置；连接阶段 currentPosition 恒为 0 会覆盖续播点。
        if (vodCurrentLineReady) {
            player?.currentPosition?.let { controller.notePosition(it) }
        }
        applyVodDecision(controller.switchTo(url) ?: return)
    }

    /** 执行一条 VOD 会话决策（**必须在主线程**）。 */
    private fun applyVodDecision(decision: VodSessionController.Decision) {
        val controller = vodController ?: return
        if (!generationGate.isCurrent(controller.sessionGeneration.toInt())) return
        when (decision) {
            is VodSessionController.Decision.PlayLine -> {
                if (!controller.isLoadCurrent(decision.loadGeneration)) return
                val candidate = decision.candidate
                val url = VodLineSelectionPolicy.addressOf(candidate)
                if (url == null) {
                    dispatch(PlaybackEvent.Fatal(PlaybackError.SourceParsing))
                    return
                }
                activeSession = PlaybackSession(
                    url = url,
                    headers = candidate.headers,
                    mimeType = candidate.mimeType,
                    allowedHeaderHosts = candidate.allowedHeaderHosts,
                    expiresAtMs = null,
                    dynamic = false, // VOD 错误走独立分支，不进直播 streamCoordinator
                    isVod = true,
                    oneShotGeneration = vodOneShotGeneration,
                    oneShotSessionKey = vodOneShotSessionKey,
                    oneShotPlaylistUrl = vodOneShotPlaylistUrl,
                    vodCacheIdentity = this.vodCacheIdentity,
                )
                retryState = RetryPolicy.onChannelSwitched(1)
                logSink.i(LogTag.PLAYER) {
                    "VOD 线路就绪：url=${LogSanitizer.sanitizeMediaUrl(url)} " +
                        "loadGen=${decision.loadGeneration} ${LogSanitizer.sanitizeHeaders(candidate.headers)}"
                }
                perfRecorder.markStreamReady(perfTraceId, url, candidate.headers)
                prepareVod(url, decision.startPositionMs)
            }

            is VodSessionController.Decision.ReResolve -> {
                if (!controller.isLoadCurrent(decision.loadGeneration)) return
                val ref = vodRef ?: return
                val resolver = vodResolver ?: return
                val generation = controller.sessionGeneration.toInt()
                // P0-2：捕获发起重解析时的加载世代，回包到达时再校验，避免退避/重解析期间
                // 已切线或已再次重解析，迟到回包沿用已过期的 controller 覆写新线路。
                val expectedLoadGen = decision.loadGeneration
                dispatch(PlaybackEvent.Retry)
                activeVodResolveToken?.cancel()
                val resolveToken = com.livetv.android.domain.vod.VodPreparationToken()
                activeVodResolveToken = resolveToken
                activeVodResolveFuture?.cancel(true)
                val traceContext = vodTraceContext
                activeVodResolveFuture = vodResolutionExecutor.submit {
                    val result = com.livetv.android.domain.vod.VodControlCancellation.withScope(
                        com.livetv.android.domain.vod.VodControlCancellation.Scope(
                            token = resolveToken,
                            trace = traceContext,
                        ),
                    ) {
                        try {
                            resolver.resolve(ref, forceRefresh = true)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return@submit
                        } catch (_: java.util.concurrent.CancellationException) {
                            return@submit
                        } catch (e: Throwable) {
                            if (!generationGate.isCurrent(generation)) return@submit
                            VodResolveResult.Failure(
                                com.livetv.android.domain.stream.StreamResolveError.NETWORK_ERROR,
                                e.message.orEmpty(),
                            )
                        }
                    }
                    postPlaybackTask {
                        if (!vodBackgroundGate.isForeground()) return@postPlaybackTask
                        if (!generationGate.isCurrent(generation) || vodController !== controller ||
                            !controller.isLoadCurrent(expectedLoadGen)
                        ) return@postPlaybackTask
                        applyVodDecision(controller.onReResolveResult(result))
                    }
                }
            }

            is VodSessionController.Decision.Fatal ->
                dispatch(PlaybackEvent.Fatal(mapResolveError(
                    com.livetv.android.domain.stream.StreamResolveResult.Failure(decision.error)
                )))

            VodSessionController.Decision.Ended -> Unit // 正常播完：不重试、不切线、不自动连播
        }
    }

    /**
     * 用一条 VOD 线路准备播放，并在续播位置已知时从第 [startPositionMs] 毫秒起播。
     *
     * 桥接层先把 Media3 的 `C.TIME_UNSET`（Long.MIN_VALUE + 1）与
     * `C.TIME_END_OF_SOURCE`（Long.MIN_VALUE）归一为 null，再交给控制器夹紧；
     * 时长未知（null）时不夹紧、不做减法。
     */
    private fun prepareVod(url: String, startPositionMs: Long?, isRetry: Boolean = false) {
        // 后台门控：只登记决策，不建 MediaSource、不 prepare、不置 playWhenReady。
        if (!vodBackgroundGate.isForeground()) {
            vodBackgroundGate.deferPrepare(url, startPositionMs, isRetry)
            return
        }
        val exoPlayer = player ?: return
        exoPlayer.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
        vodSpeedMeter.reset()
        resyncAdMuteState()
        // 每次准备新线路都会重新进入连接阶段，先清掉上一条线路的 READY 标记，
        // 避免连接期失败时用旧标记采样出 0 覆盖续播点。
        vodCurrentLineReady = false
        currentInputIsHdr = false
        currentInputWidth = 0
        currentInputHeight = 0
        val mediaSource = buildMediaSource(url, null)
        val durationMs: Long? = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0L }
        val position = VodSessionController.clampResumePosition(startPositionMs ?: 0L, durationMs)
        if (startPositionMs == null) {
            exoPlayer.setMediaSource(mediaSource)
        } else {
            exoPlayer.setMediaSource(mediaSource, position)
        }
        exoPlayer.playWhenReady = true
        if (vodStartupGeneration > 0L) {
            onVodPrepareStarted?.invoke(vodStartupGeneration)
            onVodStartupEvent?.invoke(
                com.livetv.android.domain.vod.ui.VodStartupEvent.MediaPrepareStarted(
                    generation = vodStartupGeneration,
                    attemptId = vodStartupAttemptId,
                ),
            )
        }
        exoPlayer.prepare()
        // 首次起播不误发 Retry：切集已经发过 SwitchChannel，重复 Retry 会污染事件序列。
        if (isRetry) dispatch(PlaybackEvent.Retry)
    }

    /** VOD 播放错误处理：采样续播点后交给控制器裁决，本类只执行。 */
    private fun handleVodPlaybackError(
        mapped: PlaybackError,
        generation: Int,
        error: PlaybackException,
    ) {
        val controller = vodController ?: return
        if (!generationGate.isCurrent(generation)) return
        // 只有当前线路进入过 READY 才采样位置：连接阶段 currentPosition 恒为 0，
        // 若此时 notePosition(0) 会把切集/上次失败保存的续播点清零。
        // 额外允许 currentPosition > 0 作为兜底（某些引擎在 BUFFERING 前已推进位置）。
        val ready = vodCurrentLineReady
        player?.currentPosition?.let { pos ->
            if (ready || pos > 0L) controller.notePosition(pos)
        }
        val failedUrl = activeSession?.url.orEmpty()
        // 媒体缓存异常只降级一次：重建纯在线 MediaSource 并保留已采样续播点；
        // 降级后再次报错走正常错误路径，不循环重试。
        if (vodCacheIdentity != null &&
            vodCacheFallback.onCacheException(VodCacheExceptionMatcher.containsCacheException(error))
        ) {
            vodTraceContext?.let { ctx ->
                val sid = ctx.sessionId
                val gen = ctx.generation
                if (sid != null && gen != null) {
                    com.livetv.android.domain.vod.VodTraceRecorder.recordCacheFallbackUsed(sid, gen)
                }
            }
            val resumeMs = player?.currentPosition?.takeIf { it > 0L } ?: controller.resumePositionMs
            prepareVod(failedUrl, resumeMs, isRetry = true)
            return
        }
        // 降级后的缓存故障不会自愈，直接按终态上抛，避免被归类为网络错误后退避重试循环。
        if (vodCacheFallback.isFallbackUsed &&
            VodCacheExceptionMatcher.containsCacheException(error)
        ) {
            dispatch(PlaybackEvent.Fatal(mapped))
            return
        }
        when (mapped) {
            is PlaybackError.HttpStatus -> when (mapped.code) {
                // 401/403/410 的同源单次重解析、切线与终态统一由 VodPlaybackFailoverController
                // 裁决（经 VodPlayerActivity -> VodPlaybackCoordinator），播放器层只采样续播位置并上抛，
                // 避免播放器层与编排层对同一次错误各穿透一次 forceRefresh。
                401, 403, 410 -> dispatch(PlaybackEvent.Fatal(mapped))
                429 -> applyVodDecision(controller.onRateLimited())
                404 -> applyVodDecision(controller.onLineFailure(failedUrl, StreamResolveError.HTTP_NOT_FOUND))
                else -> vodLineFailureOrRetry(mapped, controller, failedUrl, StreamResolveError.NETWORK_ERROR)
            }

            is PlaybackError.Network, is PlaybackError.Timeout ->
                vodLineFailureOrRetry(mapped, controller, failedUrl, StreamResolveError.NETWORK_ERROR)

            is PlaybackError.SourceParsing ->
                applyVodDecision(controller.onLineFailure(failedUrl, StreamResolveError.PARSE_ERROR))

            is PlaybackError.Unknown ->
                applyVodDecision(controller.onLineFailure(failedUrl, StreamResolveError.NETWORK_ERROR))
        }
    }

    /** 单线可重试错误先走 [RetryPolicy] 退避，耗尽后沿游标切下一线路。 */
    private fun vodLineFailureOrRetry(
        mapped: PlaybackError,
        controller: VodSessionController,
        failedUrl: String,
        resolveError: StreamResolveError,
    ) {
        when (val outcome = RetryPolicy.onFailure(retryState, mapped)) {
            is RetryPolicy.RetryOutcome.Retry -> {
                retryState = retryState.copy(retryCount = retryState.retryCount + 1)
                scheduleVodReload(outcome.delayMs)
            }

            is RetryPolicy.RetryOutcome.SwitchSource, RetryPolicy.RetryOutcome.Fatal ->
                applyVodDecision(controller.onLineFailure(failedUrl, resolveError))
        }
    }

    /** 同一线路退避后重连；世代号与控制器身份双校验，切集后迟到任务被丢弃。 */
    private fun scheduleVodReload(delayMs: Long) {
        val controller = vodController ?: return
        val generation = controller.sessionGeneration.toInt()
        val url = activeSession?.url ?: return
        // 捕获投递时刻的加载世代，回包时拿它跟"当前值"比较；
        // 原实现拿 controller.loadGeneration 跟自己比恒为 true，退避期间切线/重解析后迟到任务会覆盖新线路。
        val expectedLoadGen = controller.loadGeneration
        postPlaybackTask(delayMs) {
            if (!vodBackgroundGate.isForeground()) return@postPlaybackTask
            if (!generationGate.isCurrent(generation) || vodController !== controller) return@postPlaybackTask
            if (!controller.isLoadCurrent(expectedLoadGen)) return@postPlaybackTask
            prepareVod(url, controller.resumePositionMs, isRetry = true)
        }
    }

    /** 把一次会话解析结果应用到播放器（**必须在主线程**）。 */
    private fun applySessionResolution(
        channel: Channel,
        resolution: SessionResolution,
        event: PlaybackEvent,
    ) {
        when (resolution) {
            is SessionResolution.Failed -> {
                logSink.w(LogTag.PLAYER) { "会话解析失败：channel=${channel.id} error=${resolution.error}" }
                // 动态源解析失败：直接给出精确错误，不再回退到空地址
                dispatch(PlaybackEvent.Fatal(resolution.error))
            }

            is SessionResolution.Ready -> {
                resolution.session?.let { s ->
                    logSink.i(LogTag.PLAYER) {
                        "会话就绪：channel=${channel.id} url=${LogSanitizer.sanitizeMediaUrl(s.url)} " +
                            "mime=${s.mimeType} dynamic=${s.dynamic} ${LogSanitizer.sanitizeHeaders(s.headers)}"
                    }
                }
                activeSession = resolution.session
                val candidates = candidatesFor(resolution.session, channel)
                retryState = RetryPolicy.onChannelSwitched(candidates.size)
                val url = candidates.getOrNull(retryState.sourceIndex)
                if (url.isNullOrEmpty()) {
                    dispatch(PlaybackEvent.Fatal(PlaybackError.SourceParsing))
                    return
                }
                perfRecorder.markStreamReady(perfTraceId, url, resolution.session?.headers ?: channel.headers)
                prepare(url, channel, event)
            }
        }
    }

    /**
     * 解析当前频道的播放会话（**必须在解析线程调用**）。
     *
     * - 解析成功：返回会话快照（静态频道同样走这里，只是 `dynamic=false`）；
     * - 静态频道解析失败：返回 `Ready(null)`，调用方回退到频道自带的静态地址；
     * - 动态频道（`mgtv:` 等没有静态地址的频道）解析失败：返回 `Failed`，由调用方直接 Fatal。
     */
    private fun resolveSession(channel: Channel, reusePageUrl: String? = null): SessionResolution {
        val result = streamCoordinator.prepareForPlayback(
            channel,
            preferredDefinition = DEFAULT_PREFERRED_DEFINITION,
            reusePageUrl = reusePageUrl,
        )
        if (result is com.livetv.android.domain.stream.StreamResolveResult.Success) {
            val stream = result.stream
            return SessionResolution.Ready(
                PlaybackSession(
                    url = stream.url,
                    headers = stream.headers,
                    mimeType = stream.mimeType,
                    allowedHeaderHosts = stream.allowedHeaderHosts,
                    expiresAtMs = stream.expiresAtMs,
                    dynamic = stream.expiresAtMs != null || channel.streamUrl.isBlank(),
                    requiresDecrypt = stream.requiresDecrypt,
                    autoAdvanceOnEnd = stream.autoAdvanceOnEnd,
                    vodPageUrl = stream.vodPageUrl,
                ),
            )
        }
        val failure = result as com.livetv.android.domain.stream.StreamResolveResult.Failure
        if (channel.streamUrl.isNotBlank()) {
            // 静态频道：保留原有回退行为
            return SessionResolution.Ready(null)
        }
        return SessionResolution.Failed(mapResolveError(failure))
    }

    private fun mapResolveError(
        failure: com.livetv.android.domain.stream.StreamResolveResult.Failure,
    ): PlaybackError = when (failure.error) {
        StreamResolveError.HTTP_FORBIDDEN -> PlaybackError.HttpStatus(403)
        StreamResolveError.HTTP_NOT_FOUND -> PlaybackError.HttpStatus(404)
        StreamResolveError.HTTP_RATE_LIMITED -> PlaybackError.HttpStatus(429)
        StreamResolveError.NETWORK_ERROR -> PlaybackError.Network
        StreamResolveError.PARSE_ERROR -> PlaybackError.SourceParsing
        StreamResolveError.UNSUPPORTED_SOURCE -> PlaybackError.SourceParsing
        StreamResolveError.NO_PLAYABLE_SOURCE -> PlaybackError.SourceParsing
        StreamResolveError.AUTH_UNAVAILABLE -> PlaybackError.Unknown(failure.message)
    }

    /** 会话解析结果。 */
    private sealed interface SessionResolution {
        data class Ready(val session: PlaybackSession?) : SessionResolution
        data class Failed(val error: PlaybackError) : SessionResolution
    }

    /**
     * 候选地址列表：
     * - 动态会话只有解析出的那一个地址（过期由会话刷新处理，不走主备源切换）；
     * - 静态频道保持原有"主源 + 备用源"顺序。
     */
    private fun candidatesFor(session: PlaybackSession?, channel: Channel): List<String> {
        if (session != null && session.dynamic) return listOf(session.url)
        return RetryPolicy.candidateUrls(channel)
    }

    /**
     * 用指定地址与频道的请求头准备播放。
     *
     * 只重建 `MediaSource`/`DataSource`，**不重建 ExoPlayer**。
     */
    private fun prepare(
        url: String,
        channel: Channel,
        event: PlaybackEvent = PlaybackEvent.Prepare,
    ) {
        val exoPlayer = player ?: return
        exoPlayer.setSeekParameters(androidx.media3.exoplayer.SeekParameters.DEFAULT)
        resyncAdMuteState()
        currentInputIsHdr = false
        currentInputWidth = 0
        currentInputHeight = 0
        if (videoEnhanceMode != VideoEnhanceMode.OFF) {
            enhanceRuntimeTracker.onInitialize()
            logCurrentEnhanceRuntime()
        }
        val mediaSource = buildMediaSource(url, channel)
        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.playWhenReady = true
        exoPlayer.prepare()
        dispatch(event)
    }

    /**
     * 当前实际使用的播放地址（主源或备用源）。
     */
    fun currentUrl(): String? {
        val session = activeSession
        if (session != null && session.dynamic) return session.url
        val channel = currentChannel ?: return null
        return RetryPolicy.candidateUrls(channel).getOrNull(retryState.sourceIndex)
    }

    /** 切换播放/暂停，返回切换后的 `playWhenReady` 状态。 */
    fun togglePlayPause(): Boolean {
        val exoPlayer = player ?: return false
        val target = !exoPlayer.playWhenReady
        exoPlayer.playWhenReady = target
        return target
    }

    /** 当前是否处于计划播放状态（用于刷新播放/暂停按钮文案）。 */
    fun isPlayWhenReady(): Boolean = player?.playWhenReady == true

    /**
     * 构建 MediaSource：请求头与超时都配置在 `DataSource` 层。
     *
     * - 显式 MIME：来自会话解析结果（`application/x-mpegURL`），
     *   保证**无 `.m3u8` 后缀且服务端 Content-Type 不规范**的 HLS 也能进入 HLS 解析器；
     * - Host 白名单：动态会话的专用请求头按目标 URL 逐跳重新过滤，仅白名单域名保留；
     *   直播侧 `requireHttps = false` 允许 `*.qing.mgtv.com` 等跨协议明文回源，
     *   仅在 VOD 等需要严格 HTTPS 的路径阻断协议降级；静态频道保持默认工厂行为，零回归。
     */
    private fun buildMediaSource(url: String, channel: Channel?): MediaSource {
        val session = activeSession
        val headers = session?.headers ?: channel?.headers ?: emptyMap()
        val allowedHosts = session?.allowedHeaderHosts ?: emptySet()
        val mimeType = session?.mimeType
        val baseFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(READ_TIMEOUT_MS)
        // VOD 会话即使无请求头也走 ScopedHeaderDataSourceFactory：强制 HTTPS + 逐跳 URL 安全校验，
        // 不放宽 MGTV 明文回源例外；直播路径保持原有分支不变，零回归。
        val isVod = session?.isVod == true
        val httpFactory: DataSource.Factory = if (isVod || allowedHosts.isNotEmpty()) {
            // VOD 与带 Host 白名单的直播动态源都用非自动跟随的 HttpDataSource，
            // 所有 3xx 都回到 ScopedHeaderDataSource 逐跳校验与重新过滤请求头；
            // 静态直播源仍走上面的 DefaultHttpDataSource。
            val delegate: HttpDataSource.Factory =
                VodNonRedirectingHttpDataSourceFactory(
                    CONNECT_TIMEOUT_MS,
                    READ_TIMEOUT_MS,
                    requireHttps = isVod,
                ).apply {
                    if (isVod) {
                        connectionConfigurator = vodConnectionConfigurator
                    }
                }
            ScopedHeaderDataSourceFactory(
                delegate = delegate,
                headers = headers,
                allowedHostSuffixes = allowedHosts,
                logSink = logSink,
                requireHttps = isVod,
                urlSafetyCheck = if (isVod) {
                    vodUrlSafetyCheckOverride ?: { candidateUrl -> VodUrlSafetyPolicy.isAllowed(candidateUrl) }
                } else null,
                oneShotHandoff = if (isVod) vodOneShotHandoff else null,
                oneShotGeneration = if (isVod) session?.oneShotGeneration ?: -1L else -1L,
                oneShotSessionKey = if (isVod) session?.oneShotSessionKey else null,
                oneShotPlaylistUrl = if (isVod) session?.oneShotPlaylistUrl else null,
                traceSessionId = if (isVod) vodTraceContext?.sessionId else null,
                traceGeneration = if (isVod) vodTraceContext?.generation else null,
            )
        } else {
            baseFactory
                .setAllowCrossProtocolRedirects(true)
                .setDefaultRequestProperties(headers)
        }
        // 央视 cdrm 直播：在分片字节进入 Media3 前套一层本地解密。
        // native 不可用时 DataSource 自动透传原始分片，不影响其它来源。
        val dataSourceFactory: DataSource.Factory = if (session?.requiresDecrypt == true) {
            if (CctvNativeDecryptor.isAvailable()) {
                CctvDecryptDataSourceFactory(httpFactory, logSink)
            } else {
                logSink.w(LogTag.CCTV) { "解密库不可用，本场播放透传原始分片" }
                httpFactory
            }
        } else {
            httpFactory
        }
        // Media3 DefaultMediaSourceFactory 仅把 "application/x-mpegURL" 识别为 HLS；
        // 点播适配器传入的 "application/vnd.apple.mpegurl" 须经 StreamTypeDetector 归一，
        // 避免误走 ProgressiveMediaSource 导致 UnrecognizedInputFormatException。
        val normalizedMimeType = StreamTypeDetector.inferMimeType(url, mimeType) ?: mimeType
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(url))
            .apply { normalizedMimeType?.let { setMimeType(it) } }
            .build()
        val fastFailStatuses = if (isVod) VOD_FAST_FAIL_HTTP_STATUSES else RetryPolicy.FAST_FAIL_HTTP_STATUSES
        val streamKind = VodCacheStreamClassifier.classify(url, normalizedMimeType)
        val vodCache = session?.vodCacheIdentity
        if (channel == null && isVod && !vodCacheFallback.isFallbackUsed && vodCache != null && streamKind != null) {
            val manager = cacheManager()
            // 主线程装配只做无锁就绪探测；预热未完成时本次首播纯在线降级，绝不在主线程等 SimpleCache 构造。
            val cache = manager.getCacheIfReadyOrNull()
            if (cache == null) {
                VodMediaCache.warmUpAsync(appContext)
            }
            if (cache != null) {
                val loadErrorPolicy = NoRetryOnClientErrorPolicy(fastFailStatuses = fastFailStatuses)
                val urlSafetyCheck = vodUrlSafetyCheckOverride
                    ?: manager.urlSafetyCheck
                    ?: { candidateUrl -> VodUrlSafetyPolicy.isAllowed(candidateUrl) }
                val activeKeySink = vodCacheSessionId?.let { sid ->
                    { key: String -> manager.recordActiveKey(sid, key) }
                }
                val keyFactory = VodCacheKeyFactory(streamKind, vodCache, activeKeySink)
                val traceSid = vodTraceContext?.sessionId
                val traceGen = vodTraceContext?.generation
                if (traceSid != null && traceGen != null) {
                    com.livetv.android.domain.vod.VodTraceRecorder.registerCacheMetricsGeneration(traceSid, traceGen)
                }
                val meteredUpstreamFactory = run {
                    val networkTransferListener = object : androidx.media3.datasource.TransferListener {
                        override fun onTransferInitializing(
                            source: androidx.media3.datasource.DataSource,
                            dataSpec: androidx.media3.datasource.DataSpec,
                            isNetwork: Boolean,
                        ) = Unit

                        override fun onTransferStart(
                            source: androidx.media3.datasource.DataSource,
                            dataSpec: androidx.media3.datasource.DataSpec,
                            isNetwork: Boolean,
                        ) = Unit

                        override fun onBytesTransferred(
                            source: androidx.media3.datasource.DataSource,
                            dataSpec: androidx.media3.datasource.DataSpec,
                            isNetwork: Boolean,
                            bytesTransferred: Int,
                        ) {
                            if (isNetwork && bytesTransferred > 0) {
                                vodSpeedMeter.onBytesTransferred(bytesTransferred)
                                if (traceSid != null && traceGen != null) {
                                    com.livetv.android.domain.vod.VodTraceRecorder.recordCacheBytes(
                                        sessionId = traceSid,
                                        generation = traceGen,
                                        networkMediaBytesDelta = bytesTransferred.toLong(),
                                    )
                                }
                            }
                        }

                        override fun onTransferEnd(
                            source: androidx.media3.datasource.DataSource,
                            dataSpec: androidx.media3.datasource.DataSpec,
                            isNetwork: Boolean,
                        ) = Unit
                    }
                    androidx.media3.datasource.DataSource.Factory {
                        dataSourceFactory.createDataSource().apply {
                            addTransferListener(networkTransferListener)
                        }
                    }
                }
                val cachedFactory = CacheDataSource.Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(meteredUpstreamFactory)
                    .setCacheKeyFactory(keyFactory)
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .apply {
                        if (traceSid != null && traceGen != null) {
                            setEventListener(
                                object : CacheDataSource.EventListener {
                                    override fun onCachedBytesRead(cacheSizeBytes: Long, cachedBytesRead: Long) {
                                        if (cachedBytesRead > 0L) {
                                            com.livetv.android.domain.vod.VodTraceRecorder.recordCacheBytes(
                                                sessionId = traceSid,
                                                generation = traceGen,
                                                cachedBytesDelta = cachedBytesRead,
                                            )
                                        }
                                    }

                                    override fun onCacheIgnored(reason: Int) {
                                        com.livetv.android.domain.vod.VodTraceRecorder.recordCacheIgnored(
                                            sessionId = traceSid,
                                            generation = traceGen,
                                            isUnsetLength = reason == CacheDataSource.CACHE_IGNORED_REASON_UNSET_LENGTH,
                                        )
                                    }
                                },
                            )
                        }
                    }
                if (streamKind == VodCacheStreamClassifier.KIND_HLS) {
                    val hlsFactory = VodHlsDataSourceFactory(
                        cachedDataSourceFactory = cachedFactory,
                        upstreamDataSourceFactory = dataSourceFactory,
                        requireHttps = true,
                        urlSafetyCheck = urlSafetyCheck,
                    )
                    return HlsMediaSource.Factory(hlsFactory)
                        .setPlaylistParserFactory(createVodAdStrippingPlaylistParserFactory())
                        .setLoadErrorHandlingPolicy(loadErrorPolicy)
                        .createMediaSource(mediaItem)
                }
                val validatingFactory = VodUrlValidatingDataSourceFactory(
                    delegate = cachedFactory,
                    requireHttps = true,
                    urlSafetyCheck = urlSafetyCheck,
                )
                return ProgressiveMediaSource.Factory(validatingFactory)
                    .setLoadErrorHandlingPolicy(loadErrorPolicy)
                    .createMediaSource(mediaItem)
            }
        }
        // 点播降级纯在线 HLS 路径（channel == null && isVod）：同样挂接切片级插播广告过滤器，不触碰共享 DefaultMediaSourceFactory。
        if (channel == null && isVod && streamKind == VodCacheStreamClassifier.KIND_HLS) {
            return HlsMediaSource.Factory(dataSourceFactory)
                .setPlaylistParserFactory(createVodAdStrippingPlaylistParserFactory())
                .setLoadErrorHandlingPolicy(NoRetryOnClientErrorPolicy(fastFailStatuses = fastFailStatuses))
                .createMediaSource(mediaItem)
        }
        // 直播、CCTV 4K（channel != null）、降级后非 HLS 或流类型未知：完全保持纯在线链路。
        return ProgressiveMediaSourceFactoryHolder.create(dataSourceFactory, mediaItem, fastFailStatuses)
    }

    private fun createVodAdStrippingPlaylistParserFactory():
        com.livetv.android.media.VodAdStrippingHlsPlaylistParserFactory =
        com.livetv.android.media.VodAdStrippingHlsPlaylistParserFactory(
            onSanitized = { result ->
                val summary = com.livetv.android.domain.vod.VodHlsPlaylistSanitizer
                    .formatSanitizedLogSummary(result)
                logSink.i(LogTag.PLAYER) { summary }
            },
        )

    private fun cacheManager(): VodMediaCache = vodMediaCache ?: VodMediaCache.getInstance(appContext)

    /**
     * 主线程只读快照：返回当前 VOD 播放会话的脱敏缓存投影上下文与不可变 HLS 清单引用，
     * 绝不暴露底层 `SimpleCache` 或带签名的原始 URL。
     * 直播、CCTV 4K、已降级纯在线、未知流类型或时长未知时返回 `null`。
     */
    fun snapshotVodCacheProjection(): VodCacheProjectionSnapshot? {
        val isLive = currentChannel != null
        val isFallbackUsed = vodCacheFallback.isFallbackUsed
        val identity = vodCacheIdentity
        val session = activeSession
        val url = session?.url
        val mimeType = session?.mimeType
        val streamKind = if (url != null) VodCacheStreamClassifier.classify(url, mimeType) else null
        val durationMs = player?.duration?.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        if (isLive || isFallbackUsed || identity == null || streamKind == null || durationMs <= 0L) {
            return null
        }
        val progressiveKey = if (streamKind == VodCacheStreamClassifier.KIND_PROG && url != null) {
            VodCacheKeyFactory.computeKey(VodCacheStreamClassifier.KIND_PROG, identity, url)
        } else {
            null
        }
        val hlsPlaylist = if (streamKind == VodCacheStreamClassifier.KIND_HLS) {
            (player?.currentManifest as? androidx.media3.exoplayer.hls.HlsManifest)?.mediaPlaylist
        } else {
            null
        }
        return VodCacheProjectionSnapshot(
            context = VodCacheProjectionContext(
                identity = identity,
                streamKind = streamKind,
                progressiveCacheKey = progressiveKey,
                isFallbackUsed = false,
                isLive = false,
            ),
            durationMs = durationMs,
            hlsMediaPlaylist = hlsPlaylist,
        )
    }

    private fun resetVodCacheSession() {
        vodCacheSessionId?.let { cacheManager().unregisterActiveSession(it) }
        vodCacheSessionId = null
        vodCacheIdentity = null
        vodTraceContext = null
        vodCacheFallback.reset()
    }

    // ---------------- 错误与重试调度 ----------------

    /**
     * 处理播放错误：
     * - 动态会话（带有效期的签名地址）先交给 [StreamRefreshCoordinator]：
     *   403 最多重新解析 1 次、429 立即快速失败，杜绝无限重试；
     * - 其余情况沿用既有 [RetryPolicy] 重试 / 主备源切换策略。
     */
    private fun handlePlaybackError(error: PlaybackException) {
        val mapped = mapException(error)
        val causeChain = generateSequence(error as Throwable?) { it.cause }
            .take(8)
            .joinToString(" <- ") { cause ->
                val status = (cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                cause.javaClass.name + if (status != null) "(status=$status)" else ""
            }
        logSink.w(LogTag.PLAYER) {
            "播放错误 code=${error.errorCode} mapped=$mapped causeChain=$causeChain"
        }
        // 自愈事件按设计稿符号分列计数；traceId 不匹配时 Recorder 内部自动丢弃。
        if (mapped is PlaybackError.HttpStatus) {
            when (mapped.code) {
                403 -> perfRecorder.addSelfHeal(perfTraceId, SelfHealEvent.HTTP_403)
                429 -> perfRecorder.addSelfHeal(perfTraceId, SelfHealEvent.HTTP_429)
            }
        }
        // VOD 会话：错误交给 VodSessionController 决定切线/重解析/终态，与直播重试策略完全隔离。
        if (activeSession?.isVod == true && vodController != null) {
            handleVodPlaybackError(mapped, generationGate.current(), error)
            return
        }
        if (mapped is PlaybackError.HttpStatus && activeSession?.dynamic == true) {
            val channel = currentChannel
            if (channel != null) {
                val generation = generationGate.current()
                resolutionExecutor.execute {
                    val action = streamCoordinator.onPlaybackHttpError(
                        channel,
                        mapped.code,
                        preferredDefinition = DEFAULT_PREFERRED_DEFINITION,
                    )
                    postPlaybackTask {
                        if (!generationGate.isCurrent(generation) || currentChannel !== channel) return@postPlaybackTask
                        when (action) {
                            is StreamRefreshCoordinator.RefreshAction.Reconnect ->
                                applyResolvedStream(action.stream)

                            is StreamRefreshCoordinator.RefreshAction.FastFail ->
                                dispatch(PlaybackEvent.Fatal(mapped))

                            is StreamRefreshCoordinator.RefreshAction.DelegateToRetryPolicy ->
                                applyRetryPolicy(mapped)
                        }
                    }
                }
                return
            }
        }
        applyRetryPolicy(mapped)
    }

    /**
     * 使用重新解析出的会话重连（动态地址过期或 403 刷新后拿到新地址）。
     */
    private fun applyResolvedStream(stream: com.livetv.android.domain.stream.ResolvedStream) {
        val channel = currentChannel ?: return
        logSink.i(LogTag.PLAYER) {
            "403 重解析就绪：channel=${channel.id} url=${LogSanitizer.sanitizeMediaUrl(stream.url)}"
        }
        activeSession = PlaybackSession(
            url = stream.url,
            headers = stream.headers,
            mimeType = stream.mimeType,
            allowedHeaderHosts = stream.allowedHeaderHosts,
            expiresAtMs = stream.expiresAtMs,
            dynamic = true,
            requiresDecrypt = stream.requiresDecrypt,
            autoAdvanceOnEnd = stream.autoAdvanceOnEnd,
            vodPageUrl = stream.vodPageUrl,
        )
        retryState = retryState.copy(sourceIndex = 0, retryCount = 0)
        perfRecorder.markStreamReady(perfTraceId, stream.url, stream.headers)
        prepare(stream.url, channel, PlaybackEvent.Retry)
    }

    /**
     * 既有重试策略：每源退避重试 → 切换备用源 → 致命错误；401/403/429 走快速失败。
     */
    private fun applyRetryPolicy(mapped: PlaybackError) {
        if (RetryPolicy.isFastFail(mapped)) {
            handleFastFail(mapped)
            return
        }
        val outcome = RetryPolicy.onFailure(retryState, mapped)
        when (outcome) {
            is RetryPolicy.RetryOutcome.Retry -> {
                retryState = retryState.copy(retryCount = retryState.retryCount + 1)
                dispatch(PlaybackEvent.Failed(mapped))
                emitEvent(
                    PlayerEvent.Retrying(
                        attempt = retryState.retryCount,
                        max = RetryPolicy.MAX_RETRIES_PER_SOURCE,
                    ),
                )
                scheduleReload(outcome.delayMs)
            }

            is RetryPolicy.RetryOutcome.SwitchSource -> {
                retryState = retryState.copy(sourceIndex = outcome.index, retryCount = 0)
                dispatch(PlaybackEvent.Failed(mapped))
                emitEvent(PlayerEvent.SwitchingSource(outcome.index))
                scheduleReload(SWITCH_SOURCE_DELAY_MS)
            }

            RetryPolicy.RetryOutcome.Fatal -> {
                dispatch(PlaybackEvent.Fatal(mapped))
            }
        }
    }

    /**
     * 快速失败：HTTP 401 / 403 / 429。
     *
     * 这类结论重试也不会变好（鉴权失败、防盗链拦截、风控限流），因此：
     * - 取消当前源所有待执行的退避重试；
     * - 还有备用源 → **立即**切到下一条源（不再等 1500ms / 3000ms）；
     * - 没有备用源 → `Fatal`，进入 `PlaybackState.Error(fatal = true)` 等用户手动重置。
     */
    private fun handleFastFail(mapped: PlaybackError) {
        cancelPendingPlaybackTasks()
        resetAdMuteState(AdMuteStateMachine.Event.ChannelSwitched)
        when (val outcome = RetryPolicy.onFailure(retryState, mapped)) {
            is RetryPolicy.RetryOutcome.SwitchSource -> {
                retryState = retryState.copy(sourceIndex = outcome.index, retryCount = 0)
                emitEvent(PlayerEvent.SwitchingSource(outcome.index))
                scheduleReload(FAST_FAIL_SWITCH_DELAY_MS)
            }

            else -> dispatch(PlaybackEvent.Fatal(mapped))
        }
    }

    /**
     * 调度一次重新加载当前地址。
     *
     * 回调执行时会再次校验"频道没变"，避免切台后旧的重试任务误伤新频道。
     */
    private fun scheduleReload(delayMs: Long) {
        val channel = currentChannel ?: return
        val expectedChannel = channel
        val expectedGeneration = generationGate.current()
        val url = candidatesFor(activeSession, expectedChannel).getOrNull(retryState.sourceIndex)
        if (url.isNullOrEmpty()) {
            dispatch(PlaybackEvent.Fatal(PlaybackError.SourceParsing))
            return
        }
        postPlaybackTask(delayMs) {
            if (generationGate.isCurrent(expectedGeneration) && currentChannel === expectedChannel) {
                prepare(url, expectedChannel, PlaybackEvent.Retry)
            }
        }
    }

    /**
     * 播放成功（由桥接层在收到可播放信号后调用）：重试计数清零，保持当前源。
     */
    fun markPlaying() {
        retryState = RetryPolicy.onSuccess(retryState)
        // 起播成功：重置动态会话的 403 刷新预算，长播数小时后再次到期仍可刷新一次
        resolutionExecutor.execute { streamCoordinator.onPlaybackRecovered() }
        // VOD 会话：复位单次重解析预算并清零单线退避计数。
        vodController?.markRecovered()
    }

    /**
     * 把 Media3 异常翻译成纯策略层的错误分类。
     *
     * 状态码只从 **cause 链**里取 `HttpDataSource.InvalidResponseCodeException.responseCode`——
     * 那才是真正的 HTTP 响应码。
     *
     * 不使用 `PlaybackException.errorCode` 反推状态码：该错误码属于 Media3 自己的 IO 语义
     * （2001 网络连接失败、2002 连接超时、2004 坏 HTTP 状态…），把它当 HTTP 状态码展示会
     * 产生"HTTP 2001"这类误导性文案。
     */
    private fun mapException(error: PlaybackException): PlaybackError {
        val responseCode = findInvalidResponseCode(error)
        if (responseCode != null) {
            return PlaybackErrorMapper.map(responseCode, PlaybackErrorMapper.CauseKind.HTTP_STATUS)
        }
        return PlaybackErrorMapper.map(null, classifyCause(error))
    }

    /**
     * 沿 cause 链向下查找 `InvalidResponseCodeException`，返回其 HTTP 响应码。
     *
     * 链上可能有多个嵌套异常（`PlaybackException` → `HttpDataSourceException` → `InvalidResponseCodeException`），
     * 因此必须逐层遍历而不是只看第一层 cause。
     */
    private fun findInvalidResponseCode(error: PlaybackException): Int? {
        var cause: Throwable? = error.cause
        var depth = 0
        while (cause != null && depth < MAX_CAUSE_DEPTH) {
            if (cause is HttpDataSource.InvalidResponseCodeException) {
                return cause.responseCode
            }
            cause = cause.cause
            depth++
        }
        return null
    }

    /**
     * 沿 cause 链判断失败原因。
     *
     * 逐层遍历而不是只看第一层：`HttpDataSourceException` 会包着真正的
     * `UnknownHostException` / `SocketTimeoutException`，只看第一层会一律归为网络错误。
     */
    private fun classifyCause(error: PlaybackException): PlaybackErrorMapper.CauseKind {
        var cause: Throwable? = error.cause
        var depth = 0
        var sawIoException = false
        while (cause != null && depth < MAX_CAUSE_DEPTH) {
            when (cause) {
                is java.net.SocketTimeoutException -> return PlaybackErrorMapper.CauseKind.TIMEOUT
                is java.net.UnknownHostException -> return PlaybackErrorMapper.CauseKind.NETWORK
                is java.net.ConnectException -> return PlaybackErrorMapper.CauseKind.NETWORK
                is java.io.IOException -> sawIoException = true
            }
            cause = cause.cause
            depth++
        }
        // 兜底：链上出现过 IOException 但没匹配到更具体类型时仍算网络问题
        if (sawIoException) return PlaybackErrorMapper.CauseKind.NETWORK
        // Media3 明确判定为"坏 HTTP 状态"但链上却没有响应码 -> 源解析/未知
        return if (error.errorCode == ERROR_CODE_IO_BAD_HTTP_STATUS) {
            PlaybackErrorMapper.CauseKind.SOURCE_PARSING
        } else {
            PlaybackErrorMapper.CauseKind.UNKNOWN
        }
    }

    // ---------------- 单一观察口：状态推送 / 事件 / 意图 ----------------

    /**
     * 执行一次播放控制**意图**。
     *
     * 只做转发：`when` 分派在 [PlayerActionRouter] 里，重试/切源/错误映射仍留在原处，
     * 本方法不含任何业务判断。分派完成后补推一次状态，保证 `isPlaying` / `videoEnhanceMode`
     * 这类"没有独立状态机事件"的字段也能及时到达宿主（重复推送由宿主按字段 diff 去重）。
     *
     * 线程：主线程直接执行（保持与改造前同步调用一致的时序）；其它线程 `post` 回主线程。
     */
    fun dispatch(action: PlayerAction) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatchOnMain(action)
        } else {
            postPlaybackTask { dispatchOnMain(action) }
        }
    }

    private fun dispatchOnMain(action: PlayerAction) {
        actionRouter.dispatch(action)
        emitState()
    }

    /** 推送一份完整状态快照。 */
    private fun emitState() {
        listener?.onStateChanged(currentUiState())
    }

    /** 推送一次性事件。 */
    private fun emitEvent(event: PlayerEvent) {
        listener?.onEvent(event)
    }

    /** 重新采样视频信息后推送状态（对应 Media3 的尺寸/轨道/播放状态回调）。 */
    private fun emitVideoMetadata() {
        videoInfo = getVideoInfoSnapshot()
        emitState()
    }

    private fun currentUiState(): NativePlayerUiState = NativePlayerUiState(
        channel = currentChannel,
        playbackState = playbackState,
        retryState = retryState,
        adMuteState = adMuteStateMachine.state,
        videoEnhanceMode = videoEnhanceMode,
        isPlaying = player?.playWhenReady == true && playbackState != PlaybackState.Paused,
        videoInfo = videoInfo,
    )

    /** 派发纯策略层事件并更新状态。 */
    private fun dispatch(event: PlaybackEvent) {
        if (event is PlaybackEvent.Fatal) {
            cancelPendingPlaybackTasks()
            resetAdMuteState(AdMuteStateMachine.Event.ChannelSwitched)
        }
        playbackState = PlaybackReducer.reduce(playbackState, event)
        emitState()
    }

    /** MediaSource 构建的薄封装：使用 DefaultMediaSourceFactory 自动支持 HLS (.m3u8) 与渐进式流。 */
    /**
     * MediaSource 构建的薄封装：使用 `DefaultMediaSourceFactory` 自动支持 HLS（`.m3u8`）与渐进式流，
     * 并挂载 [NoRetryOnClientErrorPolicy]，避免 Media3 底层把 401/403/429 再重试 3 次
     * （应用层 `RetryPolicy` 已经判定这三类不可重试，两层叠加会把一次 403 放大成 4 次请求）。
     */
    private object ProgressiveMediaSourceFactoryHolder {
        fun create(
            dataSourceFactory: DataSource.Factory,
            mediaItem: MediaItem,
            fastFailStatuses: Set<Int> = RetryPolicy.FAST_FAIL_HTTP_STATUSES,
        ): MediaSource = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(dataSourceFactory)
            .setLoadErrorHandlingPolicy(NoRetryOnClientErrorPolicy(fastFailStatuses = fastFailStatuses))
            .createMediaSource(mediaItem)
    }
}
