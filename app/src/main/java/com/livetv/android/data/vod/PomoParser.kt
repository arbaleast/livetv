package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeEntry
import com.livetv.android.domain.vod.VodEpisodeEntryError
import com.livetv.android.domain.vod.VodEpisodeErrorPolicy
import com.livetv.android.domain.vod.VodEpisodeListParser
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodMatchCandidate
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import com.livetv.android.domain.vod.VodWorkSummary
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** 栏目页解析结果。 */
data class PomoCatalogPage(
    val works: List<VodWorkSummary>,
    val nextPageCursor: String? = null,
    val hasMore: Boolean = false,
    val skippedCardCount: Int = 0,
    val rejectedPosterCount: Int = 0,
)

sealed interface PomoCatalogParseResult {
    data class Success(val page: PomoCatalogPage) : PomoCatalogParseResult
    data class Failure(val error: VodSiteError) : PomoCatalogParseResult
}

data class PomoSearchPage(
    val works: List<VodWorkSummary>,
    val skippedCardCount: Int = 0,
    val rejectedPosterCount: Int = 0,
)

sealed interface PomoSearchParseResult {
    data class Success(val page: PomoSearchPage) : PomoSearchParseResult
    data class Failure(val error: VodSiteError) : PomoSearchParseResult
}

/** 详情页基础元数据；此对象永远不包含聚合来源、播放引用或直链。 */
data class PomoDetailMetadata(
    val workId: String,
    val title: String,
    val posterUrl: String,
    val synopsis: String,
    val year: Int?,
    val area: String?,
    val genres: List<String>,
    val stillUrls: List<String> = emptyList(),
    val netdiskLinks: List<String> = emptyList(),
)

sealed interface PomoDetailParseResult {
    data class Success(val metadata: PomoDetailMetadata) : PomoDetailParseResult
    data class Failure(val error: VodSiteError) : PomoDetailParseResult
}

/** 聚合搜索条目与降级计数；条目只带展示元数据，不携带播放地址。 */
data class PomoAutoSearchPage(
    val entries: List<PomoAggregateCandidate>,
    val rejectedEntryCount: Int = 0,
    val rejectedPosterCount: Int = 0,
)

sealed interface PomoAutoSearchParseResult {
    data class Success(val page: PomoAutoSearchPage) : PomoAutoSearchParseResult
    data class Failure(val error: VodSiteError) : PomoAutoSearchParseResult
}

/** 单个聚合来源的二次详情结果，附带仅内存使用的直链索引（不影响 `VodEpisodeRef`）。 */
data class PomoSourceContent(
    val sourceName: String,
    val recordId: String,
    val providerId: String,
    val groups: List<VodSourceGroup>,
    val directMediaByEpisode: Map<String, String> = emptyMap(),
    val error: VodSiteError? = null,
    val skippedEpisodeCount: Int = 0,
)

data class PomoAutoDetailPage(
    val sources: List<PomoSourceContent>,
    val rejectedSourceCount: Int = 0,
)

sealed interface PomoAutoDetailParseResult {
    data class Success(val page: PomoAutoDetailPage) : PomoAutoDetailParseResult
    data class Failure(val error: VodSiteError) : PomoAutoDetailParseResult
}

/** 静态播放页中可直接读取的非执行内联状态。 */
data class PomoPlaybackPage(
    val gid: String,
    val hasDbContent: Boolean,
    val inlineMediaUrl: String?,
    val requiresAggregateSources: Boolean,
)

sealed interface PomoPlaybackParseResult {
    data class Success(val page: PomoPlaybackPage) : PomoPlaybackParseResult
    data class Failure(val error: VodSiteError) : PomoPlaybackParseResult
}

/** 聚合来源引用中携带的稳定字段；用于 A3 的 `fengbao` 重取二次详情。 */
data class PomoSourceHandle(
    val providerId: String,
    val sourceName: String,
    val recordId: String,
    val routeKey: String,
)

/**
 * pomo 页面与聚合接口解析器（纯离线、无 JS 执行）。
 *
 * 解析器只使用静态 HTML 与 JSON；不执行 `<script>`、不访问 WebView、不调用
 * 第三方 parse API。脏集数交由公共 `VodEpisodeListParser` 处理，缺集不补造。
 */
object PomoParser {

    const val DIRECT_MEDIA_KEY_SEPARATOR: Char = '|'

