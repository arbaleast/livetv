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
            return VodResolveResult.Failure(StreamResolveError.UNSUPPORTED_SOURCE, "empty play page")
        }
        if (ref.providerId.isBlank()) {
            return VodResolveResult.Failure(StreamResolveError.PARSE_ERROR, "providerId missing")
        }
        val page = safeGet(pageUrl) ?: return VodResolveResult.Failure(lastError, "play page fetch")
        if (page.status !in 200..299 || isChallenge(page)) {
            return VodResolveResult.Failure(StreamResolveError.HTTP_FORBIDDEN, "play page blocked")
        }
        val aggregateId = XingfanParser.parseAggregateId(page.body)
            ?: return VodResolveResult.Failure(StreamResolveError.PARSE_ERROR, "missing aggregate id")

        val resolveUrl = XingfanSiteProfile.RESOLVE_ENDPOINT + "?id=" + encodeQueryParam(aggregateId)
        val resolved = safeGet(resolveUrl)
            ?: return VodResolveResult.Failure(lastError, "resolve fetch")
        if (resolved.status !in 200..299 || isChallenge(resolved)) {
            return VodResolveResult.Failure(StreamResolveError.HTTP_FORBIDDEN, "resolve blocked")
        }
        val entries = parseResolveLines(resolved.body)
            ?: return VodResolveResult.Failure(StreamResolveError.PARSE_ERROR, "resolve json invalid")

        val candidates = XingfanParser.selectLines(entries)
        if (candidates.isEmpty()) {
            return VodResolveResult.Failure(StreamResolveError.UNSUPPORTED_SOURCE, "no direct line")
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

    private var lastError: StreamResolveError = StreamResolveError.NETWORK_ERROR

    private fun safeGet(url: String): XingfanHttpResult? = try {
        fetcher.get(url)
    } catch (e: XingfanBodyTooLargeException) {
        lastError = StreamResolveError.HTTP_RATE_LIMITED
        logSink.w(TAG) { "source response too large" }
        null
    } catch (e: XingfanControlRejectedException) {
        lastError = StreamResolveError.HTTP_FORBIDDEN
        null
    } catch (e: java.net.SocketTimeoutException) {
        lastError = StreamResolveError.NETWORK_ERROR
        null
    } catch (e: java.io.IOException) {
        lastError = StreamResolveError.NETWORK_ERROR
        null
    } catch (e: Exception) {
        lastError = StreamResolveError.PARSE_ERROR
        null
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
