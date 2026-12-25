package com.livetv.android.data.vod

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.domain.vod.UrlSafetyState
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLineCandidate
import com.livetv.android.domain.vod.VodResolveResult
import com.livetv.android.domain.vod.VodResolvedSession
import com.livetv.android.domain.vod.VodSourceAdapter
import com.livetv.android.domain.vod.XingfanParser
import org.json.JSONArray
import org.json.JSONObject

/**
 * xingfan.cc 播放源适配器（方案 B V1，P5-2A-1）。
 *
 * 链路：播放页定位 URL → GET HTML → 提取 zanpiancms_player 聚合 id → GET hub/resolve →
 * `org.json` 解包 lines[] → [XingfanParser] 过滤选线 → [VodResolveResult]。
 *
 * `org.json` 解包严格留在本文件（data/vod），领域层只接收已解包的纯模型。挑战页与
 * HTML 假 200 一律拒绝，日志不输出完整 URL/Header，不把解析接口头盲传到分片域。
 */
class XingfanSourceAdapter(
    private val fetcher: XingfanHttpFetcher = XingfanPinnedHttpFetcher(),
    private val logSink: LogSink = NoOpLogSink,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    /** 服务端无显式过期字段时登记的保守短 TTL（毫秒，由调用方按参数权威表传入）。 */
    private val fallbackTtlMs: Long = XingfanSourceAdapter.DEFAULT_FALLBACK_TTL_MS,
) : VodSourceAdapter {

    override val siteKey: String = XingfanSiteProfile.SITE_KEY

    override fun resolve(ref: VodEpisodeRef): VodResolveResult {
        val pageUrl = ref.playPageUrl
        if (pageUrl.isNullOrBlank()) {
            return VodResolveResult.Failure(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "empty play page",
                detailCode = "contract_mismatch",
            )
        }
        if (ref.providerId.isBlank()) {
            return VodResolveResult.Failure(
                StreamResolveError.PARSE_ERROR,
                "providerId missing",
                detailCode = "contract_mismatch",
            )
        }
        val page = when (val fetched = safeGet(pageUrl)) {
            is FetchResult.Failure -> return fetched.toResolveFailure("play page fetch")
            is FetchResult.Response -> fetched.response
        }
        failureFromResponse(page, "play page")?.let { return it }
        val aggregateId = XingfanParser.parseAggregateId(page.body)
            ?: return VodResolveResult.Failure(
                StreamResolveError.PARSE_ERROR,
                "missing aggregate id",
                detailCode = "contract_mismatch",
            )

        val resolveUrl = XingfanSiteProfile.RESOLVE_ENDPOINT + "?id=" + encodeQueryParam(aggregateId)
        val resolved = when (val fetched = safeGet(resolveUrl)) {
            is FetchResult.Failure -> return fetched.toResolveFailure("resolve fetch")
            is FetchResult.Response -> fetched.response
        }
        failureFromResponse(resolved, "resolve")?.let { return it }
        val entries = parseResolveLines(resolved.body)
            ?: return VodResolveResult.Failure(
                StreamResolveError.PARSE_ERROR,
                "resolve json invalid",
                detailCode = "contract_mismatch",
            )

        val candidates = XingfanParser.selectLines(entries)
        if (candidates.isEmpty()) {
            return VodResolveResult.Failure(
                StreamResolveError.UNSUPPORTED_SOURCE,
                "no direct line",
                detailCode = "empty_source",
            )
        }
        val expiresAtMs = parseExpiresAtMs(resolved.body) ?: (clockMs() + fallbackTtlMs)
        return VodResolveResult.Success(
            VodResolvedSession(
                episodeRef = ref,
                candidates = candidates,
                expiresAtMs = expiresAtMs,
                resolvedAtMs = clockMs(),
            ),
        )
    }

    /**
     * 解包 hub/resolve 响应里的 lines[]；任一线路条目畸形则跳过该条，整体 JSON 非法返回 null。
     * 真实 hub 响应的 lines 嵌在 episode 对象内（`{"ok":true,"episode":{"lines":[...]}}`）；
     * 顶层 lines 作为旧版/合成 fixture 的兼容回退，两者都没有时返回 null。
     */
    internal fun parseResolveLines(json: String): List<XingfanParser.XingfanLineEntry>? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val episode = root.optJSONObject("episode")
        val array: JSONArray = episode?.optJSONArray("lines")
            ?: root.optJSONArray("lines")
            ?: return null
        val out = ArrayList<XingfanParser.XingfanLineEntry>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val url = item.optString("url").orEmpty()
            val cleanUrl = item.optString("cleanUrl").orEmpty()
            val groupCode = item.optString("groupCode").orEmpty()
            // 签名只依据 resolve 响应显式字段判定。组名不作签名依据：样本内 bfzym3u8 组
            // 就是可直连的非签名线路，按组名匹配会误杀合法线路。
            val signed = item.optBoolean("signed", false) ||
                item.optBoolean("viaJsonParser", false)
            out.add(
                XingfanParser.XingfanLineEntry(
                    url = url,
                    cleanUrl = cleanUrl,
                    smartUrl = item.optString("smartUrl").orEmpty(),
                    priority = item.optInt("priority", 0),
                    skipCleaner = item.optBoolean("skipCleaner", false),
                    groupCode = groupCode,
                    signed = signed,
                ),
            )
        }
        return out
    }

    /** 服务端显式过期字段优先（expireAt/expiresAt/expiresIn）；先顶层后 episode 内层；无则 null 走保守 TTL。 */
    internal fun parseExpiresAtMs(json: String): Long? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val now = clockMs()
        for (obj in listOf(root, root.optJSONObject("episode"))) {
            if (obj == null) continue
            obj.optLong("expireAt", -1L).takeIf { it > 0L }?.let { return it }
            obj.optLong("expiresAt", -1L).takeIf { it > 0L }?.let { return it }
            obj.optLong("expiresIn", -1L).takeIf { it > 0L }?.let { return now + it * 1000L }
        }
        return null
    }

    private sealed interface FetchResult {
        data class Response(val response: XingfanHttpResult) : FetchResult
        data class Failure(
            val error: StreamResolveError,
            val detailCode: String,
            val message: String,
        ) : FetchResult
    }

    /** 每次调用返回局部结果，不写入实例字段，实例可被并发解析复用。 */
    private fun safeGet(url: String): FetchResult = try {
        FetchResult.Response(fetcher.get(url))
    } catch (e: XingfanBodyTooLargeException) {
        logSink.w(TAG) { "source response too large" }
        FetchResult.Failure(StreamResolveError.PARSE_ERROR, "body_too_large", "source response too large")
    } catch (e: XingfanControlRejectedException) {
        FetchResult.Failure(StreamResolveError.HTTP_FORBIDDEN, "safety_rejected", "source request rejected")
    } catch (e: java.net.SocketTimeoutException) {
        FetchResult.Failure(StreamResolveError.NETWORK_ERROR, "timeout", "source request timeout")
    } catch (e: java.io.IOException) {
        FetchResult.Failure(StreamResolveError.NETWORK_ERROR, "network_error", "source network failure")
    } catch (e: Exception) {
        FetchResult.Failure(StreamResolveError.PARSE_ERROR, "parse_error", "source parse failure")
    }

    private fun FetchResult.Failure.toResolveFailure(message: String): VodResolveResult.Failure =
        VodResolveResult.Failure(
            error = error,
            message = message,
            detailCode = detailCode,
        )

    /** 非 2xx 与挑战页统一归一；2xx 正常响应返回 null。 */
    private fun failureFromResponse(
        response: XingfanHttpResult,
        label: String,
    ): VodResolveResult.Failure? {
        val challenge = isChallenge(response)
        if (response.status in 200..299 && !challenge) return null
        val status = response.status
        val (error, detail, message) = when {
            challenge -> Triple(
                StreamResolveError.HTTP_FORBIDDEN,
                "safety_rejected",
                "$label blocked",
            )
            status == 401 -> Triple(
                StreamResolveError.AUTH_UNAVAILABLE,
                "auth_unavailable",
                "$label unauthorized",
            )
            status == 403 -> Triple(StreamResolveError.HTTP_FORBIDDEN, "http_forbidden", "$label blocked")
            status == 404 -> Triple(StreamResolveError.HTTP_NOT_FOUND, "http_not_found", "$label not found")
            status == 429 -> Triple(
                StreamResolveError.HTTP_RATE_LIMITED,
                "http_429",
                "$label rate limited",
            )
            status in 500..599 -> Triple(StreamResolveError.NETWORK_ERROR, "http_5xx", "$label server error")
            else -> Triple(StreamResolveError.NETWORK_ERROR, "http_error", "$label rejected")
        }
        return VodResolveResult.Failure(
            error = error,
            message = message,
            httpCode = status.takeIf { it in 100..599 },
            detailCode = detail,
        )
    }

    private fun isChallenge(result: XingfanHttpResult): Boolean {
        val mitigated = result.headers.entries.firstOrNull {
            it.key.equals("cf-mitigated", ignoreCase = true)
        }?.value.orEmpty()
        return mitigated.equals("challenge", ignoreCase = true) ||
            result.body.contains("Just a moment", ignoreCase = true)
    }

    companion object {
        const val DEFAULT_FALLBACK_TTL_MS: Long = 60_000L
        private val TAG = LogTag.HTTP
    }
}
