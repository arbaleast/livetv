package com.livetv.android.domain.stream

import com.livetv.android.domain.model.Channel

/**
 * 按频道前缀把解析请求路由到不同的 [StreamResolver]（纯 Kotlin）。
 *
 * - `mgtv:` 前缀频道 → MGTV 解析器（动态签名地址、会话有效期、Host 头隔离）；
 * - `cctv:cctv4k` 点播轮播 → 当前临时回退 WebView 兜底（原生 wasm 解密 trap 未闭合，不进入专用解析器）；
 * - `cctv:` 且为 cctv1–cctv17 直播 → CCTV VDN 解析器（本地鉴权、明文 HLS）；
 * - 其余频道（`cctv8k` 点播轮播、静态 IPTV 等）→ 静态解析器。
 *
 * 路由顺序固定：`mgtv:` → `cctv:` 直播（[cctvResolver]）→ fallback。
 * `cctv:cctv4k` 当前不进入 `cctv4kVodResolver`，也绝不落入负责 cctv1–cctv17 直播的 `CctvDnStreamResolver`。
 *
 * 各解析器用可注入函数与默认值，便于测试独立路由判定，同时避免 domain 层直接依赖 data/cctv 实现。
 * 「是否原生可播（`cctv1–17` 直播）」与「是否动态源」由伴生对象的纯 Kotlin 规则统一回答
 * （[isCctvNativePlayable]、[isDynamicChannel]），内部路由与界面层共用同一套规则，不依赖 data 层注入。
 * 这不改变 `CctvDnStreamResolver.isNativePlayable` 对 4K 的返回值（它只负责直播）。
 */
class RoutingStreamResolver(
    private val mgtvResolver: StreamResolver,
    private val fallbackResolver: StreamResolver = StaticStreamResolver,
    private val mgtvChannelPrefix: String = MGTV_CHANNEL_PREFIX,
    private val cctvResolver: StreamResolver? = null,
    private val cctvChannelPrefix: String = CCTV_CHANNEL_PREFIX,
    private val cctv4kVodResolver: StreamResolver? = null,
) : StreamResolver {

    override fun resolve(
        channel: Channel,
        preferredDefinition: String?,
    ): StreamResolveResult {
        return resolverFor(channel).resolve(channel, preferredDefinition)
    }

    override fun resolveWithOptions(
        channel: Channel,
        preferredDefinition: String?,
        rotateNode: Boolean,
        reusePageUrl: String?,
    ): StreamResolveResult {
        return resolverFor(channel).resolveWithOptions(channel, preferredDefinition, rotateNode, reusePageUrl)
    }

    private fun resolverFor(channel: Channel): StreamResolver = when {
        isMgtvChannel(channel) -> mgtvResolver
        isCctv4kVodChannel(channel) && cctv4kVodResolver != null &&
            isCctvNativePlayable(channel.id) -> cctv4kVodResolver
        isCctvNativeChannel(channel) && cctvResolver != null -> cctvResolver
        else -> fallbackResolver
    }

    fun isMgtvChannel(channel: Channel): Boolean = channel.id.startsWith(mgtvChannelPrefix)

    /** cctv4k 点播轮播：精确 id `cctv:cctv4k`（当前回退 WebView，不进入原生解析器）。 */
    fun isCctv4kVodChannel(channel: Channel): Boolean {
        val id = channel.id.trim()
        return id.equals("${cctvChannelPrefix}${CCTV_4K_CHANNEL_ID}", ignoreCase = true)
    }

    /** 是否原生可播：直接复用伴生对象的统一纯规则（仅 cctv1–17 直播）。 */
    fun isCctvNativeChannel(channel: Channel): Boolean = isCctvNativePlayable(channel.id)

    companion object {
        const val MGTV_CHANNEL_PREFIX: String = "mgtv:"
        const val CCTV_CHANNEL_PREFIX: String = "cctv:"
        const val CCTV_4K_CHANNEL_ID: String = "cctv4k"

        /**
         * 原生可播判定（纯 Kotlin）：`cctv:cctv1`–`cctv:cctv17` 直播返回 true；
         * `cctv:cctv4k`（原生 wasm 解密 trap，当前回退 WebView）、`cctv:cctv8k`、非 cctv、空串与 null 返回 false。
         * 忽略首尾空白与大小写。
         */
        fun isCctvNativePlayable(channelId: String?): Boolean {
            val id = channelId?.trim()?.lowercase() ?: return false
            if (!id.startsWith(CCTV_CHANNEL_PREFIX)) return false
            val key = id.removePrefix(CCTV_CHANNEL_PREFIX)
            val number = key.removePrefix("cctv").toIntOrNull() ?: return false
            return number in 1..17 && key == "cctv$number"
        }

        /** WebView 兜底判定（纯 Kotlin）：cctv 前缀中非原生可播的频道（含 cctv4k、cctv8k）返回 true。 */
        fun isCctvWebViewFallback(channelId: String?): Boolean {
            val id = channelId?.trim()?.lowercase() ?: return false
            return id.startsWith(CCTV_CHANNEL_PREFIX) && !isCctvNativePlayable(id)
        }

        /** 动态源判定（纯 Kotlin）：`mgtv:` 前缀或命中原生可播 cctv 频道返回 true，其余返回 false。 */
        fun isDynamicChannel(channelId: String?): Boolean {
            val id = channelId?.trim()?.lowercase() ?: return false
            return id.startsWith(MGTV_CHANNEL_PREFIX) || isCctvNativePlayable(id)
        }
    }
}
