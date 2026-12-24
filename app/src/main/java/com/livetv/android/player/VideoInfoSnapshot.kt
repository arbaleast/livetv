package com.livetv.android.player

import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.util.VideoEnhanceRuntimeState

/**
 * 实时视频信息条的**只读快照**（纯 Kotlin，可纯 JVM 单测）。
 *
 * 由 `PlayerManager.getVideoInfoSnapshot()` 从 Media3 采样后填充，UI 只读取本快照，
 * 不直接接触 `ExoPlayer`。字段全部为不可变的原始类型，便于做 `equals` 比较来决定是否重绘。
 *
 * 之所以从 `PlayerManager` 内部类上移为独立文件：`NativePlayerUiState` 需要持有该快照，
 * 而状态快照必须保持纯 Kotlin（不依赖 `PlayerManager` 这个 Android/Media3 桥接类）。
 *
 * @param inputWidth 解码输入宽度（优先取码流 `Format`，回退到渲染尺寸）
 * @param inputHeight 解码输入高度
 * @param outputWidth 实际渲染宽度
 * @param outputHeight 实际渲染高度
 * @param formatFps 码流标称帧率（未知为 -1）
 * @param codecMime 视频采样 MIME
 * @param videoCodecs 视频 codecs 串
 * @param bitrateBps 视频码率（未知为 -1）
 * @param audioMime 音频采样 MIME
 * @param audioCodecs 音频 codecs 串
 * @param audioBitrateBps 音频码率（未知为 -1）
 * @param renderedFrames 已渲染帧数
 * @param droppedFrames 丢帧数
 * @param bufferedMs 当前缓冲时长
 * @param streamHost 播放地址的 Host
 * @param streamType `HLS` / `Progressive`
 * @param enhanceMode 当前超分档位
 * @param enhanceRuntime 超分管线真实运行态（含输入/输出尺寸与跳过/回退原因）
 */
data class VideoInfoSnapshot(
    val inputWidth: Int,
    val inputHeight: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    val formatFps: Float,
    val codecMime: String?,
    val videoCodecs: String?,
    val bitrateBps: Int,
    val audioMime: String?,
    val audioCodecs: String?,
    val audioBitrateBps: Int,
    val renderedFrames: Int,
    val droppedFrames: Int,
    val bufferedMs: Long,
    val streamHost: String?,
    val streamType: String,
    val enhanceMode: VideoEnhanceMode,
    val enhanceRuntime: VideoEnhanceRuntimeState,
)
