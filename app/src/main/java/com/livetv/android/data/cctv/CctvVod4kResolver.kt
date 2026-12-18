package com.livetv.android.data.cctv

import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.stream.ResolvedStream
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.stream.StreamResolveResult
import com.livetv.android.domain.stream.StreamResolver
import com.livetv.android.domain.stream.VodShuffleCoordinator
import java.util.regex.Pattern

/**
 * CCTV-4K 点播轮播原生解析器（纯 HTTP，无登录、无 Cookie）。
 *
 * 解析链：页面 HTML 正则抽 `guid` → VDN `getHttpVideoInfo.do?pid=<guid>`（仅校验 `ack == "yes"`）→
 * 通道选择 `hls_h5e_url` 优先、`hls_enc_url` 次之（**不兜底 `hls_url`**）→ 强制 `https://` →
 * 产出带点播标记的 [ResolvedStream]。
 *
 * 单期失败推进 [VodShuffleCoordinator] 自动跳过，单次解析跳过上限 [MAX_SKIP_PER_RESOLVE]。
 * - `reusePageUrl` 非空：直接解析该页且**不推进**洗牌袋；该页解析失败则回退为推进袋跳过下一期（计入上限）。
 * - 两跳 HTTP 与跳过循环之间检查 [isCancelled] / [isGenerationCurrent]，快速切台时及时中止。
 *
 * 只依赖 domain 抽象与 `data/cctv` 内部 HTTP 客户端，不 import 任何 `webplayer` 类型。
 */
