package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import com.livetv.android.domain.vod.VodWorkSummary
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

/** 栏目单页；ncat22 的列表规则只验证到首页，不产生下一页游标。 */
data class Ncat22CatalogPage(
    val works: List<VodWorkSummary>,
    val hasMore: Boolean = false,
    val nextPageCursor: String? = null,
    val skippedCardCount: Int = 0,
    val rejectedPosterCount: Int = 0,
) {
    val items: List<VodWorkSummary>
        get() = works
}

data class Ncat22Episode(
    val title: String,
    val ref: VodEpisodeRef,
)

data class Ncat22Source(
    val sourceId: String,
    val providerId: String,
    val displayName: String,
    val subLabel: String,
    val episodeCountLabel: String,
    val episodes: List<Ncat22Episode>,
)

data class Ncat22PlayDetail(
    val vodId: String,
    val title: String,
    val posterUrl: String,
    val synopsis: String,
    val sources: List<Ncat22Source>,
) {
    val workId: String
        get() = vodId

    /** 详情页已给出的来源结构；真实可播仍由后续解析验证，不把展示数字当作可播证据。 */
    fun toSourceGroups(): List<VodSourceGroup> = sources.map { source ->
        VodSourceGroup(
            sourceId = source.sourceId,
            providerId = source.providerId,
            displayName = source.displayName,
            availability = if (source.episodes.isEmpty()) {
                VodSourceAvailability.UNVERIFIED
            } else {
                VodSourceAvailability.AVAILABLE
            },
            episodes = source.episodes.map { VodEpisode(title = it.title, ref = it.ref) },
        )
    }
}

sealed interface Ncat22DetailResult {
    data class Success(val detail: Ncat22PlayDetail) : Ncat22DetailResult
    data class Failure(val error: VodSiteError) : Ncat22DetailResult
}

data class Ncat22PlaybackPage(
    val vodId: String,
    val sourceId: String,
    val episodeId: String,
    val src: String,
    val contentType: String,
)

sealed interface Ncat22PlaybackParseResult {
    data class Success(val page: Ncat22PlaybackPage) : Ncat22PlaybackParseResult
    data class Failure(val error: VodSiteError) : Ncat22PlaybackParseResult
}

data class Ncat22SearchPage(
    val token: String,
    val works: List<VodWorkSummary>,
    val hasMore: Boolean = false,
) {
    val tToken: String
        get() = token
}

sealed interface Ncat22SearchParseResult {
    data class Success(val page: Ncat22SearchPage) : Ncat22SearchParseResult
    data class Failure(val error: VodSiteError) : Ncat22SearchParseResult
}

data class Ncat22PlaylistSegment(
    val url: String,
    val discontinuityBefore: Boolean,
)

data class Ncat22PlaylistParseResult(
    val segments: List<Ncat22PlaylistSegment>,
    val keyUrls: List<String> = emptyList(),
    val mapUrls: List<String> = emptyList(),
    val errors: List<VodSiteError> = emptyList(),
    val hasUnsupportedEncryption: Boolean = false,
) {
    val segmentUrls: List<String>
        get() = segments.map { it.url }

    val allUrls: List<String>
        get() = segmentUrls + keyUrls + mapUrls

    val hasRejected: Boolean
        get() = errors.isNotEmpty()
}

/**
 * ncat22 的纯静态解析器。
 *
 * 不执行页面 JavaScript、不打开 WebView、不发起网络请求。这里的稳定 ID 只取路径或
 * 属性，不使用列表下标；地区/角色限制页只识别并上报 [VodSiteError.GeoOrRoleBlocked]，
 * 不提供绕过逻辑。绝对 URL 一律经 [VodUrlSafetyPolicy]。
 */