    fun parseCatalogPage(
        html: String,
        categoryId: String,
        baseUrl: String = PomoSiteProfile.BASE_URL,
        currentCursor: String? = null,
    ): PomoCatalogParseResult {
        if (!PomoSiteProfile.isKnownCategory(categoryId)) {
            return PomoCatalogParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "category"),
            )
        }
        val currentPage = try {
            PomoSiteProfile.decodePageCursor(currentCursor)
        } catch (_: IllegalArgumentException) {
            return PomoCatalogParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "pageCursor"),
            )
        }

        val document = HtmlDocumentParser.parse(html)
        val works = mutableListOf<VodWorkSummary>()
        val seenWorkIds = mutableSetOf<String>()
        var skipped = 0
        var rejectedPosters = 0

        document.elements("a").forEach { anchor ->
            val detailPath = PomoSiteProfile.parseDetailPath(anchor.attr("href"))
            if (detailPath == null) return@forEach
            val workId = detailPath.substringAfterLast('/')
            if (!seenWorkIds.add(workId)) {
                skipped += 1
                return@forEach
            }

            val image = anchor.firstDescendant("img")
            val title = collapseWhitespace(
                anchor.attr("title")
                    ?: image?.attr("alt")
                    ?: image?.attr("title")
                    ?: anchor.readableText(),
            )
            if (title.isEmpty()) {
                seenWorkIds.remove(workId)
                skipped += 1
                return@forEach
            }

            val rawPoster = image?.let { firstNonBlank(it.attr("data-original"), it.attr("data-src"), it.attr("src")) }
                ?: firstNonBlank(anchor.attr("data-poster"), anchor.attr("data-original"))
            val posterUrl = if (rawPoster.isNullOrBlank()) {
                ""
            } else {
                val resolved = resolveUrl(baseUrl, rawPoster)
                if (resolved != null && VodUrlSafetyPolicy.isAllowed(resolved)) {
                    resolved
                } else {
                    rejectedPosters += 1
                    ""
                }
            }

            works += VodWorkSummary(
                siteKey = PomoSiteProfile.SITE_KEY,
                workId = workId,
                categoryId = categoryId,
                title = title,
                posterUrl = posterUrl,
                detailPageUrl = baseUrl.trimEnd('/') + detailPath,
            )
        }

        val nextCursor = document.elements("a")
            .mapNotNull { anchor -> PomoSiteProfile.parseCatalogPageCursor(anchor.attr("href"), categoryId) }
            .mapNotNull { it.toIntOrNull() }
            .filter { it > currentPage }
            .minOrNull()
            ?.toString()

        return PomoCatalogParseResult.Success(
            PomoCatalogPage(
                works = works,
                nextPageCursor = nextCursor,
                hasMore = nextCursor != null,
                skippedCardCount = skipped,
                rejectedPosterCount = rejectedPosters,
            ),
        )
    }

    fun parseSearchPage(
        html: String,
        baseUrl: String = PomoSiteProfile.BASE_URL,
    ): PomoSearchParseResult {
        val document = HtmlDocumentParser.parse(html)
        val works = mutableListOf<VodWorkSummary>()
        val seenWorkIds = mutableSetOf<String>()
        var skipped = 0
        var rejectedPosters = 0
        document.elements("a").forEach { anchor ->
            val detailPath = PomoSiteProfile.parseDetailPath(anchor.attr("href"))
            if (detailPath == null) return@forEach
            val workId = detailPath.substringAfterLast('/')
            if (!seenWorkIds.add(workId)) {
                skipped += 1
                return@forEach
            }
            val image = anchor.firstDescendant("img")
            val heading = anchor.firstDescendant("h3")
            val title = collapseWhitespace(
                heading?.readableText()
                    ?: anchor.attr("title")
                    ?: image?.attr("alt")
                    ?: image?.attr("title")
                    ?: anchor.readableText(),
            )
            if (title.isEmpty()) {
                seenWorkIds.remove(workId)
                skipped += 1
                return@forEach
            }
            val rawPoster = image?.let {
                firstNonBlank(it.attr("data-original"), it.attr("data-src"), it.attr("src"))
            } ?: firstNonBlank(anchor.attr("data-poster"), anchor.attr("data-original"))
            val posterUrl = if (rawPoster.isNullOrBlank()) {
                ""
            } else {
                val resolved = resolveUrl(baseUrl, rawPoster)
                if (resolved != null && VodUrlSafetyPolicy.isAllowed(resolved)) {
                    resolved
                } else {
                    rejectedPosters += 1
                    ""
                }
            }
            works += VodWorkSummary(
                siteKey = PomoSiteProfile.SITE_KEY,
                workId = workId,
                categoryId = "search",
                title = title,
                posterUrl = posterUrl,
                detailPageUrl = baseUrl.trimEnd('/') + detailPath,
            )
        }
        return PomoSearchParseResult.Success(
            PomoSearchPage(
                works = works,
                skippedCardCount = skipped,
                rejectedPosterCount = rejectedPosters,
            ),
        )
    }

    fun parseDetailPage(
        html: String,
        requestedGid: String,
        baseUrl: String = PomoSiteProfile.BASE_URL,
    ): PomoDetailParseResult {
        if (!PomoSiteProfile.isValidId(requestedGid)) {
            return PomoDetailParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "gid"),
            )
        }
        val document = HtmlDocumentParser.parse(html)
        val titleNode = document.elements("h2").firstOrNull { it.hasClass("x-dbjs-title") }
        val title = collapseWhitespace(titleNode?.readableText().orEmpty())
        if (title.isEmpty()) {
            return PomoDetailParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "title"),
            )
        }

        val metaTexts = document.elements()
            .filter { it.hasClass("x-dbjs-meta") }
            .map { it.readableText() }
        val combinedMeta = metaTexts.joinToString("\n")
        val year = extractMeta(combinedMeta, "年份")
            ?.let { Regex("(?:19|20)\\d{2}").find(it)?.value?.toIntOrNull() }
        val area = extractMeta(combinedMeta, "地区")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val genres = parseGenres(extractMeta(combinedMeta, "类型"))

        val posterNode = document.elements("meta")
            .firstOrNull { it.attr("property").equals("og:image", ignoreCase = true) || it.attr("name").equals("og:image", ignoreCase = true) }
            ?.attr("content")
            ?: document.elements("img").firstOrNull { it.hasClass("x-dbjs-cover") || it.hasClass("poster") || it.hasClass("cover") }
                ?.let { firstNonBlank(it.attr("data-original"), it.attr("data-src"), it.attr("src")) }
        val posterUrl = posterNode
            ?.let { resolveUrl(baseUrl, it) }
            ?.takeIf { VodUrlSafetyPolicy.isAllowed(it) }
            .orEmpty()

        val synopsisNode = document.elements().firstOrNull { node ->
            node.hasAnyClass(
                "x-dbjs-desc",
                "x-dbjs-intro",
                "x-dbjs-synopsis",
                "x-dbjs-content",
                "dbjs-desc",
            )
        }
        val synopsis = collapseWhitespace(synopsisNode?.readableText().orEmpty())

        val stillUrls = document.elements("img")
            .mapNotNull { image ->
                val raw = firstNonBlank(image.attr("data-original"), image.attr("data-src"), image.attr("src"))
                raw?.let { resolveUrl(baseUrl, it) }?.takeIf { VodUrlSafetyPolicy.isAllowed(it) }
            }
            .distinct()
            .toList()

        val netdiskLinks = document.elements("a")
            .mapNotNull { anchor ->
                val href = anchor.attr("href")?.trim().orEmpty()
                val text = collapseWhitespace(anchor.readableText())
                when {
                    PomoSiteProfile.isNetdiskLink(href) -> href
                    PomoSiteProfile.isNetdiskLink(text) -> href.ifEmpty { text }
                    else -> null
                }
            }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()

        return PomoDetailParseResult.Success(
            PomoDetailMetadata(
                workId = requestedGid,
                title = title,
                posterUrl = posterUrl,
                synopsis = synopsis,
                year = year,
                area = area,
                genres = genres,
                stillUrls = stillUrls,
                netdiskLinks = netdiskLinks,
            ),
        )
    }

    fun parseAutoSearch(json: String): PomoAutoSearchParseResult {
        val root = try {
            JSONObject(json)
        } catch (_: Exception) {
            return PomoAutoSearchParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "json"),
            )
        }
        root.errorOrNull()?.let { return PomoAutoSearchParseResult.Failure(it) }

        val entries = mutableListOf<PomoAggregateCandidate>()
        val seen = mutableSetOf<String>()
        var rejectedEntries = 0
        var rejectedPosters = 0

        fun addCandidate(obj: JSONObject, sourceHint: String?) {
            val displayTitle = firstString(obj, "name", "title", "vod_name", "showname", "show_name")
            val recordId = firstString(obj, "id", "vod_id", "vodId", "video_id", "record_id")
            if (displayTitle.isNullOrBlank() || recordId.isNullOrBlank()) {
                rejectedEntries += 1
                return
            }
            val sourceName = sourceHint?.takeIf { it.isNotBlank() }
                ?: firstString(obj, "site", "source", "provider", "provider_id", "source_name")
                ?: "unknown"
            val providerId = PomoSiteProfile.normalizeProvider(sourceName)
                ?: sourceName.trim().lowercase(Locale.US)
            val key = "$sourceName\u0000$recordId"
            if (!seen.add(key)) return

            val rawPoster = firstString(obj, "pic", "poster", "cover", "image", "img")
            val poster = rawPoster?.let {
                resolveUrl(PomoSiteProfile.BASE_URL, it)?.takeIf { url -> VodUrlSafetyPolicy.isAllowed(url) }
            }
            if (!rawPoster.isNullOrBlank() && poster == null) rejectedPosters += 1

            entries += PomoAggregateCandidate(
                sourceName = sourceName,
                sourceRecordId = recordId,
                providerId = providerId,
                display = VodMatchCandidate(
                    title = displayTitle.trim(),
                    year = firstYear(obj, "year", "vod_year", "pub_year", "release_year"),
                    area = firstString(obj, "area", "region", "country")?.trim()?.takeIf { it.isNotBlank() },
                    genres = parseGenres(firstStringAny(obj, "type", "types", "genre", "genres", "class")),
                    posterUrl = poster,
                ),
            )
        }

        fun collect(node: Any?, sourceHint: String?, depth: Int) {
            if (depth > 4 || node == null) return
            when (node) {
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        collect(node.opt(i), sourceHint, depth + 1)
                    }
                }
                is JSONObject -> {
                    val currentSource = firstString(node, "site", "source", "provider", "provider_id", "source_name")
                        ?: sourceHint
                    if (looksLikeSearchCandidate(node)) {
                        addCandidate(node, currentSource)
                        return
                    }
                    val nested = listOf(
                        "items", "list", "data", "results", "videos", "entries",
                        "routes", "sources",
                    )
                    var traversed = false
                    nested.forEach { key ->
                        val array = node.optJSONArray(key)
                        if (array != null) {
                            traversed = true
                            val childHint = if (key == "routes" || key == "sources") currentSource else currentSource
                            for (i in 0 until array.length()) {
                                collect(array.opt(i), childHint, depth + 1)
                            }
                        }
                    }
                    if (!traversed && nested.any { node.optJSONObject(it) != null }) {
                        nested.forEach { key ->
                            node.optJSONObject(key)?.let { child ->
                                val childSource = firstString(child, "site", "source", "provider", "provider_id", "source_name")
                                    ?: currentSource
                                collect(child, childSource, depth + 1)
                            }
                        }
                    }
                    // 某些响应把来源名作为对象键，值直接是候选数组。
                    if (!traversed) {
                        val keys = node.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            if (key in setOf("site", "source", "provider", "provider_id", "source_name", "name", "title")) continue
                            val array = node.optJSONArray(key) ?: continue
                            for (i in 0 until array.length()) {
                                collect(array.opt(i), key, depth + 1)
                            }
                        }
                    }
                }
            }
        }

        val data = root.opt("data") ?: root
        collect(data, null, 0)
        return PomoAutoSearchParseResult.Success(
            PomoAutoSearchPage(
                entries = entries,
                rejectedEntryCount = rejectedEntries,
                rejectedPosterCount = rejectedPosters,
            ),
        )
    }

    fun parseAutoDetail(
        json: String,
        workId: String,
        requestedSource: String? = null,
        requestedId: String? = null,
    ): PomoAutoDetailParseResult {
        if (!PomoSiteProfile.isValidId(workId)) {
            return PomoAutoDetailParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "workId"),
            )
        }
        val root = try {
            JSONObject(json)
        } catch (_: Exception) {
            return PomoAutoDetailParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "json"),
            )
        }
        root.errorOrNull()?.let { return PomoAutoDetailParseResult.Failure(it) }

        val data = root.opt("data") ?: root
        val shells = sourceShells(data)
        if (shells.isEmpty()) {
            return PomoAutoDetailParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "sources"),
            )
        }

        val sources = mutableListOf<PomoSourceContent>()
        var rejectedSources = 0
        shells.forEach { shell ->
            val sourceName = firstString(shell, "site", "source", "provider", "provider_id", "source_name")
                ?: requestedSource?.trim()?.takeIf { it.isNotEmpty() }
                ?: firstString(shell, "name", "display_name")
                ?: ""
            val recordId = firstString(shell, "id", "record_id", "vod_id", "vodId")
                ?: requestedId?.trim()?.takeIf { it.isNotEmpty() }
            val providerId = PomoSiteProfile.normalizeProvider(sourceName)
                ?: PomoSiteProfile.normalizeProvider(firstString(shell, "provider_id", "provider"))
                ?: PomoSiteProfile.normalizeProvider(requestedSource)
            if (sourceName.isBlank() || recordId.isNullOrBlank() || providerId == null) {
                rejectedSources += 1
                return@forEach
            }

            val routeArray = firstArray(shell, "routes", "lines", "play_list", "episode_list")
            val routes = routeArray?.let { array ->
                (0 until array.length()).mapNotNull { array.optJSONObject(it) }
            } ?: listOf(shell)

            val groups = mutableListOf<VodSourceGroup>()
            val directMedia = mutableMapOf<String, String>()
            val seenSourceIds = mutableSetOf<String>()
            var skippedEpisodes = 0
            var routeErrors = 0

            routes.forEach routeLoop@ { route ->
                val routeDisplay = firstString(route, "name", "title", "line_name", "display_name")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: PomoSiteProfile.providerDisplayName(providerId)
                val routeKey = stableRouteKey(route, providerId, recordId, routeDisplay)
                val sourceId = sourceId(providerId, sourceName, recordId, routeKey)
                if (!seenSourceIds.add(sourceId)) return@routeLoop

                val episodeResult = extractEpisodes(route, routeDisplay)
                skippedEpisodes += episodeResult.skippedCount
                if (episodeResult.skippedCount > 0) routeErrors += 1

                val episodes = mutableListOf<VodEpisode>()
                episodeResult.entries.forEach entryLoop@ { entry ->
                    val title = entry.title.trim()
                    val url = entry.url.trim()
                    if (title.isEmpty() || !VodUrlSafetyPolicy.isAllowed(url)) {
                        skippedEpisodes += 1
                        return@entryLoop
                    }

                    val playPageUrl: String? = when (providerId) {
                        PomoSiteProfile.PROVIDER_FENGBAO -> null
                        PomoSiteProfile.PROVIDER_XIGUA -> {
                            val normalized = normalizePlaybackPage(url, PomoSiteProfile.BASE_URL)
                            if (normalized != null && PomoSiteProfile.isNonSignedPlaybackPageUrl(normalized)) {
                                normalized
                            } else {
                                skippedEpisodes += 1
                                return@entryLoop
                            }
                        }
                        else -> ""
                    }

                    if (providerId == PomoSiteProfile.PROVIDER_FENGBAO) {
                        if (!PomoSiteProfile.isDirectHlsUrl(url)) {
                            skippedEpisodes += 1
                            return@entryLoop
                        }
                    }

                    val episodeId = stableEpisodeId(
                        explicitId = (entry as? PomoEntryWithId)?.explicitId,
                        title = title,
                        url = url,
                    )
                    val ref = VodEpisodeRef(
                        siteKey = PomoSiteProfile.SITE_KEY,
                        workId = workId,
                        sourceId = sourceId,
                        episodeId = episodeId,
                        playPageUrl = playPageUrl,
                        providerId = providerId,
                    )
                    if (providerId == PomoSiteProfile.PROVIDER_FENGBAO) {
                        directMedia[mediaKey(sourceId, episodeId)] = url
                    }
                    episodes += VodEpisode(title = title, ref = ref)
                }

                val availability = when {
                    providerId == PomoSiteProfile.PROVIDER_TIANTANG -> VodSourceAvailability.UNAVAILABLE
                    providerId == PomoSiteProfile.PROVIDER_FEIFAN -> VodSourceAvailability.UNVERIFIED
                    episodes.isEmpty() -> VodSourceAvailability.UNAVAILABLE
                    skippedEpisodes > 0 || routeErrors > 0 -> VodSourceAvailability.DEGRADED
                    else -> VodSourceAvailability.AVAILABLE
                }
                val groupEpisodes = if (providerId == PomoSiteProfile.PROVIDER_TIANTANG ||
                    providerId == PomoSiteProfile.PROVIDER_FEIFAN
                ) {
                    emptyList()
                } else {
                    episodes
                }
                groups += VodSourceGroup(
                    sourceId = sourceId,
                    providerId = providerId,
                    displayName = routeDisplay,
                    availability = availability,
                    episodes = groupEpisodes,
                )
            }

            val sourceError = when {
                providerId == PomoSiteProfile.PROVIDER_TIANTANG -> VodSiteError.GeoOrRoleBlocked
                groups.isEmpty() -> VodSiteError.EmptyPlayableSources
                groups.none { it.availability == VodSourceAvailability.AVAILABLE || it.availability == VodSourceAvailability.DEGRADED } ->
                    VodSiteError.EmptyPlayableSources
                else -> null
            }
            sources += PomoSourceContent(
                sourceName = sourceName,
                recordId = recordId,
                providerId = providerId,
                groups = groups,
                directMediaByEpisode = directMedia,
                error = sourceError,
                skippedEpisodeCount = skippedEpisodes,
            )
        }

        if (sources.isEmpty()) {
            return PomoAutoDetailParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "sources"),
            )
        }
        return PomoAutoDetailParseResult.Success(
            PomoAutoDetailPage(sources = sources, rejectedSourceCount = rejectedSources),
        )
    }

    /**
     * 读取静态播放页。只做字符串/正则提取，绝不执行页面脚本；`hasDbContent = false`
     * 时标记需要二级聚合来源，而不是把占位内容当成可播流。
     */
    fun parsePlaybackPage(html: String, gid: String): PomoPlaybackParseResult {
        if (!PomoSiteProfile.isValidId(gid)) {
            return PomoPlaybackParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.PLAYBACK_PAGE, "gid"),
            )
        }
        val lower = html.lowercase(Locale.US)
        if (containsGeoBlockText(lower)) {
            return PomoPlaybackParseResult.Failure(VodSiteError.GeoOrRoleBlocked)
        }
        val hasDbContent = !Regex("hasDbContent[\"']?\\s*(?:=|:)\\s*false", RegexOption.IGNORE_CASE)
            .containsMatchIn(html)
        val decoded = html
            .replace("\\/", "/")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u003A", ":", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("\\u0026", "&", ignoreCase = true)

        val rawUrls = Regex("https?://[^\\s\"'<>\\\\]+?\\.m3u8(?:\\?[^\\s\"'<>\\\\]*)?")
            .findAll(decoded)
            .map { it.value.trim().trimEnd(')', ';', ',') }
            .toList()
        val allowed = rawUrls.filter { VodUrlSafetyPolicy.isAllowed(it) }
        val inline = allowed.firstOrNull()
        if (inline != null) {
            return PomoPlaybackParseResult.Success(
                PomoPlaybackPage(
                    gid = gid,
                    hasDbContent = hasDbContent,
                    inlineMediaUrl = inline,
                    requiresAggregateSources = !hasDbContent,
                ),
            )
        }
        if (rawUrls.isNotEmpty()) {
            return PomoPlaybackParseResult.Failure(
                VodSiteError.TlsOrSafetyReject("playback media rejected"),
            )
        }
        if (!hasDbContent) {
            return PomoPlaybackParseResult.Success(
                PomoPlaybackPage(
                    gid = gid,
                    hasDbContent = false,
                    inlineMediaUrl = null,
                    requiresAggregateSources = true,
                ),
            )
        }
        return PomoPlaybackParseResult.Failure(
            VodSiteError.ContractMismatch(VodRequestStage.PLAYBACK_PAGE, "mediaUrl"),
        )
    }

    fun sourceId(
        providerId: String,
        sourceName: String,
        recordId: String,
        routeKey: String,
    ): String = listOf(
        "v1",
        encodeComponent(providerId),
        encodeComponent(sourceName),
        encodeComponent(recordId),
        encodeComponent(routeKey),
    ).joinToString("|")

    fun parseSourceId(raw: String?): PomoSourceHandle? {
        val parts = raw?.split('|') ?: return null
        if (parts.size != 5 || parts[0] != "v1") return null
        return try {
            val providerId = URLDecoder.decode(parts[1], Charsets.UTF_8.name())
            val sourceName = URLDecoder.decode(parts[2], Charsets.UTF_8.name())
            val recordId = URLDecoder.decode(parts[3], Charsets.UTF_8.name())
            val routeKey = URLDecoder.decode(parts[4], Charsets.UTF_8.name())
            if (providerId.isBlank() || sourceName.isBlank() || recordId.isBlank() || routeKey.isBlank()) {
                null
            } else {
                PomoSourceHandle(providerId, sourceName, recordId, routeKey)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun mediaKey(sourceId: String, episodeId: String): String =
        "$sourceId$DIRECT_MEDIA_KEY_SEPARATOR$episodeId"

    private sealed interface EpisodeEntry {
        val title: String
        val url: String
    }

    private data class PlainEpisodeEntry(
        override val title: String,
        override val url: String,
    ) : EpisodeEntry

    private data class PomoEntryWithId(
        override val title: String,
        override val url: String,
        val explicitId: String?,
    ) : EpisodeEntry

    private data class EpisodeExtraction(
        val entries: List<EpisodeEntry>,
        val skippedCount: Int,
    )

    private fun extractEpisodes(route: JSONObject, routeDisplay: String): EpisodeExtraction {
        val array = firstArray(route, "episodes", "items", "list", "episode_list", "episodes_list")
        if (array != null) {
            val entries = mutableListOf<EpisodeEntry>()
            var skipped = 0
            for (i in 0 until array.length()) {
                val episode = array.optJSONObject(i)
                if (episode == null) {
                    skipped += 1
                    continue
                }
                val title = firstString(episode, "name", "title", "episode_name", "episodeName")
                    ?.trim()
                    .orEmpty()
                val url = firstString(episode, "url", "play_url", "playUrl", "href", "link")
                    ?.trim()
                    .orEmpty()
                if (title.isEmpty() || url.isEmpty() || !VodUrlSafetyPolicy.isAllowed(url)) {
                    skipped += 1
                    continue
                }
                entries += PomoEntryWithId(
                    title = title,
                    url = url,
                    explicitId = firstString(episode, "id", "episode_id", "episodeId", "eid")?.trim(),
                )
            }
            return EpisodeExtraction(entries, skipped)
        }

        val rawPlayUrl = firstString(route, "play_url", "playUrl")
        if (!rawPlayUrl.isNullOrBlank()) {
            val parsed = VodEpisodeListParser.parse(rawPlayUrl, VodEpisodeErrorPolicy.DEGRADE_SKIP)
            return EpisodeExtraction(
                entries = parsed.entries.map { PomoEntryWithId(it.title, it.url, null) },
                skippedCount = parsed.skippedCount,
            )
        }

        val singleUrl = firstString(route, "url", "link", "href")
        if (!singleUrl.isNullOrBlank()) {
            return if (VodUrlSafetyPolicy.isAllowed(singleUrl)) {
                EpisodeExtraction(listOf(PlainEpisodeEntry(routeDisplay, singleUrl)), 0)
            } else {
                EpisodeExtraction(emptyList(), 1)
            }
        }
        return EpisodeExtraction(emptyList(), 0)
    }

    private fun stableRouteKey(
        route: JSONObject,
        providerId: String,
        recordId: String,
        display: String,
    ): String {
        val explicit = firstString(route, "route_id", "line_id", "flag", "key", "id")
        if (!explicit.isNullOrBlank()) return sanitizeStable(explicit)
        val signature = buildString {
            append(providerId)
            append('|')
            append(recordId)
            append('|')
            append(display)
            append('|')
            val episodeArray = firstArray(route, "episodes", "items", "list", "episode_list", "episodes_list")
            if (episodeArray != null) {
                val parts = mutableListOf<String>()
                for (i in 0 until episodeArray.length()) {
                    val item = episodeArray.optJSONObject(i) ?: continue
                    parts += (firstString(item, "id", "episode_id", "name", "title") ?: "") + "@" +
                        (firstString(item, "url", "play_url", "playUrl", "href", "link") ?: "").substringBefore('?')
                }
                append(parts.sorted().joinToString(";"))
            } else {
                append(firstString(route, "play_url", "playUrl", "url", "link", "href").orEmpty().substringBefore('?'))
            }
        }
        val digest = sha1(signature).take(12)
        val slug = display.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\u4e00-\\u9fff]+"), "_")
            .trim('_')
            .take(32)
            .ifEmpty { "route" }
        return "${slug}_$digest"
    }

    private fun stableEpisodeId(explicitId: String?, title: String, url: String): String {
        if (!explicitId.isNullOrBlank()) {
            val cleaned = sanitizeStable(explicitId)
            if (cleaned.isNotEmpty()) return cleaned
        }
        val signature = title.trim().lowercase(Locale.US) + "|" + url.substringBefore('?').substringBefore('#')
        return "ep_" + sha1(signature).take(16)
    }

    private fun sanitizeStable(value: String): String =
        value.trim().replace(Regex("[^A-Za-z0-9_-]"), "_").take(80)

    private fun sourceShells(data: Any?): List<JSONObject> {
        val shells = mutableListOf<JSONObject>()
        fun add(value: Any?) {
            when (value) {
                is JSONArray -> for (i in 0 until value.length()) {
                    value.optJSONObject(i)?.let { shells += it }
                }
                is JSONObject -> shells += value
            }
        }
        when (data) {
            is JSONArray -> add(data)
            is JSONObject -> {
                val sources = data.optJSONArray("sources")
                if (sources != null) {
                    add(sources)
                } else {
                    val routes = data.optJSONArray("routes")
                    if (routes == null) {
                        shells += data
                    } else {
                        val dataLooksLikeSource = listOf(
                            "site", "source", "provider", "provider_id", "id", "record_id", "vod_id",
                        ).any { data.has(it) }
                        if (dataLooksLikeSource) {
                            shells += data
                        } else {
                            val routeObjects = (0 until routes.length()).mapNotNull { routes.optJSONObject(it) }
                            val looksLikeSourceEntries = routeObjects.any { route ->
                                route.has("routes") || route.has("site") || route.has("source") || route.has("provider")
                            }
                            if (looksLikeSourceEntries) {
                                shells += routeObjects
                            } else {
                                shells += data
                            }
                        }
                    }
                }
            }
        }
        return shells
    }

    private fun JSONObject.errorOrNull(): VodSiteError? {
        val code = opt("code")?.let { value ->
            when (value) {
                is Number -> value.toInt()
                is String -> value.trim().toIntOrNull()
                else -> null
            }
        }
        if (code != null && code != 0 && code != 200) {
            return if (code == 403) {
                VodSiteError.GeoOrRoleBlocked
            } else {
                VodSiteError.HttpStatus(code, VodRequestStage.RESOLVE)
            }
        }
        val message = firstString(this, "msg", "message", "error", "errmsg")
        if (!message.isNullOrBlank()) {
            return when {
                containsGeoBlockText(message.lowercase(Locale.US)) -> VodSiteError.GeoOrRoleBlocked
                code == null && optBoolean("success", true).not() -> VodSiteError.ContractMismatch(
                    VodRequestStage.RESOLVE,
                    "response",
                )
                else -> null
            }
        }
        if (optBoolean("success", true).not()) {
            return VodSiteError.ContractMismatch(VodRequestStage.RESOLVE, "response")
        }
        return null
    }

    private fun looksLikeSearchCandidate(obj: JSONObject): Boolean {
        val hasIdentity = firstString(obj, "id", "vod_id", "vodId", "video_id", "record_id") != null
        val hasTitle = firstString(obj, "name", "title", "vod_name", "showname", "show_name") != null
        if (!hasIdentity || !hasTitle) return false
        val nestedKeys = listOf("items", "list", "results", "videos", "entries", "routes", "sources")
        return nestedKeys.none { obj.optJSONArray(it) != null }
    }

    private fun firstArray(obj: JSONObject, vararg keys: String): JSONArray? {
        keys.forEach { key ->
            obj.optJSONArray(key)?.let { return it }
        }
        return null
    }

    private fun firstString(obj: JSONObject, vararg keys: String): String? {
        keys.forEach { key ->
            if (!obj.has(key) || obj.isNull(key)) return@forEach
            val value = obj.opt(key)
            val text = when (value) {
                is String -> value
                is Number -> value.toString()
                else -> null
            }
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    private fun firstStringAny(obj: JSONObject, vararg keys: String): String? {
        keys.forEach { key ->
            if (!obj.has(key) || obj.isNull(key)) return@forEach
            when (val value = obj.opt(key)) {
                is String -> if (value.isNotBlank()) return value
                is JSONArray -> {
                    val values = (0 until value.length()).mapNotNull { index ->
                        when (val item = value.opt(index)) {
                            is String -> item
                            is Number -> item.toString()
                            else -> null
                        }
                    }.filter { it.isNotBlank() }
                    if (values.isNotEmpty()) return values.joinToString(",")
                }
                is Number -> return value.toString()
            }
        }
        return null
    }

    private fun firstYear(obj: JSONObject, vararg keys: String): Int? {
        keys.forEach { key ->
            if (!obj.has(key) || obj.isNull(key)) return@forEach
            val value = obj.opt(key)
            val text = when (value) {
                is Number -> value.toInt().toString()
                is String -> value
                else -> null
            } ?: return@forEach
            Regex("(?:19|20)\\d{2}").find(text)?.value?.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun parseGenres(raw: String?): List<String> = raw
        ?.split(',', '，', '/', '、', '|')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.distinct()
        .orEmpty()

    private fun extractMeta(text: String, label: String): String? {
        val labels = listOf(
            "年份", "地区", "类型", "语言", "导演", "主演", "别名", "国家", "时间", "年代", "频道", "状态",
        )
        val allLabels = labels.joinToString("|") { Regex.escape(it) }
        val pattern = Regex(
            "(?:^|\\n|\\s)$label\\s*[:：]\\s*([\\s\\S]*?)(?=\\s*(?:$allLabels)\\s*[:：]|$)",
        )
        return pattern.find(text)?.groupValues?.getOrNull(1)?.trim()
    }

    private fun normalizePlaybackPage(raw: String, baseUrl: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val resolved = when {
            value.startsWith("https://") -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> baseUrl.trimEnd('/') + value
            else -> return null
        }
        return resolved.takeIf { PomoSiteProfile.isNonSignedPlaybackPageUrl(it) }
    }

    private fun resolveUrl(baseUrl: String, raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        return when {
            value.startsWith("https://") -> value
            value.startsWith("//") -> "https:$value"
            value.startsWith("/") -> baseUrl.trimEnd('/') + value
            else -> null
        }
    }

    private fun containsGeoBlockText(lowerText: String): Boolean =
        "地区限制" in lowerText ||
            "仅限大陆" in lowerText ||
            "当前地区" in lowerText ||
            "地区暂不支持" in lowerText ||
            "geo_blocked" in lowerText ||
            "geoblocked" in lowerText

    private fun collapseWhitespace(text: String): String =
        text.replace(Regex("\\s+"), " ").trim()

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }

    private fun encodeComponent(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun sha1(value: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

private class HtmlNode(
    val tag: String,
    val attrs: Map<String, String> = emptyMap(),
    val rawText: String? = null,
) {
    val children: MutableList<HtmlNode> = mutableListOf()

    fun attr(name: String): String? = attrs[name.lowercase(Locale.US)]?.takeIf { it.isNotEmpty() }

    fun hasClass(token: String): Boolean = classes().contains(token)

    fun hasAnyClass(vararg tokens: String): Boolean {
        val mine = classes()
        return tokens.any { it in mine }
    }

    private fun classes(): Set<String> =
        attrs["class"]?.split(Regex("\\s+"))?.filter { it.isNotEmpty() }?.toSet().orEmpty()

    fun elements(): Sequence<HtmlNode> = sequence {
        for (child in children) {
            yield(child)
            yieldAll(child.elements())
        }
    }

    fun elements(tag: String): Sequence<HtmlNode> = elements().filter { it.tag == tag.lowercase(Locale.US) }

    fun firstDescendant(tag: String): HtmlNode? = elements(tag).firstOrNull()

    fun readableText(): String {
        val builder = StringBuilder()
        fun walk(node: HtmlNode) {
            if (node.tag == "#text") {
                builder.append(HtmlDocumentParser.decodeEntities(node.rawText.orEmpty()))
                return
            }
            if (node.tag == "br") {
                builder.append('\n')
                return
            }
            node.children.forEach(::walk)
            if (node.tag in BLOCK_TAGS) builder.append('\n')
        }
        walk(this)
        return builder.toString().trim()
    }

    companion object {
        private val BLOCK_TAGS = setOf("div", "p", "li", "h1", "h2", "h3", "h4", "section", "article")
    }
}

private object HtmlDocumentParser {
    private val voidTags = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr",
    )
    private val rawTextTags = setOf("script", "style")

    fun parse(html: String): HtmlNode {
        val root = HtmlNode("#root")
        val stack = ArrayDeque<HtmlNode>()
        stack.addLast(root)
        var index = 0
        while (index < html.length) {
            val lt = html.indexOf('<', index)
            if (lt < 0) {
                addText(stack.last(), html.substring(index))
                break
            }
            if (lt > index) addText(stack.last(), html.substring(index, lt))
            if (html.startsWith("<!--", lt)) {
                val end = html.indexOf("-->", lt + 4)
                index = if (end < 0) html.length else end + 3
                continue
            }
            if (html.startsWith("<!", lt) || html.startsWith("<?", lt)) {
                val end = html.indexOf('>', lt)
                index = if (end < 0) html.length else end + 1
                continue
            }
            val gt = findTagEnd(html, lt + 1)
            if (gt < 0) {
                addText(stack.last(), html.substring(lt))
                break
            }
            val inner = html.substring(lt + 1, gt).trim()
            index = gt + 1
            if (inner.startsWith("/")) {
                val tag = inner.drop(1).trim().takeWhile { !it.isWhitespace() }.lowercase(Locale.US)
                while (stack.size > 1 && stack.last().tag != tag) stack.removeLast()
                if (stack.size > 1) stack.removeLast()
                continue
            }
            val selfClosing = inner.endsWith("/")
            val body = if (selfClosing) inner.dropLast(1).trim() else inner
            if (body.isEmpty()) continue
            val tag = body.takeWhile { !it.isWhitespace() }.lowercase(Locale.US)
            val attrs = parseAttrs(body.substring(tag.length))
            val node = HtmlNode(tag, attrs)
            stack.last().children += node
            if (tag in rawTextTags) {
                val close = Regex("</${Regex.escape(tag)}\\s*>", RegexOption.IGNORE_CASE).find(html, index)
                if (close == null) {
                    addText(node, html.substring(index))
                    index = html.length
                } else {
                    addText(node, html.substring(index, close.range.first))
                    index = close.range.last + 1
                }
            } else if (!selfClosing && tag !in voidTags) {
                stack.addLast(node)
            }
        }
        return root
    }

    private fun addText(parent: HtmlNode, text: String) {
        if (text.isNotEmpty()) parent.children += HtmlNode("#text", rawText = text)
    }

    private fun findTagEnd(html: String, start: Int): Int {
        var quote: Char? = null
        var i = start
        while (i < html.length) {
            val c = html[i]
            when {
                quote != null && c == quote -> quote = null
                quote == null && (c == '"' || c == '\'') -> quote = c
                quote == null && c == '>' -> return i
            }
            i += 1
        }
        return -1
    }

    private fun parseAttrs(raw: String): Map<String, String> {
        val attrs = mutableMapOf<String, String>()
        val regex = Regex("([A-Za-z0-9_:\\-]+)(?:\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+)))?")
        regex.findAll(raw).forEach { match ->
            val name = match.groupValues[1].lowercase(Locale.US)
            val value = match.groupValues[2].ifEmpty {
                match.groupValues[3].ifEmpty { match.groupValues[4] }
            }
            attrs[name] = decodeEntities(value)
        }
        return attrs
    }

    fun decodeEntities(text: String): String = text
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace(Regex("&#(\\d+);")) { match ->
            match.groupValues[1].toIntOrNull()?.let { codePoint ->
                if (codePoint in 0..0x10FFFF) String(Character.toChars(codePoint)) else match.value
            } ?: match.value
        }
}
