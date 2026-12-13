package com.livetv.android.domain.stream

import com.livetv.android.domain.model.Channel

/**
 * 按频道前缀把解析请求路由到不同的 [StreamResolver]（纯 Kotlin）。
 *
 * - `mgtv:` 前缀频道 → MGTV 解析器（动态签名地址、会话有效期、Host 头隔离）；
 * - `cctv:` 且为 cctv1–cctv17 直播 → CCTV VDN 解析器（本地鉴权、明文 HLS）；
 * - 其余频道（`cctv4k` / `cctv8k` 点播轮播、静态 IPTV 等）→ 静态解析器，行为与改造前一致。
 *
 * `cctvResolver` / `isCctvNativePlayable` 用可注入函数与默认值，便于测试独立路由判定，
 * 同时避免 domain 层直接依赖 data/cctv 实现。
 */
class RoutingStreamResolver(
    private val mgtvResolver: StreamResolver,
    private val fallbackResolver: StreamResolver = StaticStreamResolver,
    private val mgtvChannelPrefix: String = MGTV_CHANNEL_PREFIX,
    private val cctvResolver: StreamResolver? = null,
    private val cctvChannelPrefix: String = CCTV_CHANNEL_PREFIX,
    private val isCctvNativePlayable: (String) -> Boolean = { false },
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
    ): StreamResolveResult {
        return resolverFor(channel).resolveWithOptions(channel, preferredDefinition, rotateNode)
    }

    private fun resolverFor(channel: Channel): StreamResolver = when {
        isMgtvChannel(channel) -> mgtvResolver
        isCctvNativeChannel(channel) && cctvResolver != null -> cctvResolver
        else -> fallbackResolver
    }

    fun isMgtvChannel(channel: Channel): Boolean = channel.id.startsWith(mgtvChannelPrefix)

    fun isCctvNativeChannel(channel: Channel): Boolean {
        val id = channel.id.trim()
        return id.startsWith(cctvChannelPrefix, ignoreCase = true) && isCctvNativePlayable(id)
    }

    companion object {
        const val MGTV_CHANNEL_PREFIX: String = "mgtv:"
        const val CCTV_CHANNEL_PREFIX: String = "cctv:"
    }
}
