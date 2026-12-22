package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodCursorPageResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeErrorPolicy
import com.livetv.android.domain.vod.VodEpisodeListParser
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import com.livetv.android.domain.vod.VodWorkSummary
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

typealias IkanbotCatalogParseResult = IkanbotCatalogPage
typealias IkanbotDetailParseResult = IkanbotDetailResult
typealias IkanbotGetResNResult = IkanbotResolveParseResult

/**
 * ikanbot 站点的纯离线解析器（A1-1）。
 *
 * 不发起网络请求、不读取系统属性或时钟，也不记录原始 HTML、Cookie 或 URL 文本。
 * 所有错误均收敛到脱敏的 [VodSiteError]；相对地址以调用方提供的基础 URL 解析后，
 * 逐条交给 [VodUrlSafetyPolicy] 校验。
 */
data class IkanbotCatalogPage(
    val works: List<VodWorkSummary>,
    val nextPageCursor: String?,
    val hasMore: Boolean,
    val skippedCardCount: Int,
    val rejectedPosterCount: Int = 0,
) {
    val items: List<VodWorkSummary>
        get() = works

    val nextCursor: String?
        get() = nextPageCursor

    fun toCursorPageResult(): VodCursorPageResult<VodWorkSummary> =
        VodCursorPageResult(items = works, nextCursor = nextPageCursor, hasMore = hasMore)
}

data class IkanbotPlayDetail(
    val videoId: String,
    val mType: Int,
    val title: String,
    val eToken: String,
) {
    val currentId: String
        get() = videoId
}

sealed interface IkanbotDetailResult {
    data class Success(val detail: IkanbotPlayDetail) : IkanbotDetailResult
    data class Failure(val error: VodSiteError) : IkanbotDetailResult
}

data class IkanbotResolveItemError(
    val itemKey: String,
    val error: VodSiteError,
)

data class IkanbotMediaKey(
    val sourceId: String,
    val episodeId: String,
)

sealed interface IkanbotResolveParseResult {
    data class Success(
        val groups: List<VodSourceGroup>,
        val itemErrors: List<IkanbotResolveItemError> = emptyList(),
        val skippedEpisodeCount: Int = 0,
        /** 当前响应的带签名/查询串媒体 URL；仅本次解析结果有效，不进入缓存键。 */
        val mediaUrls: Map<IkanbotMediaKey, String> = emptyMap(),
    ) : IkanbotResolveParseResult {
        fun mediaUrl(sourceId: String, episodeId: String): String? =
            mediaUrls[IkanbotMediaKey(sourceId, episodeId)]
        val sourcesState: com.livetv.android.domain.vod.VodAsyncSourcesState
            get() = com.livetv.android.domain.vod.VodAsyncSourcesState.Loaded(groups)

        val asyncSourcesState: com.livetv.android.domain.vod.VodAsyncSourcesState
            get() = sourcesState
    }

    data class Failure(val error: VodSiteError) : IkanbotResolveParseResult
}

data class IkanbotPlaylistParseResult(
    val segmentUrls: List<String>,
    val keyUrls: List<String>,
    val mapUrls: List<String> = emptyList(),
    val errors: List<VodSiteError> = emptyList(),
) {
    val mediaUrls: List<String>
        get() = segmentUrls

    val allUrls: List<String>
        get() = segmentUrls + keyUrls + mapUrls

    val hasRejected: Boolean
        get() = errors.isNotEmpty()
}

data class IkanbotSearchPage(
    val works: List<VodWorkSummary>,
    val skippedCardCount: Int = 0,
    val rejectedPosterCount: Int = 0,
)

sealed interface IkanbotSearchParseResult {
    data class Success(val page: IkanbotSearchPage) : IkanbotSearchParseResult
    data class Failure(val error: VodSiteError) : IkanbotSearchParseResult
}

/**
 * ikanbot 列表、播放页、`getResN` 响应与 HLS 播放列表的纯函数解析器。
 *
 * 解析器只消费网页/JSON/文本内容本身；请求头、端点、缓存、世代与网络均在后续适配器层处理。
 */
