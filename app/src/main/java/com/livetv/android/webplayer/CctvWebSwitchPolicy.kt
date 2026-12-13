package com.livetv.android.webplayer

import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.model.ChannelCategory

/**
 * CCTV WebView 选台抽屉路由决策器（纯 Kotlin，可纯 JVM 单测）。
 *
 * 遵循原生优先：兜底网页里选台，凡原生可播的都回流原生，只有 4K 点播轮播常驻本容器。
 *
 * - 同台 → `NoOp`（不算切台，保留当前播放）；
 * - CCTV 1–17 直播 → `SwitchToNativePlayer`（从兜底回流原生，兑现原生优先）；
 * - CCTV-4K 点播轮播 → `ReloadInPlace`（VDN/解密都不支持，容器内节目池轮播，不重建 Activity）；
 * - 8K 或不在支持范围内的 CCTV → `UnsupportedToast`；
 * - MGTV / 普通 IPTV → `SwitchToNativePlayer`（由 Activity 销毁 WebView 后拉起 `MobileNativePlayerActivity`）。
 */
sealed interface CctvWebSwitchAction {
    data object NoOp : CctvWebSwitchAction
    data class ReloadInPlace(
        val channelId: String,
        val channelName: String,
        val url: String,
    ) : CctvWebSwitchAction
    data object UnsupportedToast : CctvWebSwitchAction
    data class SwitchToNativePlayer(val channel: Channel) : CctvWebSwitchAction
}

object CctvWebSwitchPolicy {

    fun decide(
        currentChannelId: String?,
        targetChannel: Channel,
    ): CctvWebSwitchAction {
        val targetKey = CctvWebChannel.keyOf(targetChannel.id)
        if (targetKey == null) {
            val normalizedId = targetChannel.id.trim().lowercase()
            val isUnsupportedCctv = normalizedId.startsWith(CctvWebChannel.CHANNEL_PREFIX) ||
                (normalizedId.startsWith("cctv") && targetChannel.streamUrl.isBlank())
            return if (isUnsupportedCctv) {
                CctvWebSwitchAction.UnsupportedToast
            } else {
                CctvWebSwitchAction.SwitchToNativePlayer(targetChannel)
            }
        }

        // 同台不算切台，保留当前播放（4K 常驻容器内轮播也走这里）。
        if (CctvWebChannel.keyOf(currentChannelId) == targetKey) {
            return CctvWebSwitchAction.NoOp
        }
        // 4K 点播轮播是唯一天生不支持原生的频道，留在容器内按节目池重载。
        if (CctvWebChannel.isVodPoolChannel(targetKey)) {
            return CctvWebSwitchAction.ReloadInPlace(
                channelId = "${CctvWebChannel.CHANNEL_PREFIX}$targetKey",
                channelName = targetChannel.name,
                url = "",
            )
        }
        // cctv1–17 直播：原生优先，从兜底回流原生（包括从 4K 切到直播，或直播间互切）。
        return CctvWebSwitchAction.SwitchToNativePlayer(targetChannel)
    }

    /** 目录为空（冷启动/加载失败）时回退到受支持的 CCTV 1–17，保证抽屉可用。 */
    fun resolveCategories(
        storeCategories: List<ChannelCategory>,
    ): List<ChannelCategory> {
        if (storeCategories.isNotEmpty()) return storeCategories
        val channels = (1..17).map { index ->
            Channel(
                id = "${CctvWebChannel.CHANNEL_PREFIX}cctv$index",
                name = "CCTV-$index",
                description = "",
                streamUrl = "",
            )
        }
        return listOf(
            ChannelCategory(
                id = "${CctvWebChannel.CHANNEL_PREFIX}all",
                name = "央视直播",
                channels = channels,
            ),
        )
    }

    /** 按频道 id 查名称；目录里找不到时退回非空调用方兜底名或 `CCTV-N`。 */
    fun resolveChannelName(
        channelId: String?,
        categories: List<ChannelCategory>,
        fallbackName: String? = null,
    ): String {
        if (!channelId.isNullOrBlank()) {
            categories.asSequence()
                .flatMap { it.channels.asSequence() }
                .firstOrNull { it.id == channelId }
                ?.let { return it.name }
        }
        val key = CctvWebChannel.keyOf(channelId)
        val trimmedFallback = fallbackName?.trim()?.takeIf { it.isNotEmpty() }
        return trimmedFallback ?: key?.let { "CCTV-${it.removePrefix("cctv")}" } ?: "CCTV"
    }
}
