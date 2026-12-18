package com.livetv.android.domain.stream

import com.livetv.android.domain.model.Channel

/**
 * 按频道前缀把解析请求路由到不同的 [StreamResolver]（纯 Kotlin）。
 *
 * - `mgtv:` 前缀频道 → MGTV 解析器（动态签名地址、会话有效期、Host 头隔离）；
 * - `cctv:cctv4k` 点播轮播 → CCTV 4K 点播解析器（纯 HTTP 换流、原生 ExoPlayer）；
 * - `cctv:` 且为 cctv1–cctv17 直播 → CCTV VDN 解析器（本地鉴权、明文 HLS）；
 * - 其余频道（`cctv8k` 点播轮播、静态 IPTV 等）→ 静态解析器。
 *
 * 路由顺序固定：`mgtv:` → `cctv:cctv4k`（[cctv4kVodResolver]）→ `cctv:` 直播（[cctvResolver]）→ fallback。
 * `cctv:cctv4k` 必须优先命中 4K 点播解析器，绝不落入负责 cctv1–cctv17 直播的 `CctvDnStreamResolver`。
 *
 * 各解析器与判定用可注入函数与默认值，便于测试独立路由判定，同时避免 domain 层直接依赖 data/cctv 实现。
 * 「是否原生可播（`cctv1–17` 与 `cctv4k`）」由路由层对外统一回答（[isCctvNativePlayable] 语义扩展为含 4K），
 * 不改变 `CctvDnStreamResolver.isNativePlayable` 对 4K 的返回值（它只负责直播）。
 */
class RoutingStreamResolver(
    private val mgtvResolver: StreamResolver,
    private val fallbackResolver: StreamResolver = StaticStreamResolver,
    private val mgtvChannelPrefix: String = MGTV_CHANNEL_PREFIX,
    private val cctvResolver: StreamResolver? = null,
    private val cctvChannelPrefix: String = CCTV_CHANNEL_PREFIX,
    private val isCctvNativePlayable: (String) -> Boolean = { false },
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
        isCctv4kVodChannel(channel) && cctv4kVodResolver != null -> cctv4kVodResolver
        isCctvNativeChannel(channel) && cctvResolver != null -> cctvResolver
        else -> fallbackResolver
    }

    fun isMgtvChannel(channel: Channel): Boolean = channel.id.startsWith(mgtvChannelPrefix)

    /** cctv4k 点播轮播：精确 id `cctv:cctv4k`，优先于直播判定。 */
    fun isCctv4kVodChannel(channel: Channel): Boolean {
        val id = channel.id.trim()
        return id.equals("${cctvChannelPrefix}${CCTV_4K_CHANNEL_ID}", ignoreCase = true)
    }

    /**
     * 是否原生可播：路由层统一回答，含 cctv1–17 直播与 cctv4k 点播。
     * 4K 由 [isCctv4kVodChannel] 命中，不依赖注入的 `isCctvNativePlayable`（后者只负责直播）。
     */
    fun isCctvNativeChannel(channel: Channel): Boolean {
        val id = channel.id.trim()
        if (!id.startsWith(cctvChannelPrefix, ignoreCase = true)) return false
        if (isCctv4kVodChannel(channel)) return true
        return isCctvNativePlayable(id)
    }

    companion object {
        const val MGTV_CHANNEL_PREFIX: String = "mgtv:"
        const val CCTV_CHANNEL_PREFIX: String = "cctv:"
        const val CCTV_4K_CHANNEL_ID: String = "cctv4k"
    }
}