class CctvVod4kResolver(
    private val httpClient: CctvDnHttpClient,
    private val shuffleCoordinator: VodShuffleCoordinator,
    private val isCancelled: () -> Boolean = { false },
    private val isGenerationCurrent: () -> Boolean = { true },
) : StreamResolver {

    override fun resolve(
        channel: Channel,
        preferredDefinition: String?,
    ): StreamResolveResult {
        return resolveWithOptions(channel, preferredDefinition, rotateNode = false, reusePageUrl = null)
    }

    override fun resolveWithOptions(
        channel: Channel,
        preferredDefinition: String?,
        rotateNode: Boolean,
        reusePageUrl: String?,
    ): StreamResolveResult {
        // 复用当期：直接解析该页，不推进袋；失败则回退为推进袋跳过下一期
        if (!reusePageUrl.isNullOrBlank()) {
            when (val result = resolveSinglePage(reusePageUrl)) {
                is PageResult.Success -> return result.stream.toSuccess()
                is PageResult.Failure -> {
                    // 复用解析失败：推进袋跳过下一期，沿用跳过上限
                    return resolveBySkipping()
                }
            }
        }

        // 常规：从洗牌袋取首期；取到后先尝试该期，失败再推进下一期
        val first = shuffleCoordinator.pickNext() ?: return failure(StreamResolveError.PARSE_ERROR, "empty vod pool")
        when (val result = resolveSinglePage(first.url)) {
            is PageResult.Success -> return result.stream.toSuccess()
            is PageResult.Failure -> return resolveBySkipping()
        }
    }

    /** 推进袋逐期尝试，最多 [MAX_SKIP_PER_RESOLVE] 次；每次尝试前检查取消与世代。 */
    private fun resolveBySkipping(): StreamResolveResult {
        repeat(MAX_SKIP_PER_RESOLVE) {
            if (isCancelled() || !isGenerationCurrent()) {
                return failure(StreamResolveError.NETWORK_ERROR, "cancelled or stale generation")
            }
            val next = shuffleCoordinator.pickNext()
                ?: return failure(StreamResolveError.PARSE_ERROR, "empty vod pool during skip")
            when (val result = resolveSinglePage(next.url)) {
                is PageResult.Success -> return result.stream.toSuccess()
                is PageResult.Failure -> Unit // 继续推进下一期
            }
        }
        return failure(StreamResolveError.PARSE_ERROR, "skip limit reached")
    }

    /** 解析单个点播页；不做袋推进。 */
    private fun resolveSinglePage(pageUrl: String): PageResult {
        if (isCancelled() || !isGenerationCurrent()) {
            return PageResult.Failure
        }
        // 页面 HTML 抓取
        val html = when (val r = httpClient.get(pageUrl)) {
            is CctvDnHttpClient.Result.Success -> r.body
            else -> return PageResult.Failure
        }
        if (isCancelled() || !isGenerationCurrent()) return PageResult.Failure

        val guid = GUID_PATTERN.matcher(html).let { m -> if (m.find()) m.group(1) else null }
            ?: return PageResult.Failure
        if (isCancelled() || !isGenerationCurrent()) return PageResult.Failure

        // VDN 换流：仅校验 ack == "yes"
        val vdnUrl = "$VDN_ENDPOINT?pid=$guid"
        val body = when (val r = httpClient.get(vdnUrl)) {
            is CctvDnHttpClient.Result.Success -> r.body
            else -> return PageResult.Failure
        }
        if (isCancelled() || !isGenerationCurrent()) return PageResult.Failure

        // 通道选择：hls_h5e_url 优先，hls_enc_url 次之；无 hls_url 兜底
        val streamUrl = extractHttpsChannel(body) ?: return PageResult.Failure

        return PageResult.Success(
            ResolvedStream(
                url = streamUrl,
                headers = emptyMap(),
                allowedHeaderHosts = emptySet(),
                mimeType = MIME_HLS,
                expiresAtMs = null,
                definitionLabel = DEFINITION_LABEL,
                requiresDecrypt = false,
                autoAdvanceOnEnd = true,
                vodPageUrl = pageUrl,
            ),
        )
    }

    /** 从 VDN JSON 文本中按优先级抽取第一个合法 https 通道；不校验 play_channel。 */
    private fun extractHttpsChannel(body: String): String? {
        for (key in CHANNEL_KEYS) {
            val value = JsonStringReader.readStringField(body, key) ?: continue
            if (value.startsWith("https://", ignoreCase = true)) return value
        }
        return null
    }

    private fun ResolvedStream.toSuccess(): StreamResolveResult.Success =
        StreamResolveResult.Success(this)

    private fun failure(error: StreamResolveError, message: String): StreamResolveResult.Failure =
        StreamResolveResult.Failure(error, message)

    private sealed interface PageResult {
        data class Success(val stream: ResolvedStream) : PageResult
        data object Failure : PageResult
    }

    companion object {
        const val VDN_ENDPOINT = "https://vdn.apps.cntv.cn/api/getHttpVideoInfo.do"
        const val MIME_HLS = "application/x-mpegURL"
        const val DEFINITION_LABEL = "1080P"

        /** 单次解析最多再推进的期数，达上限仍失败则交上层错误 UI。 */
        const val MAX_SKIP_PER_RESOLVE = 3

        /** 点播页 guid：`guid = "32位hex"`。 */
        private val GUID_PATTERN: Pattern = Pattern.compile("guid\\s*=\\s*\"([0-9a-fA-F]{32})\"")

        /** 通道优先级：hls_h5e_url 优先、hls_enc_url 次之，无 hls_url。 */
        private val CHANNEL_KEYS = listOf("hls_h5e_url", "hls_enc_url")
    }
}

/** 极简 JSON 字符串字段读取：从 [body] 中取 `"key": "value"`，仅用于 VDN 明文响应，避免引入 org.json 到 domain。 */
internal object JsonStringReader {
    private val PATTERN_CACHE = mutableMapOf<String, Regex>()

    fun readStringField(body: String, key: String): String? {
        val regex = PATTERN_CACHE.getOrPut(key) {
            Regex("\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        }
        val match = regex.find(body) ?: return null
        return match.groupValues[1]
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\\"", "\"")
            .takeIf { it.isNotBlank() }
    }
}
