package com.livetv.android.ui.player

import android.content.Context
import com.livetv.android.R
import com.livetv.android.util.VideoEnhanceBypassReason
import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.util.VideoEnhanceRuntimeState
import com.livetv.android.util.VideoEnhanceRuntimeStatus

/**
 * 手机播放页超分状态文案映射：把真实运行态映射到既有字符串资源。
 *
 * 直播页与点播页共用同一套文案语义，避免一边显示档位、一边只显示“初始化中”
 * 导致 1080p / HDR 直通被误认为功能失效。
 */
object VideoEnhanceUiText {

    fun modeLabelRes(mode: VideoEnhanceMode): Int = when (mode) {
        VideoEnhanceMode.OFF -> R.string.player_enhance_off
        VideoEnhanceMode.STANDARD -> R.string.player_enhance_standard
        VideoEnhanceMode.STRONG -> R.string.player_enhance_strong
        VideoEnhanceMode.FILM -> R.string.player_enhance_film
    }

    fun statusRes(
        mode: VideoEnhanceMode,
        runtime: VideoEnhanceRuntimeState,
    ): Int = when (runtime.status) {
        VideoEnhanceRuntimeStatus.OFF -> R.string.player_video_info_status_off
        VideoEnhanceRuntimeStatus.INITIALIZING -> R.string.player_video_info_status_initializing
        VideoEnhanceRuntimeStatus.ACTIVE -> when (mode) {
            VideoEnhanceMode.STANDARD -> R.string.player_video_info_status_standard
            VideoEnhanceMode.STRONG -> R.string.player_video_info_status_strong
            VideoEnhanceMode.FILM -> if (runtime.scale >= 2) {
                R.string.player_video_info_status_film_fsr1
            } else {
                R.string.player_video_info_status_film_rcas
            }
            VideoEnhanceMode.OFF -> R.string.player_video_info_status_off
        }
        VideoEnhanceRuntimeStatus.BYPASSED -> R.string.player_video_info_status_bypass_reason
        VideoEnhanceRuntimeStatus.FAILED_FALLBACK -> R.string.player_video_info_status_failed
    }

    fun reasonRes(reason: VideoEnhanceBypassReason?): Int = when (reason) {
        VideoEnhanceBypassReason.HDR_UNSUPPORTED -> R.string.player_video_info_enhance_reason_hdr
        VideoEnhanceBypassReason.HIGH_RESOLUTION ->
            R.string.player_video_info_enhance_reason_high_res
        VideoEnhanceBypassReason.MAX_TEXTURE_SIZE ->
            R.string.player_video_info_enhance_reason_max_texture
        VideoEnhanceBypassReason.SHADER_LOAD_FAILED ->
            R.string.player_video_info_enhance_reason_shader_load
        VideoEnhanceBypassReason.GL_INIT_FAILED ->
            R.string.player_video_info_enhance_reason_gl_init
        VideoEnhanceBypassReason.GL_RENDER_FAILED ->
            R.string.player_video_info_enhance_reason_gl_render
        null -> R.string.player_video_info_enhance_reason_unknown
    }

    /** 信息浮层中的真实状态：ACTIVE 带倍数，BYPASSED / FAILED 带具体原因。 */
    fun statusText(
        context: Context,
        mode: VideoEnhanceMode,
        runtime: VideoEnhanceRuntimeState,
    ): String {
        val res = statusRes(mode, runtime)
        return when (runtime.status) {
            VideoEnhanceRuntimeStatus.ACTIVE ->
                if (mode == VideoEnhanceMode.FILM) {
                    if (runtime.scale >= 2) {
                        context.getString(res, runtime.scale)
                    } else {
                        context.getString(res)
                    }
                } else {
                    context.getString(res, runtime.scale)
                }
            VideoEnhanceRuntimeStatus.BYPASSED,
            VideoEnhanceRuntimeStatus.FAILED_FALLBACK,
            -> context.getString(res, context.getString(reasonRes(runtime.reason)))
            else -> context.getString(res)
        }
    }

    /** 档位切换后的 HUD：同时给出所选档位与当前真实状态，直通时显式带原因。 */
    fun switchHudText(
        context: Context,
        mode: VideoEnhanceMode,
        runtime: VideoEnhanceRuntimeState,
    ): String {
        val detail = when {
            mode == VideoEnhanceMode.OFF -> context.getString(modeLabelRes(mode))
            runtime.status == VideoEnhanceRuntimeStatus.ACTIVE ->
                statusText(context, mode, runtime)
            else -> "${context.getString(modeLabelRes(mode))} · " +
                statusText(context, mode, runtime)
        }
        return context.getString(R.string.player_enhance_hud_format, detail)
    }
}