object Ncat22Parser {
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta",
        "param", "source", "track", "wbr",
    )
    private val PLAY_SOURCE_OBJECT_REGEX =
        Regex("""(?:playSource|"playSource"|'playSource')\s*[:=]\s*\{([^{}]*)\}""")
    private val PLAY_SOURCE_FIELD_REGEX = Regex(
        """(?:src|"src"|'src'|type|"type"|'type')\s*[:=]\s*(?:"((?:\\.|[^"\\])*)"|'((?:\\.|[^'\\])*)')""",
    )
    private val URI_ATTRIBUTE_REGEX = Regex("""\bURI\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val KEY_METHOD_REGEX = Regex("""\bMETHOD\s*=\s*([^,]+)""", RegexOption.IGNORE_CASE)
    private val SEARCH_TOKEN_REGEX = Regex("""[?&]t=([^&<>"'\s]+)""")
    private val SEARCH_TOKEN_PATTERN = Regex("[A-Za-z0-9._~=-]+")
    private val GEO_CLASSES = setOf(
        "geo-block", "geo-blocked", "geo-restricted", "region-blocked",
        "role-block", "role-blocked", "role-restricted",
    )
    private val GEO_TEXT_MARKERS = listOf(
        "当前地区无法播放", "当前地区不可用", "该地区不可用", "地区限制",
        "角色权限不足", "仅限会员", "受地区限制",
    )

    fun parseCatalogPage(
        html: String,
        siteKey: String,
        categoryId: String,
        baseUrl: String,
    ): Ncat22CatalogPage {
        val root = HtmlDocumentParser.parse(html)
        val works = ArrayList<VodWorkSummary>()
        val seenWorkIds = HashSet<String>()
        var skipped = 0
        var rejectedPosters = 0

        val cards = root.flatten().filter { node ->
            node.tag == "a" && (node.hasClass("video-card") || node.hasClass("vod-card"))
        }
        for (card in cards) {
            val detailPath = Ncat22SiteProfile.parseDetailPath(card.attr("href"))
            if (detailPath == null) {
                skipped += 1
                continue
            }
            val workId = detailPath.removePrefix("/detail/").removeSuffix(".html")
            val title = cleanTitleWatermark(firstText(card, setOf("title", "video-title")))
            if (!Ncat22SiteProfile.isValidId(workId) || title.isEmpty()) {
                skipped += 1
                continue
            }
            if (!seenWorkIds.add(workId)) {
                skipped += 1
                continue
            }
            val posterCandidate = card.findFirst { it.tag == "img" }?.let { image ->
                listOf("data-src", "data-original", "data-lazy-src", "src")
                    .asSequence()
                    .mapNotNull { image.attr(it) }
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() }
            }
            val posterUrl = posterCandidate?.let { resolveSafeUrl(baseUrl, it) }
            if (!posterCandidate.isNullOrBlank() && posterUrl == null) {
                rejectedPosters += 1
            }
            works += VodWorkSummary(
                siteKey = siteKey,
                workId = workId,
                categoryId = categoryId,
                title = title,
                posterUrl = posterUrl.orEmpty(),
                detailPageUrl = baseUrl.trimEnd('/') + detailPath,
            )
        }
        return Ncat22CatalogPage(
            works = works,
            hasMore = false,
            nextPageCursor = null,
            skippedCardCount = skipped,
            rejectedPosterCount = rejectedPosters,
        )
    }

    fun parseDetailPage(
        html: String,
        requestedVodId: String,
        baseUrl: String = Ncat22SiteProfile.BASE_URL,
    ): Ncat22DetailResult {
        if (!Ncat22SiteProfile.isValidId(requestedVodId)) {
            return Ncat22DetailResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "vodId"),
            )
        }
        if (isGeoOrRoleBlocked(html)) {
            return Ncat22DetailResult.Failure(VodSiteError.GeoOrRoleBlocked)
        }
        val root = HtmlDocumentParser.parse(html)
        val title = extractDetailTitle(root)
        if (title.isEmpty()) {
            return Ncat22DetailResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "title"),
            )
        }

        val posterNode = root.findFirst { node ->
            node.tag == "img" && (node.hasClass("poster") || node.parent?.hasClass("poster") == true)
        }
        val posterRaw = posterNode?.attr("data-src")
            ?.takeIf { it.isNotBlank() }
            ?: posterNode?.attr("src")
        val posterUrl = posterRaw?.let { resolveSafeUrl(baseUrl, it) } ?: ""

        val synopsis = listOf("synopsis", "description", "intro")
            .firstNotNullOfOrNull { className -> firstText(root, setOf(className)).takeIf { it.isNotEmpty() } }
            .orEmpty()

        val builders = LinkedHashMap<String, SourceBuilder>()
        data class DeferredSourceTab(
            val label: String,
            val subLabel: String,
            val episodeCountLabel: String,
            val providerId: String?,
        )
        val deferredTabs = mutableListOf<DeferredSourceTab>()
        val sourceNodes = root.flatten().filter { it.tag == "a" && it.hasClass("source-item") }
        for (node in sourceNodes) {
            val rawHref = node.attr("href")?.trim().orEmpty()
            val hrefPath = Ncat22SiteProfile.parsePlayPath(rawHref)
            val hrefSourceId = hrefPath?.sourceId
            val attrSourceId = node.attr("data-source-id")?.trim()?.takeIf { it.isNotEmpty() }
            val label = firstText(node, setOf("label", "source-label", "source-item-label"))
            val subLabel = firstText(node, setOf("sublabel", "source-sublabel", "source-item-sublabel"))
            val episodeCountLabel = firstText(node, setOf("num", "source-num", "source-item-num"))

            if (attrSourceId == null && hrefSourceId == null && (rawHref.isEmpty() || rawHref.startsWith("#"))) {
                if (label.isNotEmpty()) {
                    deferredTabs += DeferredSourceTab(
                        label = label,
                        subLabel = subLabel,
                        episodeCountLabel = episodeCountLabel,
                        providerId = node.attr("data-provider-id")?.trim()?.takeIf { it.isNotEmpty() },
                    )
                }
                continue
            }

            val sourceId = attrSourceId ?: hrefSourceId
            if (sourceId == null || !Ncat22SiteProfile.isValidId(sourceId)) {
                return Ncat22DetailResult.Failure(
                    VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "sourceId"),
                )
            }
            if (attrSourceId != null && hrefSourceId != null && attrSourceId != hrefSourceId) {
                return Ncat22DetailResult.Failure(
                    VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "sourceId"),
                )
            }
            if (hrefPath != null && hrefPath.vodId != requestedVodId) {
                return Ncat22DetailResult.Failure(
                    VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "sourceId"),
                )
            }
            if (label.isEmpty()) {
                return Ncat22DetailResult.Failure(
                    VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "source.label"),
                )
            }
            if (sourceId in builders) continue
            builders[sourceId] = SourceBuilder(
                sourceId = sourceId,
                providerId = node.attr("data-provider-id")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "${Ncat22SiteProfile.SITE_KEY}-$sourceId",
                displayName = label,
                subLabel = subLabel,
                episodeCountLabel = episodeCountLabel,
            )
        }

        val usedPanelAlignment = deferredTabs.isNotEmpty()
        if (usedPanelAlignment) {
            val panelScope = root.findFirst { it.tag == "div" && it.hasClass("episode-list-box-main") } ?: root
            val episodePanels = panelScope.flatten().filter { it.tag == "div" && it.hasClass("episode-list") }
            deferredTabs.forEachIndexed { idx, tab ->
                val panel = episodePanels.getOrNull(idx) ?: return@forEachIndexed
                val panelPlayPath = panel.flatten()
                    .filter { it.tag == "a" && it.hasClass("episode-item") }
                    .mapNotNull { Ncat22SiteProfile.parsePlayPath(it.attr("href")) }
                    .firstOrNull { it.vodId == requestedVodId && Ncat22SiteProfile.isValidId(it.sourceId) }
                    ?: return@forEachIndexed
                val sid = panelPlayPath.sourceId
                if (sid in builders) return@forEachIndexed
                builders[sid] = SourceBuilder(
                    sourceId = sid,
                    providerId = tab.providerId ?: "${Ncat22SiteProfile.SITE_KEY}-$sid",
                    displayName = tab.label,
                    subLabel = tab.subLabel,
                    episodeCountLabel = tab.episodeCountLabel,
                )
            }
            if (builders.isEmpty()) {
                return Ncat22DetailResult.Failure(
                    VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "sourceId"),
                )
            }
        }

        val episodeNodes = root.flatten().filter { it.tag == "a" && it.hasClass("episode-item") }
        for (node in episodeNodes) {
            val playPath = Ncat22SiteProfile.parsePlayPath(node.attr("href"))
                ?: if (usedPanelAlignment) continue else return Ncat22DetailResult.Failure(
                    VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "episode.link"),
                )
            if (playPath.vodId != requestedVodId) {
                if (usedPanelAlignment) continue
                return Ncat22DetailResult.Failure(
                    VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "episode.vodId"),
                )
            }
            val builder = builders[playPath.sourceId]
                ?: if (usedPanelAlignment) continue else return Ncat22DetailResult.Failure(
                    VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "episode.sourceId"),
                )
            val episodeTitle = firstText(node, setOf("episode-title", "title"))
                .ifEmpty { node.attr("title")?.trim().orEmpty() }
                .ifEmpty { normalizeText(node.text()) }
            if (episodeTitle.isEmpty()) {
                return Ncat22DetailResult.Failure(
                    VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "episode.title"),
                )
            }
            if (builder.episodes.any { it.ref.episodeId == playPath.episodeId }) continue
            builder.episodes += Ncat22Episode(
                title = episodeTitle,
                ref = VodEpisodeRef(
                    siteKey = Ncat22SiteProfile.SITE_KEY,
                    workId = requestedVodId,
                    sourceId = playPath.sourceId,
                    episodeId = playPath.episodeId,
                    playPageUrl = Ncat22SiteProfile.playPagePath(
                        requestedVodId,
                        playPath.sourceId,
                        playPath.episodeId,
                    ),
                    providerId = builder.providerId,
                ),
            )
        }

        return Ncat22DetailResult.Success(
            Ncat22PlayDetail(
                vodId = requestedVodId,
                title = title,
                posterUrl = posterUrl,
                synopsis = synopsis,
                sources = builders.values.map { it.build() },
            ),
        )
    }

    private fun extractDetailTitle(root: HtmlNode): String {
        root.findFirst {
            it.tag == "h1" || it.hasClass("detail-title") || it.hasClass("video-title") || it.hasClass("vod-title")
        }?.text()?.let(::cleanTitleWatermark)?.takeIf { it.isNotEmpty() }?.let { return it }

        root.findFirst {
            it.tag == "meta" && it.attr("property").equals("og:title", ignoreCase = true)
        }?.attr("content")?.let(::cleanTitleWatermark)?.takeIf { it.isNotEmpty() }?.let { return it }

        val rawTitle = root.findFirst { it.tag == "title" }?.text()?.let(::cleanTitleWatermark).orEmpty()
        if (rawTitle.isEmpty()) return ""
        return rawTitle
            .substringBefore(" - ")
            .substringBefore(" | ")
            .substringBefore("_")
            .replace(Regex("(?:在线观看|免费观看|高清完整版|全集).*$"), "")
            .trim()
    }

    fun parsePlayPage(
        html: String,
        vodId: String,
        sourceId: String,
        episodeId: String,
    ): Ncat22PlaybackParseResult = parsePlaybackPage(html, vodId, sourceId, episodeId)

    fun parsePlaybackPage(
        html: String,
        vodId: String,
        sourceId: String,
        episodeId: String,
    ): Ncat22PlaybackParseResult {
        if (!Ncat22SiteProfile.isValidId(vodId) ||
            !Ncat22SiteProfile.isValidId(sourceId) ||
            !Ncat22SiteProfile.isValidId(episodeId)
        ) {
            return Ncat22PlaybackParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.PLAYBACK_PAGE, "playPage"),
            )
        }
        if (isGeoOrRoleBlocked(html)) {
            return Ncat22PlaybackParseResult.Failure(VodSiteError.GeoOrRoleBlocked)
        }
        val block = PLAY_SOURCE_OBJECT_REGEX.find(html)?.groupValues?.getOrNull(1)
            ?: return failure(VodRequestStage.PLAYBACK_PAGE, "playSource")
        val fields = PLAY_SOURCE_FIELD_REGEX.findAll(block).associate { match ->
            val key = match.groupValues[0].substringBefore(':').substringBefore('=').trim().trim('"', '\'')
                .lowercase(Locale.US)
            val value = match.groupValues[1].ifEmpty { match.groupValues[2] }
            key to decodeJsString(value)
        }
        val src = fields["src"].orEmpty().trim()
        if (src.isEmpty()) return failure(VodRequestStage.PLAYBACK_PAGE, "playSource.src")

        val contentType = fields["type"].orEmpty().trim()
        if (contentType.isNotEmpty() &&
            !contentType.equals("application/x-mpegurl", ignoreCase = true) &&
            !contentType.equals("application/vnd.apple.mpegurl", ignoreCase = true)
        ) {
            return failure(VodRequestStage.PLAYBACK_PAGE, "playSource.type")
        }
        val uri = runCatching { URI(src) }.getOrNull()
        if (uri == null ||
            !uri.scheme.equals("https", ignoreCase = true) ||
            uri.rawUserInfo != null ||
            !uri.rawPath.orEmpty().endsWith(".m3u8", ignoreCase = true)
        ) {
            return failure(VodRequestStage.PLAYBACK_PAGE, "playSource.src")
        }
        if (!VodUrlSafetyPolicy.isAllowed(src)) {
            return Ncat22PlaybackParseResult.Failure(
                VodSiteError.TlsOrSafetyReject("playSource.src rejected"),
            )
        }
        return Ncat22PlaybackParseResult.Success(
            Ncat22PlaybackPage(
                vodId = vodId,
                sourceId = sourceId,
                episodeId = episodeId,
                src = src,
                contentType = "application/x-mpegURL",
            ),
        )
    }

    fun parseSearchPage(
        html: String,
        baseUrl: String,
    ): Ncat22SearchParseResult {
        val root = HtmlDocumentParser.parse(html)
        val token = extractSearchToken(root, html)
        val works = ArrayList<VodWorkSummary>()
        val seen = HashSet<String>()
        val cards = root.flatten().filter {
            it.tag == "a" && (
                it.hasClass("video-card") ||
                    it.hasClass("vod-card") ||
                    it.hasClass("search-result-item")
                )
        }
        val yearRegex = Regex("(?<!\\d)(?:19|20)\\d{2}(?!\\d)")
        for (card in cards) {
            val detailPath = Ncat22SiteProfile.parseDetailPath(card.attr("href")) ?: continue
            val workId = detailPath.removePrefix("/detail/").removeSuffix(".html")
            val title = cleanTitleWatermark(firstText(card, setOf("title", "video-title")))
            if (!Ncat22SiteProfile.isValidId(workId) || title.isEmpty() || !seen.add(workId)) continue
            val meta = firstText(card, setOf("tags")).split('/').map { it.trim() }.filter { it.isNotEmpty() }
            val year = yearRegex.find(meta.firstOrNull().orEmpty())?.value?.toIntOrNull()
                ?: meta.drop(1).firstNotNullOfOrNull { yearRegex.find(it)?.value?.toIntOrNull() }
                ?: yearRegex.find(card.text())?.value?.toIntOrNull()
            val cleanedTitle = com.livetv.android.domain.vod.XingfanParser.cleanSearchCardTitleNoise(title, year)
            val area = meta.getOrNull(1)
            val genres = meta.getOrNull(2)
                ?.split(',', '，')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            val posterRaw = card.findFirst { it.tag == "img" }
                ?.attr("data-original")
                ?: card.findFirst { it.tag == "img" }?.attr("src")
            val posterUrl = posterRaw
                ?.let { resolveAgainst(baseUrl, it) }
                ?.takeIf { VodUrlSafetyPolicy.isAllowed(it) }
                .orEmpty()
            val badgeText = firstText(
                card,
                setOf("search-result-item-type", "type", "badge", "category", "v-item-top-left", "label"),
            )
            val categoryId = mapSearchBadgeToCategoryId(badgeText)
            works += VodWorkSummary(
                siteKey = Ncat22SiteProfile.SITE_KEY,
                workId = workId,
                categoryId = categoryId,
                title = cleanedTitle,
                posterUrl = posterUrl,
                detailPageUrl = baseUrl.trimEnd('/') + detailPath,
                year = year,
                area = area,
                genres = genres,
            )
        }
        if (works.isEmpty() && token.isNullOrBlank()) {
            return Ncat22SearchParseResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "t"),
            )
        }
        return Ncat22SearchParseResult.Success(
            Ncat22SearchPage(token = token.orEmpty(), works = works, hasMore = false),
        )
    }

    fun parseSearch(html: String, baseUrl: String): Ncat22SearchParseResult =
        parseSearchPage(html, baseUrl)

    fun parsePlaylist(
        playlistText: String,
        finalPlaylistUrl: String,
    ): Ncat22PlaylistParseResult {
        val segments = ArrayList<Ncat22PlaylistSegment>()
        val keys = ArrayList<String>()
        val maps = ArrayList<String>()
        val errors = ArrayList<VodSiteError>()
        var pendingDiscontinuity = false
        var unsupportedEncryption = false

        fun resolve(raw: String, target: MutableList<String>) {
            val uri = raw.trim()
            if (uri.isEmpty()) return
            val resolved = resolveAgainst(finalPlaylistUrl, uri)
            if (resolved == null || !VodUrlSafetyPolicy.isAllowed(resolved)) {
                errors += VodSiteError.TlsOrSafetyReject("playlist URI rejected")
                return
            }
            if (resolved !in target) target += resolved
        }

        if (!VodUrlSafetyPolicy.isAllowed(finalPlaylistUrl)) {
            errors += VodSiteError.TlsOrSafetyReject("playlist base rejected")
        }

        for (rawLine in playlistText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line.equals("#EXT-X-DISCONTINUITY", ignoreCase = true) -> {
                    pendingDiscontinuity = true
                }
                line.startsWith("#EXT-X-KEY", ignoreCase = true) -> {
                    val method = KEY_METHOD_REGEX.find(line)?.groupValues?.getOrNull(1)
                        ?.trim()?.trim('"')?.uppercase(Locale.US)
                    if (method != "NONE") {
                        unsupportedEncryption = true
                        errors += VodSiteError.ContractMismatch(VodRequestStage.MEDIA, "EXT-X-KEY")
                        URI_ATTRIBUTE_REGEX.find(line)?.groupValues?.getOrNull(1)
                            ?.let { resolve(it, keys) }
                    }
                }
                line.startsWith("#EXT-X-MAP", ignoreCase = true) -> {
                    URI_ATTRIBUTE_REGEX.find(line)?.groupValues?.getOrNull(1)
                        ?.let { resolve(it, maps) }
                }
                line.startsWith("#") -> Unit
                else -> {
                    val resolved = resolveAgainst(finalPlaylistUrl, line)
                    if (resolved == null || !VodUrlSafetyPolicy.isAllowed(resolved)) {
                        errors += VodSiteError.TlsOrSafetyReject("playlist URI rejected")
                    } else {
                        segments += Ncat22PlaylistSegment(
                            url = resolved,
                            discontinuityBefore = pendingDiscontinuity,
                        )
                        pendingDiscontinuity = false
                    }
                }
            }
        }
        return Ncat22PlaylistParseResult(
            segments = segments,
            keyUrls = keys,
            mapUrls = maps,
            errors = errors,
            hasUnsupportedEncryption = unsupportedEncryption,
        )
    }

    fun parseM3u8(playlistText: String, finalPlaylistUrl: String): Ncat22PlaylistParseResult =
        parsePlaylist(playlistText, finalPlaylistUrl)

    private data class SourceBuilder(
        val sourceId: String,
        val providerId: String,
        val displayName: String,
        val subLabel: String,
        val episodeCountLabel: String,
    ) {
        val episodes: MutableList<Ncat22Episode> = ArrayList()

        fun build(): Ncat22Source = Ncat22Source(
            sourceId = sourceId,
            providerId = providerId,
            displayName = displayName,
            subLabel = subLabel,
            episodeCountLabel = episodeCountLabel,
            episodes = episodes.toList(),
        )
    }

    private fun failure(stage: VodRequestStage, field: String): Ncat22PlaybackParseResult =
        Ncat22PlaybackParseResult.Failure(VodSiteError.ContractMismatch(stage, field))

    private fun firstText(root: HtmlNode, classNames: Set<String>): String {
        val node = root.findFirst { current -> classNames.any { current.hasClass(it) } }
        return normalizeText(node?.text().orEmpty())
    }

    private fun normalizeText(raw: String): String =
        raw.replace(WHITESPACE_REGEX, " ").trim()

    /**
     * 剥离 ncat22 注入的 Unicode 数学字母域名水印（如 `𝕜𝕜𝕪𝕤𝟘𝟙.𝕔𝕠𝕞`），
     * 按完整 Unicode 码点处理增补平面（U+1D400..U+1D7FF）及 Letterlike 数学空洞字符，
     * 整段移除水印及其内部连接符（`.` / `-` / `_`），不影响正常中英文/数字/符号片名。
     */
    internal fun cleanTitleWatermark(raw: String): String {
        if (raw.isEmpty()) return ""
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val cp = Character.codePointAt(raw, i)
            if (isMathAlphanumericCodePoint(cp)) {
                var j = i + Character.charCount(cp)
                while (j < raw.length) {
                    val nextCp = Character.codePointAt(raw, j)
                    if (isMathAlphanumericCodePoint(nextCp) ||
                        nextCp == '.'.code || nextCp == '-'.code || nextCp == '_'.code
                    ) {
                        j += Character.charCount(nextCp)
                    } else {
                        break
                    }
                }
                out.append(' ')
                i = j
            } else {
                out.appendCodePoint(cp)
                i += Character.charCount(cp)
            }
        }
        return normalizeText(out.toString())
    }

    private fun isMathAlphanumericCodePoint(cp: Int): Boolean =
        cp in 0x1D400..0x1D7FF || cp in LETTERLIKE_MATH_HOLES

    private val LETTERLIKE_MATH_HOLES: Set<Int> = setOf(
        0x2102, 0x210A, 0x210B, 0x210C, 0x210D, 0x210E, 0x210F,
        0x2110, 0x2111, 0x2112, 0x2113, 0x2115, 0x2119, 0x211A,
        0x211B, 0x211C, 0x211D, 0x2124, 0x2128, 0x212C, 0x212D,
        0x212F, 0x2130, 0x2131, 0x2133, 0x2134,
    )

    private fun mapSearchBadgeToCategoryId(badge: String): String = when (badge.trim()) {
        "电影" -> "movie"
        "剧集", "电视剧", "连续剧" -> "tv"
        else -> "search"
    }

    private fun isGeoOrRoleBlocked(html: String): Boolean {
        val root = HtmlDocumentParser.parse(html)
        if (root.flatten().any { node -> GEO_CLASSES.any { node.hasClass(it) } }) return true
        val text = normalizeText(root.text())
        return GEO_TEXT_MARKERS.any { text.contains(it) }
    }

    private fun extractSearchToken(root: HtmlNode, html: String): String? {
        root.flatten().forEach { node ->
            if (node.tag == "input" && node.attr("name")?.trim() == "t") {
                node.attr("value")?.trim()?.takeIf(::isValidToken)?.let { return it }
            }
        }
        for (node in root.flatten()) {
            val href = node.attr("href") ?: continue
            val match = SEARCH_TOKEN_REGEX.find(href) ?: continue
            val decoded = runCatching {
                URLDecoder.decode(match.groupValues[1], Charsets.UTF_8.name())
            }.getOrNull()
            if (decoded != null && isValidToken(decoded)) return decoded
        }
        val match = SEARCH_TOKEN_REGEX.find(html) ?: return null
        val decoded = runCatching {
            URLDecoder.decode(match.groupValues[1], Charsets.UTF_8.name())
        }.getOrNull()
        return decoded?.takeIf(::isValidToken)
    }

    private fun isValidToken(token: String): Boolean =
        token.isNotEmpty() && token.length <= 256 && SEARCH_TOKEN_PATTERN.matches(token)

    private fun resolveSafeUrl(baseUrl: String, reference: String): String? {
        val resolved = resolveAgainst(baseUrl, reference) ?: return null
        if (!VodUrlSafetyPolicy.isAllowed(resolved)) return null
        return resolved
    }

    private fun resolveAgainst(baseUrl: String, reference: String): String? {
        val base = runCatching { URI(baseUrl) }.getOrNull() ?: return null
        val ref = runCatching { URI(reference) }.getOrNull() ?: return null
        return runCatching { base.resolve(ref).toString() }.getOrNull()
    }

    private fun decodeJsString(raw: String): String {
        val out = StringBuilder(raw.length)
        var index = 0
        while (index < raw.length) {
            val c = raw[index]
            if (c != '\\' || index + 1 >= raw.length) {
                out.append(c)
                index += 1
                continue
            }
            val next = raw[index + 1]
            when (next) {
                'u' -> {
                    val hex = raw.substring(index + 2, (index + 6).coerceAtMost(raw.length))
                    val code = hex.takeIf { it.length == 4 }?.toIntOrNull(16)
                    if (code != null) {
                        out.append(code.toChar())
                        index += 6
                    } else {
                        out.append(next)
                        index += 2
                    }
                }
                '\\', '"', '\'', '/' -> {
                    out.append(next)
                    index += 2
                }
                else -> {
                    out.append(next)
                    index += 2
                }
            }
        }
        return out.toString()
    }

    private data class HtmlNode(
        val tag: String,
        val attrs: Map<String, String>,
        val parent: HtmlNode?,
        val children: MutableList<HtmlNode> = ArrayList(),
        val ownRawText: MutableList<String> = ArrayList(),
    ) {
        fun attr(name: String): String? = attrs[name.lowercase(Locale.US)]

        fun hasClass(className: String): Boolean {
            val cls = attr("class")?.lowercase(Locale.US) ?: return false
            return className.lowercase(Locale.US) in
                cls.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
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
            val root = HtmlNode(tag = "#document", attrs = emptyMap(), parent = null)
            val stack = ArrayList<HtmlNode>()
            stack += root
            var lastTokenEnd = 0
            val tokens = scanTags(html)
            for (token in tokens) {
                if (token.start > lastTokenEnd) {
                    stack.last().ownRawText += html.substring(lastTokenEnd, token.start)
                }
                if (token.closing) {
                    val closingIndex = stack.indexOfLast { it.tag == token.tag }
                    if (closingIndex > 0) {
                        while (stack.size - 1 > closingIndex) stack.removeAt(stack.lastIndex)
                        stack.removeAt(stack.lastIndex)
                    }
                } else {
                    val parent = stack.last()
                    val node = HtmlNode(
                        tag = token.tag,
                        attrs = token.attrs,
                        parent = parent,
                    )
                    parent.children += node
                    if (!token.selfClosing && token.tag !in VOID_TAGS) stack += node
                }
                lastTokenEnd = token.end
            }
            if (lastTokenEnd < html.length) stack.last().ownRawText += html.substring(lastTokenEnd)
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
                while (p < html.length &&
                    (html[p].isLetterOrDigit() || html[p] == ':' || html[p] == '-' || html[p] == '_')
                ) p += 1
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
                    attrs.putIfAbsent(name, decodeHtmlEntities(value))
                } else {
                    attrs.putIfAbsent(name, "")
                }
            }
            return attrs
        }
    }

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
}
