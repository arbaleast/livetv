package com.livetv.android.domain.vod

import com.livetv.android.domain.stream.StreamResolveError

/**
 * VOD 方案 B 的通用领域协议（P1 冻结稿）。
 *
 * 本文件纯 Kotlin，零 `android.*` / `androidx.*` / `org.json` 依赖，可在 JVM 单测直接执行。
 * 只保留通用字段，不写入任何特定站点的私有字段；聚合 ID 的提取与映射属于适配器内部实现。
 */

/** 媒体地址的安全校验结论。 */
enum class UrlSafetyState { VALIDATED_HTTPS, REJECTED }

/**
 * 一集的稳定引用。
 *
 * 既有五个字段保持原位置以兼容既有调用与续播定位；`providerId` 带默认值追加在末尾，
 * `playPageUrl` 为可空：非空时只允许单集播放页 URL，`null` 表示该来源没有单集播放页，
 * 由 `resolvePlayback(ref)` 重取详情或解析接口；禁止写入 `.m3u8` 或签名 URL。
 */
data class VodEpisodeRef(
    val siteKey: String,
    val workId: String,
    val sourceId: String,
    val episodeId: String,
    val playPageUrl: String?,
    val providerId: String = "",
)

/** 一条候选播放线路。只有 `VALIDATED_HTTPS` 的候选会进入播放会话。 */
data class VodLineCandidate(
    val url: String,
    val priority: Int,
    val headers: Map<String, String> = emptyMap(),
    val allowedHeaderHosts: Set<String> = emptySet(),
    val mimeType: String? = null,
    val urlSafety: UrlSafetyState,
    val providerKey: String = "",
)

/** 一次解析得到的会话快照。候选线路与有效期均为瞬态，不落盘。 */
data class VodResolvedSession(
    val episodeRef: VodEpisodeRef,
    val candidates: List<VodLineCandidate>,
    val expiresAtMs: Long? = null,
    val resolvedAtMs: Long,
)

/** 解析结果。错误类型沿用直播的七类 [StreamResolveError]，不另建枚举。 */
sealed interface VodResolveResult {
    data class Success(val session: VodResolvedSession) : VodResolveResult
    /**
     * 解析失败。[httpCode] 为控制面真实响应码（无响应时为 null），[detailCode] 为
     * C 阶段归因码，二者只用于诊断，不携带 URL、查询串、Token 或上游正文。
     */
    data class Failure(
        val error: StreamResolveError,
        val message: String = "",
        val httpCode: Int? = null,
        val detailCode: String? = null,
    ) : VodResolveResult
}

/**
 * 无状态的站点适配器：只做一次纯解析，不带缓存状态。
 * 具体站点的聚合 ID 提取、清洗取舍与线路字段映射在此实现。
 */
interface VodSourceAdapter {
    val siteKey: String
    fun resolve(ref: VodEpisodeRef): VodResolveResult
    fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult = resolve(ref)
}

/**
 * 带缓存的解析委托。
 *
 * `forceRefresh = false` 读取现有缓存；`true` 主动失效并覆盖对应缓存键，
 * 保证播放期 401/403/410 重解析不会命中刚失败的旧缓存。
 *
 * 说明：Kotlin 的 `fun interface` 不允许抽象方法带默认值，故以普通接口提供
 * 单参数便捷重载 [resolve] 表达「默认非强制刷新」的契约语义；无状态适配器
 * [VodSourceAdapter] 仍是 `interface`，实现方各自注入。
 */
interface VodSourceResolver {
    fun resolve(ref: VodEpisodeRef, forceRefresh: Boolean): VodResolveResult

    /** 等价于 `resolve(ref, forceRefresh = false)`。 */
    fun resolve(ref: VodEpisodeRef): VodResolveResult = resolve(ref, false)

    /** 带缓存命中元数据的解析入口；默认实现透传 [resolve] 且标记未命中缓存。 */
    fun resolveWithMeta(ref: VodEpisodeRef, forceRefresh: Boolean = false): Pair<VodResolveResult, Boolean> =
        resolve(ref, forceRefresh) to false
}

/** 将站点内部 key 映射为面向 UI / 缓存诊断的脱敏来源展示名（纯领域规则）。 */
fun readableVodSourceDisplayName(siteKey: String): String = when (siteKey.trim().lowercase()) {
    "ikanbot" -> "优选线路"
    "ncat22" -> "高速线路"
    "xingfan" -> "星帆线路"
    "xifang" -> "稀饭线路"
    "jisuzhuiju" -> "极速线路"
    "lxyy" -> "洛雪线路"
    else -> "其他来源"
}
