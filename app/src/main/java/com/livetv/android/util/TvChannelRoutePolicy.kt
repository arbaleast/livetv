package com.livetv.android.util

import com.livetv.android.domain.model.Channel

/**
 * Android TV 端点击/选择频道的路由判定策略（纯 Kotlin，不引入 WebView）。
 *
 * - `cctv:` 且为 cctv1–cctv17 直播 → [TvChannelRouteAction.PlayNative]（本地 VDN 鉴权后原生播放）；
 * - `cctv:cctv4k` 点播轮播 → [TvChannelRouteAction.UnsupportedCctv]（原生 wasm 解密 trap 未闭合，临时回退提示；TV 无 WebView 容器）；
 * - `cctv8k` 等其余点播轮播 → [TvChannelRouteAction.UnsupportedCctv]（无原生解析、TV 端无 WebView 兜底，友好提示）；
 * - `mgtv:` 动态源或具备非空 `streamUrl` 的普通 IPTV → [TvChannelRouteAction.PlayNative]；
 * - 其余空地址频道 → [TvChannelRouteAction.NoStreamUrl]。
 */
sealed interface TvChannelRouteAction {
    data object UnsupportedCctv : TvChannelRouteAction
    data object PlayNative : TvChannelRouteAction
    data object NoStreamUrl : TvChannelRouteAction
}

object TvChannelRoutePolicy {

    const val CCTV_PREFIX = "cctv:"
    const val MGTV_PREFIX = "mgtv:"
    const val CCTV_4K_CHANNEL_ID = "cctv:cctv4k"

    fun isCctvChannel(channelId: String?): Boolean =
        channelId?.trim()?.lowercase()?.startsWith(CCTV_PREFIX) == true

    /** cctv1–cctv17 直播频道识别（与 VDN 原生播放范围一致）。 */
    private fun isNativeCctvLive(channelId: String?): Boolean {
        val key = channelId?.trim()?.lowercase()?.removePrefix(CCTV_PREFIX) ?: return false
        val number = key.removePrefix("cctv").toIntOrNull() ?: return false
        return number in 1..17 && key == "cctv$number"
    }

    fun decide(channel: Channel): TvChannelRouteAction = when {
        isNativeCctvLive(channel.id) -> TvChannelRouteAction.PlayNative
        // cctv4k 当前回退 WebView（Mobile 由 CctvWebPlayerActivity 承接；TV 无 WebView 容器，给不支持提示）。
        channel.id.trim().equals(CCTV_4K_CHANNEL_ID, ignoreCase = true) -> TvChannelRouteAction.UnsupportedCctv
        isCctvChannel(channel.id) -> TvChannelRouteAction.UnsupportedCctv
        channel.streamUrl.isNotBlank() ||
            channel.id.trim().lowercase().startsWith(MGTV_PREFIX) -> TvChannelRouteAction.PlayNative
        else -> TvChannelRouteAction.NoStreamUrl
    }
}