object IkanbotParser {
    private val PAGE_CURSOR_REGEX = Regex("^p-(\\d+)$", RegexOption.IGNORE_CASE)
    private val URL_SUFFIX_CURSOR_REGEX = Regex("-p-(\\d+)\\.html$", RegexOption.IGNORE_CASE)
    private val URI_ATTRIBUTE_REGEX = Regex("\\bURI\\s*=\\s*\"([^\"]*)\"")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta",
        "param", "source", "track", "wbr",
    )

    // ---------------------------------------------------------------------
    // 游标
    // ---------------------------------------------------------------------

    /**
     * 把整数页码编码为不透明游标；首页 1 返回 null，其余返回 `p-N`。
     * 列表 URL 的 `-p-N.html` 后缀只在站点内部与游标互转。
     */
    fun encodePageCursor(page: Int): String? {
        require(page >= 1) { "page must be >= 1" }
        return if (page == 1) null else "p-$page"
    }

    /** 解码游标为页码；空白与 null 代表首页。非法游标抛出 IllegalArgumentException。 */
    fun decodePageCursor(cursor: String?): Int {
        val value = cursor?.trim().orEmpty()
        if (value.isEmpty()) return 1
        PAGE_CURSOR_REGEX.matchEntire(value)?.let { match ->
            val page = match.groupValues[1].toIntOrNull()
            require(page != null && page >= 2) { "invalid page cursor: $cursor" }
            return page
        }
        URL_SUFFIX_CURSOR_REGEX.find(value)?.let { match ->
            val page = match.groupValues[1].toIntOrNull()
            require(page != null && page >= 2) { "invalid page cursor: $cursor" }
            return page
        }
        throw IllegalArgumentException("invalid page cursor: $cursor")
    }

    /** 从 URL 后缀 `-p-N.html` 提取内部游标；无分页后缀返回 null。 */
    fun pageCursorFromUrl(url: String): String? {
        val path = runCatching { URI(url) }.getOrNull()?.rawPath ?: url
        val match = URL_SUFFIX_CURSOR_REGEX.find(path) ?: return null
        val page = match.groupValues[1].toIntOrNull()?.takeIf { it >= 2 } ?: return null
        return "p-$page"
    }

    // ---------------------------------------------------------------------
    // 列表页
    // ---------------------------------------------------------------------

    fun parseCatalogPage(
        html: String,
        siteKey: String,
        categoryId: String,
        pageCursor: String?,
        baseUrl: String,
    ): IkanbotCatalogPage {
        val root = HtmlDocumentParser.parse(html)
        val cards = root.flatten().filter { node ->
            node.tag == "div" && node.hasClass("item")
        }

        val works = ArrayList<VodWorkSummary>(cards.size)
        var skippedCards = 0
        var rejectedPosters = 0

        for (card in cards) {
            val anchor = card.findFirst { it.tag == "a" && it.hasClass("item") }
            val href = anchor?.attr("href")
            val detailPath = normalizeDetailPath(href)
            if (detailPath == null) {
                skippedCards += 1
                continue
            }
            val titleNode = card.findFirst { it.tag == "p" }
            val title = normalizeText(titleNode?.text())
            if (title.isEmpty()) {
                skippedCards += 1
                continue
            }
            val videoId = detailPath.removePrefix("/play/")
            val posterNode = card.findFirst { it.tag == "img" && it.hasClass("lazy") }
            val posterRaw = posterNode?.attr("data-src")?.trim().orEmpty()
            val posterUrl = if (posterRaw.isEmpty()) {
                ""
            } else {
                val resolved = resolveAgainst(baseUrl, posterRaw)
                if (resolved != null && VodUrlSafetyPolicy.isAllowed(resolved)) {
                    resolved
                } else {
                    rejectedPosters += 1
                    ""
                }
            }
            works += VodWorkSummary(
                siteKey = siteKey,
                workId = videoId,
                categoryId = categoryId,
                title = title,
                posterUrl = posterUrl,
                detailPageUrl = detailPath,
                badgeText = "",
                subtitle = "",
            )
        }

        val nextCursor = findNextPageCursor(root)
        return IkanbotCatalogPage(
            works = works,
            nextPageCursor = nextCursor,
            hasMore = nextCursor != null,
            skippedCardCount = skippedCards,
            rejectedPosterCount = rejectedPosters,
        )
    }

    fun parseCatalog(
        html: String,
        siteKey: String,
        categoryId: String,
        pageCursor: String?,
        baseUrl: String,
    ): IkanbotCatalogPage = parseCatalogPage(html, siteKey, categoryId, pageCursor, baseUrl)

    fun parseSearchPage(
        html: String,
        baseUrl: String,
    ): IkanbotSearchParseResult {
        val root = HtmlDocumentParser.parse(html)
        val cards = root.flatten().filter { it.tag == "div" && it.hasClass("media") }
        val works = ArrayList<VodWorkSummary>(cards.size)
        val seen = HashSet<String>()
        var skipped = 0
        var rejectedPosters = 0
        for (card in cards) {
            val titleAnchor = card.findFirst { it.tag == "a" && it.hasClass("title-text") }
            val anyAnchor = titleAnchor ?: card.findFirst { it.tag == "a" }
            val detailPath = normalizeDetailPath(anyAnchor?.attr("href"))
                ?: card.findFirst { it.tag == "a" && it.hasClass("cover-link") }
                    ?.let { normalizeDetailPath(it.attr("href")) }
            if (detailPath == null) {
                skipped += 1
                continue
            }
            val workId = detailPath.removePrefix("/play/")
            if (!seen.add(workId)) {
                skipped += 1
                continue
            }
            val rawTitle = normalizeText(
                titleAnchor?.text() ?: card.findFirst { it.tag == "h5" }?.text(),
            )
            val yearMatch = Regex("(?:19|20)\\d{2}").find(rawTitle)
            val year = yearMatch?.value?.toIntOrNull()
            val title = rawTitle.replace(Regex("\\s*(?:19|20)\\d{2}\\s*$"), "").trim()
                .ifEmpty { rawTitle }
            if (title.isEmpty()) {
                skipped += 1
                continue
            }
            val meta = card.findFirst { it.tag == "span" && it.hasClass("small") }
                ?.text().orEmpty().trim()
            val area = meta.split(Regex("\\s+")).firstOrNull()?.takeIf { it.isNotBlank() }
            val posterNode = card.findFirst { it.tag == "img" }
            val posterRaw = posterNode?.attr("data-src") ?: posterNode?.attr("src")
            val posterUrl = posterRaw
                ?.let { resolveAgainst(baseUrl, it) }
                ?.takeIf { VodUrlSafetyPolicy.isAllowed(it) }
                .orEmpty()
                .also { if (it.isEmpty() && !posterRaw.isNullOrBlank()) rejectedPosters += 1 }
            works += VodWorkSummary(
                siteKey = IkanbotSiteProfile.SITE_KEY,
                workId = workId,
                categoryId = "search",
                title = title,
                posterUrl = posterUrl,
                detailPageUrl = baseUrl.trimEnd('/') + detailPath,
                year = year,
                area = area,
            )
        }
        return IkanbotSearchParseResult.Success(
            IkanbotSearchPage(
                works = works,
                skippedCardCount = skipped,
                rejectedPosterCount = rejectedPosters,
            ),
        )
    }

    fun parseCatalogPage(
        html: String,
        siteKey: String,
        categoryId: String,
        baseUrl: String,
    ): IkanbotCatalogPage = parseCatalogPage(html, siteKey, categoryId, null, baseUrl)

    fun parseCategoryPage(
        html: String,
        siteKey: String,
        categoryId: String,
        pageCursor: String?,
        baseUrl: String,
    ): IkanbotCatalogPage = parseCatalogPage(html, siteKey, categoryId, pageCursor, baseUrl)

    fun parseCategoryPage(
        html: String,
        siteKey: String,
        categoryId: String,
        baseUrl: String,
    ): IkanbotCatalogPage = parseCatalogPage(html, siteKey, categoryId, null, baseUrl)

    // ---------------------------------------------------------------------
    // 播放页
    // ---------------------------------------------------------------------

    fun parsePlayDetail(html: String, requestedVideoId: String): IkanbotDetailResult {
        if (!IkanbotSiteProfile.isValidVideoId(requestedVideoId)) {
            return IkanbotDetailResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "videoId"),
            )
        }
        val root = HtmlDocumentParser.parse(html)
        val nodesById = root.flatten().filter { it.attr("id") != null }

        fun field(id: String): String? =
            nodesById.firstOrNull { it.attr("id") == id }?.let { node ->
                if (node.tag == "input") node.attr("value")?.trim()
                else normalizeText(node.text()).ifEmpty { null }
            }

        val currentId = field("current_id")
        if (currentId.isNullOrBlank() || currentId != requestedVideoId) {
            return IkanbotDetailResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "current_id"),
            )
        }

        val mTypeRaw = field("mtype")
        val mType = mTypeRaw?.toIntOrNull()?.takeIf { it == 1 || it == 2 }
            ?: return IkanbotDetailResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "mtype"),
            )

        val title = field("article_title")
            ?: return IkanbotDetailResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "article_title"),
            )

        val eToken = field("e_token")
            ?: return IkanbotDetailResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "e_token"),
            )

        return IkanbotDetailResult.Success(
            IkanbotPlayDetail(
                videoId = currentId,
                mType = mType,
                title = title,
                eToken = eToken,
            ),
        )
    }

    fun parsePlayPage(html: String, requestedVideoId: String): IkanbotDetailResult =
        parsePlayDetail(html, requestedVideoId)

    fun parseDetail(html: String, requestedVideoId: String): IkanbotDetailResult =
        parsePlayDetail(html, requestedVideoId)

    // ---------------------------------------------------------------------
    // getResN 响应
    // ---------------------------------------------------------------------

    fun parseGetResN(
        json: String,
        requestedVideoId: String,
        siteKey: String,
        baseUrl: String,
    ): IkanbotResolveParseResult {
        if (!IkanbotSiteProfile.isValidVideoId(requestedVideoId)) {
            return IkanbotResolveParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "videoId"),
            )
        }
        val root = try {
            JSONObject(json)
        } catch (_: Exception) {
            return IkanbotResolveParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "body"),
            )
        }

        val state = parseInteger(root.opt("state"))
        if (state != 1) {
            return IkanbotResolveParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "state"),
            )
        }

        val data = root.optJSONObject("data")
        val list = data?.optJSONArray("list")
            ?: return IkanbotResolveParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "data.list"),
            )

        val groups = ArrayList<VodSourceGroup>(list.length())
        val itemErrors = ArrayList<IkanbotResolveItemError>()
        val seenSourceIds = HashSet<String>()
        val mediaUrls = LinkedHashMap<IkanbotMediaKey, String>()
        var skippedEpisodeCount = 0

        for (index in 0 until list.length()) {
            val item = list.optJSONObject(index)
            if (item == null) {
                itemErrors += IkanbotResolveItemError(
                    itemKey = "list-item",
                    error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "data.list"),
                )
                continue
            }

            val siteId = rawString(item.opt("siteId"))?.trim().orEmpty()
            val videoId = rawString(item.opt("id"))?.trim().orEmpty()
            val itemKey = "$siteId:$videoId"
            if (siteId.isEmpty()) {
                itemErrors += IkanbotResolveItemError(
                    itemKey = itemKey,
                    error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "siteId"),
                )
                continue
            }
            if (videoId.isEmpty()) {
                itemErrors += IkanbotResolveItemError(
                    itemKey = itemKey,
                    error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "id"),
                )
                continue
            }

            val resDataRaw = item.opt("resData") as? String
            if (resDataRaw == null) {
                itemErrors += IkanbotResolveItemError(
                    itemKey = itemKey,
                    error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "resData"),
                )
                continue
            }
            val nested = try {
                JSONArray(resDataRaw)
            } catch (_: Exception) {
                itemErrors += IkanbotResolveItemError(
                    itemKey = itemKey,
                    error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "resData"),
                )
                continue
            }
            if (nested.length() == 0) {
                itemErrors += IkanbotResolveItemError(
                    itemKey = itemKey,
                    error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "resData"),
                )
                continue
            }

            for (nestedIndex in 0 until nested.length()) {
                val sourceEntry = nested.optJSONObject(nestedIndex)
                if (sourceEntry == null) {
                    itemErrors += IkanbotResolveItemError(
                        itemKey = itemKey,
                        error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "resData"),
                    )
                    continue
                }

                val rawFlag = rawString(sourceEntry.opt("flag"))?.trim().orEmpty()
                if (rawFlag.isEmpty()) {
                    itemErrors += IkanbotResolveItemError(
                        itemKey = itemKey,
                        error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "flag"),
                    )
                    continue
                }
                val providerId = normalizeProviderId(rawFlag)
                if (providerId.isEmpty()) {
                    itemErrors += IkanbotResolveItemError(
                        itemKey = itemKey,
                        error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "flag"),
                    )
                    continue
                }

                val urlRaw = rawString(sourceEntry.opt("url"))
                if (urlRaw == null) {
                    itemErrors += IkanbotResolveItemError(
                        itemKey = itemKey,
                        error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "url"),
                    )
                    continue
                }
                val baseSourceId = "$siteId:$videoId:$providerId"
                val normalizedUrlText = normalizeResDataUrls(urlRaw, baseUrl)
                val parsed = VodEpisodeListParser.parse(normalizedUrlText)
                val outcome = VodEpisodeListParser.applyPolicy(
                    parsed,
                    VodEpisodeErrorPolicy.DEGRADE_SKIP,
                )
                val candidateEntries = outcome.entries.filter { isM3u8Candidate(it.url) }
                val nonM3u8Count = outcome.entries.size - candidateEntries.size
                skippedEpisodeCount += outcome.skippedCount + nonM3u8Count

                // sourceId 不取先到先得，也不依赖列表下标；使用规范化后的分集地址锚定，
                // 保证条目重排、同批其他条目增删不会改变同一来源的身份。
                val sourceAnchor = candidateEntries
                    .map { stableEpisodeId(it.url) }
                    .distinct()
                    .sorted()
                    .joinToString("\n")
                    .ifEmpty { normalizedUrlText }
                val sourceId = "$baseSourceId:${sourceDigest(sourceAnchor)}"
                if (!seenSourceIds.add(sourceId)) {
                    itemErrors += IkanbotResolveItemError(
                        itemKey = itemKey,
                        error = VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "sourceId"),
                    )
                    continue
                }

                val playPagePath = "/play/$requestedVideoId"
                val episodes = candidateEntries.map { entry ->
                    val episodeId = stableEpisodeId(entry.url)
                    mediaUrls[IkanbotMediaKey(sourceId, episodeId)] = entry.url
                    VodEpisode(
                        title = entry.title,
                        ref = com.livetv.android.domain.vod.VodEpisodeRef(
                            siteKey = siteKey,
                            workId = requestedVideoId,
                            sourceId = sourceId,
                            episodeId = episodeId,
                            playPageUrl = playPagePath,
                            providerId = providerId,
                        ),
                    )
                }

                val sourceSkipped = outcome.skippedCount + nonM3u8Count
                val sourceAvailability = when {
                    episodes.isEmpty() -> VodSourceAvailability.UNAVAILABLE
                    sourceSkipped > 0 -> VodSourceAvailability.DEGRADED
                    else -> VodSourceAvailability.AVAILABLE
                }
                groups += VodSourceGroup(
                    sourceId = sourceId,
                    providerId = providerId,
                    displayName = rawFlag,
                    availability = sourceAvailability,
                    episodes = episodes,
                )
            }
        }

        return IkanbotResolveParseResult.Success(
            groups = groups,
            itemErrors = itemErrors,
            skippedEpisodeCount = skippedEpisodeCount,
            mediaUrls = mediaUrls,
        )
    }

    fun parseResolveApi(
        json: String,
        requestedVideoId: String,
        siteKey: String,
        baseUrl: String,
    ): IkanbotResolveParseResult = parseGetResN(json, requestedVideoId, siteKey, baseUrl)

    fun parseResolve(
        json: String,
        requestedVideoId: String,
        siteKey: String,
        baseUrl: String,
    ): IkanbotResolveParseResult = parseGetResN(json, requestedVideoId, siteKey, baseUrl)

    // ---------------------------------------------------------------------
    // HLS 播放列表
    // ---------------------------------------------------------------------

    fun parsePlaylist(playlistText: String, finalPlaylistUrl: String): IkanbotPlaylistParseResult {
        val segments = ArrayList<String>()
        val keys = ArrayList<String>()
        val maps = ArrayList<String>()
        val errors = ArrayList<VodSiteError>()

        fun accept(rawUri: String, target: ArrayList<String>) {
            val uri = rawUri.trim()
            if (uri.isEmpty()) return
            val resolved = resolveAgainst(finalPlaylistUrl, uri)
            if (resolved == null || !VodUrlSafetyPolicy.isAllowed(resolved)) {
                errors += VodSiteError.TlsOrSafetyReject("playlist URI rejected")
                return
            }
            if (resolved !in target) target += resolved
        }

        for (rawLine in playlistText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-KEY", ignoreCase = true) -> {
                    val match = URI_ATTRIBUTE_REGEX.find(line)
                    if (match != null) accept(match.groupValues[1], keys)
                }
                line.startsWith("#EXT-X-MAP", ignoreCase = true) -> {
                    val match = URI_ATTRIBUTE_REGEX.find(line)
                    if (match != null) accept(match.groupValues[1], maps)
                }
                line.startsWith("#") -> Unit
                else -> accept(line, segments)
            }
        }

        return IkanbotPlaylistParseResult(
            segmentUrls = segments,
            keyUrls = keys,
            mapUrls = maps,
            errors = errors,
        )
    }

    /** 播放列表解析别名。 */
    fun parseM3u8(playlistText: String, finalPlaylistUrl: String): IkanbotPlaylistParseResult =
        parsePlaylist(playlistText, finalPlaylistUrl)

    // ---------------------------------------------------------------------
    // 内部工具
    // ---------------------------------------------------------------------

    private fun normalizeDetailPath(href: String?): String? {
        val raw = href?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (uri.scheme != null || uri.host != null) return null
        val path = uri.path ?: return null
        if (!path.startsWith("/play/")) return null
        val rest = path.removePrefix("/play/")
        if (rest.isEmpty() || '/' in rest || rest == "." || rest == "..") return null
        return "/play/$rest"
    }

    private fun findNextPageCursor(root: HtmlNode): String? {
        val anchors = root.flatten().filter { it.tag == "a" }
        val nextAnchor = anchors.firstOrNull { anchor ->
            val text = normalizeText(anchor.text())
            val rel = anchor.attr("rel")?.lowercase(Locale.US).orEmpty()
            val id = anchor.attr("id")?.lowercase(Locale.US).orEmpty()
            val cls = anchor.attr("class")?.lowercase(Locale.US).orEmpty()
            text.contains("下一页") || text.contains("下页") || text.equals("next", ignoreCase = true) ||
                rel == "next" || id == "next" || "next" in cls.split(WHITESPACE_REGEX)
        }
        val href = nextAnchor?.attr("href") ?: return null
        return pageCursorFromUrl(href) ?: run {
            // Also accept an explicit `p-N` cursor or absolute URL ending in `-p-N.html`.
            val trimmed = href.trim()
            if (PAGE_CURSOR_REGEX.matches(trimmed)) trimmed.lowercase(Locale.US) else null
        }
    }

    private fun normalizeResDataUrls(raw: String, baseUrl: String): String {
        if (raw.isEmpty()) return raw
        val segments = splitPreservingEmpty(raw)
        return segments.joinToString("#") { segment ->
            val dollar = segment.indexOf('$')
            if (dollar < 0) {
                segment
            } else {
                val address = segment.substring(dollar + 1).trim()
                if (address.isEmpty()) {
                    segment
                } else {
                    val resolved = resolveAgainst(baseUrl, address)
                    segment.substring(0, dollar + 1) + (resolved ?: address)
                }
            }
        }
    }

    private fun splitPreservingEmpty(text: String): List<String> {
        val result = ArrayList<String>()
        var start = 0
        for (index in text.indices) {
            if (text[index] == '#') {
                result += text.substring(start, index)
                start = index + 1
            }
        }
        result += text.substring(start)
        return result
    }

    private fun splitWhitespaceCollapsePreserving(text: String): List<String> = listOf(text)

    private fun normalizeProviderId(raw: String): String =
        raw.trim().lowercase(Locale.US).replace(WHITESPACE_REGEX, "-").trim('-')

    private fun isM3u8Candidate(url: String): Boolean {
        val path = runCatching { URI(url).rawPath }.getOrNull() ?: return false
        return path.endsWith(".m3u8", ignoreCase = true)
    }

    private fun sourceDigest(rawUrl: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawUrl.trim().toByteArray(Charsets.UTF_8))
        return buildString(16) {
            for (index in 0 until 8) {
                val byte = digest[index].toInt() and 0xFF
                append(HEX_DIGITS[byte ushr 4])
                append(HEX_DIGITS[byte and 0x0F])
            }
        }
    }

    private const val HEX_DIGITS = "0123456789abcdef"

    private fun stableEpisodeId(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull()
            ?: return url.substringBefore('?').substringBefore('#')
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        val host = uri.host?.lowercase(Locale.US).orEmpty()
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.rawPath.orEmpty()
        return "$scheme://$host$portPart$path"
    }

    private fun resolveAgainst(baseUrl: String, reference: String): String? {
        val base = runCatching { URI(baseUrl) }.getOrNull() ?: return null
        val ref = runCatching { URI(reference) }.getOrNull() ?: return null
        return runCatching { base.resolve(ref).toString() }.getOrNull()
    }

    private fun parseInteger(value: Any?): Int? = when (value) {
        null, JSONObject.NULL -> null
        is Number -> value.toDouble().let { number ->
            if (number == number.toInt().toDouble()) number.toInt() else null
        }
        is String -> value.trim().toIntOrNull()
        else -> null
    }

    private fun rawString(value: Any?): String? = when (value) {
        null, JSONObject.NULL -> null
        is String -> value
        is Number -> value.toString()
        else -> null
    }

    private fun normalizeText(raw: String?): String =
        decodeHtmlEntities(raw.orEmpty()).replace(WHITESPACE_REGEX, " ").trim()

    private fun decodeHtmlEntities(value: String): String {
        if ('&' !in value) return value
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val amp = value.indexOf('&', index)
            if (amp < 0) {
                out.append(value, index, value.length)
                break
            }
            out.append(value, index, amp)
            val semi = value.indexOf(';', amp + 1)
            if (semi < 0 || semi - amp > 12) {
                out.append('&')
                index = amp + 1
                continue
            }
            val entity = value.substring(amp + 1, semi)
            val decoded = when {
                entity.equals("amp", ignoreCase = true) -> '&'
                entity.equals("lt", ignoreCase = true) -> '<'
                entity.equals("gt", ignoreCase = true) -> '>'
                entity.equals("quot", ignoreCase = true) -> '"'
                entity.equals("apos", ignoreCase = true) -> '\''
                entity.startsWith("#x", ignoreCase = true) ->
                    entity.substring(2).toIntOrNull(16)?.toChar()
                entity.startsWith("#") -> entity.substring(1).toIntOrNull()?.toChar()
                else -> null
            }
            if (decoded == null) {
                out.append('&')
                index = amp + 1
            } else {
                out.append(decoded)
                index = semi + 1
            }
        }
        return out.toString()
    }

    // ---------------------------------------------------------------------
    // 轻量 HTML 树解析（仅离线解析，不执行脚本，不依赖第三方库）
    // ---------------------------------------------------------------------

    private data class HtmlNode(
        val tag: String,
        val attrs: Map<String, String>,
        val parent: HtmlNode?,
        val start: Int,
        var contentStart: Int,
        var contentEnd: Int,
        val children: MutableList<HtmlNode> = ArrayList(),
        val ownRawText: MutableList<String> = ArrayList(),
    ) {
        fun attr(name: String): String? = attrs[name.lowercase(Locale.US)]

        fun hasClass(className: String): Boolean {
            val cls = attr("class")?.lowercase(Locale.US) ?: return false
            return className.lowercase(Locale.US) in cls.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        }

        fun text(): String {
            val out = StringBuilder()
            fun append(node: HtmlNode) {
                node.ownRawText.forEach { out.append(it) }
                node.children.forEach(::append)
            }
            append(this)
            return out.toString()
        }

        fun flatten(): List<HtmlNode> {
            val result = ArrayList<HtmlNode>()
            fun visit(node: HtmlNode) {
                result += node
                node.children.forEach(::visit)
            }
            visit(this)
            return result
        }

        fun findFirst(predicate: (HtmlNode) -> Boolean): HtmlNode? {
            if (predicate(this)) return this
            for (child in children) {
                child.findFirst(predicate)?.let { return it }
            }
            return null
        }
    }

    private data class HtmlTagToken(
        val tag: String,
        val attrs: Map<String, String>,
        val closing: Boolean,
        val selfClosing: Boolean,
        val start: Int,
        val end: Int,
    )

    private object HtmlDocumentParser {
        fun parse(html: String): HtmlNode {
            val root = HtmlNode(
                tag = "#document",
                attrs = emptyMap(),
                parent = null,
                start = 0,
                contentStart = 0,
                contentEnd = html.length,
            )
            val stack = ArrayList<HtmlNode>()
            stack += root
            var lastTokenEnd = 0
            val tokens = scanTags(html)
            for (token in tokens) {
                if (token.start > lastTokenEnd) {
                    val text = html.substring(lastTokenEnd, token.start)
                    stack.last().ownRawText += text
                }
                if (token.closing) {
                    val closingIndex = stack.indexOfLast { it.tag == token.tag }
                    if (closingIndex > 0) {
                        while (stack.size - 1 > closingIndex) {
                            val node = stack.removeAt(stack.lastIndex)
                            node.contentEnd = token.start
                        }
                        val node = stack.removeAt(stack.lastIndex)
                        node.contentEnd = token.start
                    }
                } else {
                    val parent = stack.last()
                    val node = HtmlNode(
                        tag = token.tag,
                        attrs = token.attrs,
                        parent = parent,
                        start = token.start,
                        contentStart = token.end,
                        contentEnd = token.end,
                    )
                    parent.children += node
                    if (!token.selfClosing && token.tag !in VOID_TAGS) {
                        stack += node
                    } else {
                        node.contentEnd = token.end
                    }
                }
                lastTokenEnd = token.end
            }
            if (lastTokenEnd < html.length) {
                stack.last().ownRawText += html.substring(lastTokenEnd)
            }
            while (stack.size > 1) {
                val node = stack.removeAt(stack.lastIndex)
                node.contentEnd = html.length
            }
            root.contentEnd = html.length
            return root
        }

        private fun scanTags(html: String): List<HtmlTagToken> {
            val tokens = ArrayList<HtmlTagToken>()
            var i = 0
            while (i < html.length) {
                val lt = html.indexOf('<', i)
                if (lt < 0) break
                if (html.startsWith("<!--", lt)) {
                    val end = html.indexOf("-->", lt + 4)
                    i = if (end < 0) html.length else end + 3
                    continue
                }
                if (html.startsWith("<![CDATA[", lt)) {
                    val end = html.indexOf("]]>", lt + 9)
                    i = if (end < 0) html.length else end + 3
                    continue
                }
                if (html.startsWith("<!", lt) || html.startsWith("<?", lt)) {
                    val end = html.indexOf('>', lt + 2)
                    i = if (end < 0) html.length else end + 1
                    continue
                }
                val closing = lt + 1 < html.length && html[lt + 1] == '/'
                var p = lt + if (closing) 2 else 1
                if (p >= html.length || !html[p].isLetter()) {
                    i = lt + 1
                    continue
                }
                val nameStart = p
                while (p < html.length && (html[p].isLetterOrDigit() || html[p] == ':' || html[p] == '-' || html[p] == '_')) {
                    p += 1
                }
                val name = html.substring(nameStart, p).lowercase(Locale.US)
                if (closing) {
                    val gt = html.indexOf('>', p)
                    if (gt < 0) break
                    tokens += HtmlTagToken(name, emptyMap(), closing = true, selfClosing = false, start = lt, end = gt + 1)
                    i = gt + 1
                    continue
                }
                var quote: Char? = null
                var qPos = p
                var gt = -1
                while (qPos < html.length) {
                    val c = html[qPos]
                    if (quote != null) {
                        if (c == quote) quote = null
                    } else if (c == '"' || c == '\'') {
                        quote = c
                    } else if (c == '>') {
                        gt = qPos
                        break
                    }
                    qPos += 1
                }
                if (gt < 0) break
                val rawAttrs = html.substring(p, gt)
                val selfClosing = rawAttrs.trimEnd().endsWith("/")
                tokens += HtmlTagToken(
                    tag = name,
                    attrs = parseAttributes(rawAttrs),
                    closing = false,
                    selfClosing = selfClosing,
                    start = lt,
                    end = gt + 1,
                )
                i = gt + 1
            }
            return tokens
        }

        private fun parseAttributes(raw: String): Map<String, String> {
            val attrs = LinkedHashMap<String, String>()
            var i = 0
            while (i < raw.length) {
                while (i < raw.length && (raw[i].isWhitespace() || raw[i] == '/')) i += 1
                if (i >= raw.length) break
                val nameStart = i
                while (i < raw.length && !raw[i].isWhitespace() && raw[i] != '=') i += 1
                val name = raw.substring(nameStart, i).trim().lowercase(Locale.US)
                if (name.isEmpty()) {
                    i += 1
                    continue
                }
                while (i < raw.length && raw[i].isWhitespace()) i += 1
                if (i < raw.length && raw[i] == '=') {
                    i += 1
                    while (i < raw.length && raw[i].isWhitespace()) i += 1
                    val value: String
                    if (i < raw.length && (raw[i] == '"' || raw[i] == '\'')) {
                        val quote = raw[i]
                        i += 1
                        val valueStart = i
                        val end = raw.indexOf(quote, i)
                        if (end < 0) {
                            value = raw.substring(valueStart)
                            i = raw.length
                        } else {
                            value = raw.substring(valueStart, end)
                            i = end + 1
                        }
                    } else {
                        val valueStart = i
                        while (i < raw.length && !raw[i].isWhitespace()) i += 1
                        value = raw.substring(valueStart, i)
                    }
                    attrs.putIfAbsent(name, decodeHtmlEntitiesStatic(value))
                } else {
                    attrs.putIfAbsent(name, "")
                }
            }
            return attrs
        }
    }

    private fun decodeHtmlEntitiesStatic(value: String): String {
        if ('&' !in value) return value
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val amp = value.indexOf('&', index)
            if (amp < 0) {
                out.append(value, index, value.length)
                break
            }
            out.append(value, index, amp)
            val semi = value.indexOf(';', amp + 1)
            if (semi < 0 || semi - amp > 12) {
                out.append('&')
                index = amp + 1
                continue
            }
            val entity = value.substring(amp + 1, semi)
            val decoded = when {
                entity.equals("amp", ignoreCase = true) -> '&'
                entity.equals("lt", ignoreCase = true) -> '<'
                entity.equals("gt", ignoreCase = true) -> '>'
                entity.equals("quot", ignoreCase = true) -> '"'
                entity.equals("apos", ignoreCase = true) -> '\''
                entity.startsWith("#x", ignoreCase = true) ->
                    entity.substring(2).toIntOrNull(16)?.toChar()
                entity.startsWith("#") -> entity.substring(1).toIntOrNull()?.toChar()
                else -> null
            }
            if (decoded == null) {
                out.append('&')
                index = amp + 1
            } else {
                out.append(decoded)
                index = semi + 1
            }
        }
        return out.toString()
    }
}
