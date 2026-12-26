package com.livetv.android.domain.vod

/**
 * xingfan.cc 模板纯解析器（方案 B V1）。
 *
 * 本文件只做字符串解析与纯策略，零 Android、零 JSON 库依赖：`org.json` 解包严格留在
 * `data/vod` 层，解包后的线路条目以 [XingfanLineEntry] 形式喂给 [selectLines]。
 *
 * 解析对象遵循真实模板 DOM 边界：
 * - 目录页以完整 `<a ... class="...proto-rim...">...</a>` 卡片为边界并隔离隐藏 `viewMode==='list'` 视图；
 * - 详情页主海报优先 `img.mxu-ar23-cover`，次选 `og:image`，不误抓顶部导航缩略图；
 * - 详情页选集严格限定在 `#detail_line_N` 面板内的 `a.episode-link`，并提取可读源名，隔离主操作区「立即播放」；
 * - 播放页提取内联 `zanpiancms_player` 聚合 id。
 */
object XingfanParser {

    /** 已解包的一条线路。`signed`/`challengeUrl` 由数据层从 resolve 响应填入。 */
    data class XingfanLineEntry(
        val url: String,
        val cleanUrl: String,
        val smartUrl: String = "",
        val priority: Int,
        val skipCleaner: Boolean,
        val groupCode: String,
        val signed: Boolean,
    )

    private val FLAGS = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)

    private val GRID_ANCHOR_CARD_RE = Regex(
        """<a\b([^>]*\bclass=["'][^"']*proto-rim[^"']*["'][^>]*)>(.*?)</a>""",
        FLAGS,
    )
    private val LEGACY_DIV_CARD_RE = Regex(
        """<div\b[^>]*\bclass=["'][^"']*proto-rim[^"']*["'][^>]*>(.*?)</div>""",
        FLAGS,
    )
    private val CARD_LINK_RE = Regex("""<a\b([^>]*)>(.*?)</a>""", FLAGS)
    private val HREF_ATTR_RE = Regex("""\bhref=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val TITLE_ATTR_RE = Regex("""\btitle=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val ALT_ATTR_RE = Regex("""\balt=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val IMG_TAG_RE = Regex("""<(?:img|data)\b([^>]*)>""", RegexOption.IGNORE_CASE)
    private val DATA_ORIGINAL_RE = Regex("""\bdata-original=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    private val DATA_SRC_RE = Regex("""\bdata-src=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    private val SRC_ATTR_RE = Regex("""\bsrc=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
    private val CARD_TITLE_P_RE = Regex(
        """<p\b[^>]*\bclass=["'][^"']*font-bold[^"']*["'][^>]*>(.*?)</p>""",
        FLAGS,
    )
    private val CARD_BADGE_P_RE = Regex(
        """<p\b[^>]*\bclass=["'][^"']*text-white/55[^"']*["'][^>]*>(.*?)</p>""",
        FLAGS,
    )
    private val CARD_REGION_SPAN_RE = Regex(
        """<span\b[^>]*\bclass=["'][^"']*bg-white/5[^"']*["'][^>]*>(.*?)</span>""",
        FLAGS,
    )
    private val CARD_YEAR_SPAN_RE = Regex(
        """<span\b[^>]*\bclass=["'][^"']*text-white/40[^"']*["'][^>]*>(.*?)</span>""",
        FLAGS,
    )
    private val PAGING_RE = Regex("""index-(\d+)\.html""")
    private val MAIN_SECTION_RE = Regex("""<main\b[^>]*>(.*?)</main>""", FLAGS)
    private val SEARCH_CARD_RE = Regex(
        """<a\b([^>]*\bclass=["'][^"']*\brim-card\b[^"']*["'][^>]*)>(.*?)</a>""",
        FLAGS,
    )
    private val SEARCH_VTAG_RE = Regex(
        """<span\b[^>]*\bclass=["'][^"']*\bvtag\b[^"']*["'][^>]*>(.*?)</span>""",
        FLAGS,
    )
    private val SEARCH_P_RE = Regex("""<p\b[^>]*>(.*?)</p>""", FLAGS)
    private val SEARCH_TOTAL_TOP_RE = Regex(
        """找到\s*<span[^>]*>\s*(\d+)\s*</span>\s*个结果""",
        FLAGS,
    )
    private val SEARCH_TOTAL_MAIN_RE = Regex("""共\s*(\d+)\s*个""", FLAGS)
    private val PAGINATION_WRAP_RE = Regex(
        """<div\b[^>]*\bclass=["'][^"']*\bpagination-wrap\b[^"']*["'][^>]*>(.*?)</div>""",
        FLAGS,
    )
    private val SEARCH_NEXT_LINK_RE = Regex(
        """<li\b[^>]*\bclass=["'][^"']*\bnext\b[^"']*["'][^>]*>\s*<a\b[^>]*\bhref=["']([^"']+)["']""",
        FLAGS,
    )
    private val SEARCH_DATA_PAGE_RE = Regex("""\bdata=["']p-(\d+)["']""", RegexOption.IGNORE_CASE)
    private val DESC_RE = Regex(
        """(?:class=["'][^"']*(?:desc|intro|content)[^"']*["'][^>]*>)(.*?)</(?:div|p)>""",
        FLAGS,
    )
    private val HERO_SECTION_RE = Regex(
        """<section\b[^>]*\bid=["']hero-section["'][^>]*>(.*?)</section>""",
        FLAGS,
    )
    private val H1_RE = Regex("""<h1\b[^>]*>(.*?)</h1>""", FLAGS)
    private val SYNOPSIS_ANCHOR_RE = Regex(
        """剧情简介\s*</h[1-6]>\s*<p[^>]*>(.*?)</p>""",
        FLAGS,
    )
    private val META_RE = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val OG_IMAGE_CONTENT_RE = Regex("""content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val HERO_COVER_IMG_RE = Regex(
        """<img\b[^>]*\bclass=["'][^"']*mxu-ar23-cover[^"']*["'][^>]*>""",
        RegexOption.IGNORE_CASE,
    )
    private val HERO_VTAG_RE = Regex(
        """<span\b[^>]*\bclass=["'][^"']*\bvtag\b[^"']*["'][^>]*>(.*?)</span>""",
        FLAGS,
    )
    private val HERO_META_LINE_RE = Regex(
        """<span\b[^>]*\bclass=["'][^"']*mxu-text-lavender[^"']*["'][^>]*>(.*?)</span>""",
        FLAGS,
    )
    private val HERO_STATUS_RE = Regex(
        """<span\b[^>]*\bclass=["'][^"']*text-green-400[^"']*["'][^>]*>(.*?)</span>""",
        FLAGS,
    )
    private val SOURCE_TAB_RE = Regex(
        """<button\b[^>]*\bdata-tab-target=["']detail_line_(\d+)["'][^>]*>(.*?)</button>""",
        FLAGS,
    )
    private val DETAIL_LINE_START_RE = Regex(
        """<div\b[^>]*\bid=["']detail_line_(\d+)["'][^>]*>""",
        RegexOption.IGNORE_CASE,
    )
    private val EPISODE_LINK_ANCHOR_RE = Regex(
        """<a\b([^>]*\bclass=["'][^"']*\bepisode-link\b[^"']*["'][^>]*)>(.*?)</a>""",
        FLAGS,
    )
    private val LEGACY_PLAYLIST_DIV_RE = Regex(
        """<div\b[^>]*\bclass=["'][^"']*vod_play_list[^"']*["'][^>]*>(.*?)</div>""",
        FLAGS,
    )
    private val EPISODE_RE = Regex("""<a\b([^>]*\bhref=["'][^"']+\.html["'][^>]*)>(.*?)</a>""", FLAGS)
    private val ZANPIAN_RE = Regex("""var\s+zanpiancms_player\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
    private val JSON_URL_RE = Regex(""""url"\s*:\s*"([^"]+)"""")

    private val TAG_RE = Regex("<[^>]+>")
    private val SLUG_RE = Regex("""/([a-zA-Z0-9_-]+)/?$""")
    private val EPISODE_ID_RE = Regex("""(\d+)-(\d+)\.html""")
    private val BARE_RUNTIME_RE = Regex("""^\d{1,3}$""")
    /** 纯占位元信息：全由短横线与可选「集」组成，如 `--集`、`--`、`—集—`。 */
    private val PLACEHOLDER_TAG_RE = Regex("""^[\s\-–—]*集?[\s\-–—]*$""")
    private val CTA_LABELS = setOf("立即播放", "进入播放页")

    /** 分类页：解析网格卡片与分页链接；隔离隐藏列表视图，字段残缺跳过不抛异常。 */
    fun parseCategoryPage(
        html: String,
        siteKey: String,
        categoryId: String,
        page: Int,
    ): VodPageResult {
        val gridScope = isolateGridScope(html)
        val works = LinkedHashMap<String, VodWorkSummary>()

        val anchorCards = GRID_ANCHOR_CARD_RE.findAll(gridScope).toList()
        if (anchorCards.isNotEmpty()) {
            for (match in anchorCards) {
                val attrs = match.g(1)
                val body = match.g(2)
                val detailPath = HREF_ATTR_RE.find(attrs)?.g(1) ?: continue
                val workId = detailPath.toWorkId() ?: continue
                val title = extractCardTitle(attrs, body)
                if (title.isBlank()) continue
                val poster = extractFirstImageSrc(body)
                val badge = CARD_BADGE_P_RE.find(body)?.let { cleanText(it.g(1)) }.orEmpty()
                val subtitle = extractCardSubtitle(body)
                works.putIfAbsent(
                    workId,
                    VodWorkSummary(
                        siteKey = siteKey,
                        workId = workId,
                        categoryId = categoryId,
                        title = title,
                        posterUrl = poster,
                        detailPageUrl = detailPath.toAbsolute(siteKey),
                        badgeText = badge,
                        subtitle = subtitle,
                    ),
                )
            }
        } else {
            // 兼容既有脱敏合成单测中的 <div class="proto-rim group"><a href="...">...</a></div> 结构。
            for (divMatch in LEGACY_DIV_CARD_RE.findAll(gridScope)) {
                val card = divMatch.g(1)
                val link = CARD_LINK_RE.find(card) ?: continue
                val attrs = link.g(1)
                val body = link.g(2)
                val detailPath = HREF_ATTR_RE.find(attrs)?.g(1) ?: continue
                val workId = detailPath.toWorkId() ?: continue
                val title = extractCardTitle(attrs, body)
                if (title.isBlank()) continue
                val poster = extractFirstImageSrc(card)
                works.putIfAbsent(
                    workId,
                    VodWorkSummary(
                        siteKey = siteKey,
                        workId = workId,
                        categoryId = categoryId,
                        title = title,
                        posterUrl = poster,
                        detailPageUrl = detailPath.toAbsolute(siteKey),
                    ),
                )
            }
        }

        val maxPaging = PAGING_RE.findAll(html).mapNotNull { it.g(1).toIntOrNull() }.maxOrNull()
        val hasMore = maxPaging != null && maxPaging > page
        return VodPageResult.Success(page, works.values.toList(), hasMore)
    }

    /**
     * 站内搜索结果页：严格限定 `<main>` 内的 `a.rim-card` 卡片（单页 20 条，无隐藏 list 视图）。
     * 纯片名优先取 `img alt` 或去除命中关键词高亮 `<span>` 后的首段落文本；
     * 角标取 `.vtag`，年份取后续段落，空海报留空降级占位；同时提取总结果数与 `.pagination-wrap` 下一页。
     */
    fun parseSearchPage(
        html: String,
        siteKey: String,
        page: Int,
    ): VodSearchPageResult {
        val mainMatch = MAIN_SECTION_RE.find(html)
        val mainScope = mainMatch?.g(1) ?: html
        val works = LinkedHashMap<String, VodWorkSummary>()

        for (match in SEARCH_CARD_RE.findAll(mainScope)) {
            val attrs = match.g(1)
            val body = match.g(2)
            val detailPath = HREF_ATTR_RE.find(attrs)?.g(1) ?: continue
            val workId = detailPath.toWorkId() ?: continue
            val categoryId = detailPath.trimStart('/').substringBefore('/', missingDelimiterValue = "search")
                .ifBlank { "search" }
            val title = extractSearchCardTitle(body)
            if (title.isBlank()) continue
            val poster = extractFirstImageSrc(body)
            val badge = SEARCH_VTAG_RE.find(body)?.let { cleanText(it.g(1)) }.orEmpty()
            val paragraphs = SEARCH_P_RE.findAll(body).map { cleanInlineText(it.g(1)) }
                .filter { it.isNotBlank() }.toList()
            val subtitle = paragraphs.getOrNull(1).orEmpty()
            val yearRegex = Regex("(?<!\\d)(?:19|20)\\d{2}(?!\\d)")
            val year = yearRegex.find(subtitle)?.value?.toIntOrNull()
                ?: paragraphs.firstNotNullOfOrNull { yearRegex.find(it)?.value?.toIntOrNull() }
                ?: yearRegex.find(badge)?.value?.toIntOrNull()
            val cleanedTitle = cleanSearchCardTitleNoise(title, year)
            works.putIfAbsent(
                workId,
                VodWorkSummary(
                    siteKey = siteKey,
                    workId = workId,
                    categoryId = categoryId,
                    title = cleanedTitle,
                    posterUrl = poster,
                    detailPageUrl = detailPath.toAbsolute(siteKey),
                    badgeText = badge,
                    subtitle = subtitle,
                    year = year,
                ),
            )
        }

        val totalCount = SEARCH_TOTAL_TOP_RE.find(html)?.g(1)?.toIntOrNull()
            ?: SEARCH_TOTAL_MAIN_RE.find(mainScope)?.g(1)?.toIntOrNull()

        val paginationScope = PAGINATION_WRAP_RE.find(mainScope)?.g(1)
            ?: PAGINATION_WRAP_RE.find(html)?.g(1)
            ?: ""
        val hasNextLink = SEARCH_NEXT_LINK_RE.containsMatchIn(paginationScope)
        val maxDataPage = SEARCH_DATA_PAGE_RE.findAll(paginationScope)
            .mapNotNull { it.g(1).toIntOrNull() }
            .maxOrNull()
        val hasMore = works.isNotEmpty() && (hasNextLink || (maxDataPage != null && maxDataPage > page))

        return VodSearchPageResult.Success(
            page = page,
            works = works.values.toList(),
            hasMore = hasMore,
            totalCount = totalCount,
        )
    }

    /** 搜索卡片纯片名：优先 `img[alt]`，回退首段落 `<p>` 并无缝剥离关键词高亮 `<span>`。 */
    private fun extractSearchCardTitle(body: String): String {
        IMG_TAG_RE.find(body)?.g(1)?.let { ALT_ATTR_RE.find(it)?.g(1) }
            ?.let { cleanInlineText(it) }?.takeIf { it.isNotBlank() }?.let { return it }
        return SEARCH_P_RE.find(body)?.g(1)?.let { cleanInlineText(it) }.orEmpty()
    }

    /** 仅剥离搜索卡片尾部明确噪音（括号内画质/语种/更新状态、尾画质词、与卡片年份一致的尾年份），不动副标题与本体。 */
    internal fun cleanSearchCardTitleNoise(rawTitle: String, cardYear: Int?): String {
        var current = rawTitle.trim()
        if (current.isEmpty()) return current
        while (true) {
            val next = current
                .replace(TRAILING_BRACKET_NOISE_RE, "")
                .replace(TRAILING_WORD_NOISE_RE, "")
                .trim()
            if (next == current || next.isEmpty()) break
            current = next
        }
        if (cardYear != null) {
            val yearSuffix = Regex("\\s+$cardYear$")
            val stripped = current.replace(yearSuffix, "").trim()
            if (stripped.isNotEmpty()) current = stripped
        }
        return current.ifEmpty { rawTitle.trim() }
    }

    private val TRAILING_BRACKET_NOISE_RE = Regex(
        """\s*[\[\(（【](?:HD|BD|TC|TS|4K|1080P|720P|蓝光|超清|高清|抢先版|未删减|国语|粤语|中字|中英双字|双字|国语中字|更新至[^\]\)）】]*|全\d+集)[\]\)）】]\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_WORD_NOISE_RE = Regex(
        """\s+(?:HD中字|HD|1080P|720P|4K|TC|BD|国语中字|国语|粤语|中字|蓝光)\s*$""",
        RegexOption.IGNORE_CASE,
    )

    /** 详情页：解析规范片名、主海报、元信息、简介、可读源名与按源隔离的选集列表。 */
    fun parseDetailPage(
        html: String,
        siteKey: String,
        workId: String,
        detailPageUrl: String,
    ): VodDetailResult {
        val heroScope = HERO_SECTION_RE.find(html)?.g(1)
        val title = extractTitle(heroScope ?: html, html)
        if (title.isBlank()) return VodDetailResult.Failure(VodLoadError.PARSE)
        val poster = extractPoster(heroScope, html)
        val synopsis = extractSynopsis(html)
        val metaTags = extractMetaTags(heroScope)
        val sourceNames = extractSourceNames(html)
        val episodes = extractEpisodes(html, siteKey, workId)
        val groups = episodes.groupBy { it.ref.sourceId }.map { (sourceId, items) ->
            VodSourceGroup(
                sourceId = sourceId,
                providerId = items.first().ref.providerId.ifBlank { siteKey },
                displayName = sourceNames[sourceId]?.takeIf { it.isNotBlank() } ?: sourceId,
                availability = VodSourceAvailability.AVAILABLE,
                episodes = items,
            )
        }
        val sourcesState = if (groups.isEmpty()) {
            VodAsyncSourcesState.Failed(VodSiteError.EmptyPlayableSources)
        } else {
            VodAsyncSourcesState.Loaded(groups)
        }

        val primaryEpisodes = groups.firstOrNull()?.episodes.orEmpty()
        val seasons = if (primaryEpisodes.isEmpty()) {
            emptyList()
        } else {
            listOf(VodSeason(seasonNumber = 1, title = "第 1 季", episodes = primaryEpisodes))
        }

        return VodDetailResult.Success(
            VodWorkDetail(
                siteKey = siteKey,
                workId = workId,
                title = title,
                posterUrl = poster,
                synopsis = synopsis,
                seasons = seasons,
                metaTags = metaTags,
                sourcesState = sourcesState,
            ),
        )
    }

    /** 播放页：提取内联 `zanpiancms_player` 的聚合 id；缺失或非法返回 null。 */
    fun parseAggregateId(html: String): String? {
        val obj = ZANPIAN_RE.find(html)?.g(1) ?: return null
        return JSON_URL_RE.find(obj)?.g(1)?.takeIf { it.isNotBlank() }
    }

    /**
     * 线路选择纯策略。只接收已解包条目：
     * - 过滤 signed（需客户端 JS 签名的组），不参与选择；
     * - cleanUrl 一律不作为播放地址（指向挑战路径），只取 `lines[].url` 直连；
     * - 忽略 smartUrl；
     * - 仅保留通过 [VodUrlSafetyPolicy] 的 HTTPS `url`，按 priority 降序稳定排序。
     */
    fun selectLines(entries: List<XingfanLineEntry>): List<VodLineCandidate> =
        entries.asSequence()
            .filterNot { it.signed }
            .filter { VodUrlSafetyPolicy.classify(it.url) == UrlSafetyState.VALIDATED_HTTPS }
            .sortedByDescending { it.priority }
            .map { entry ->
                VodLineCandidate(
                    url = entry.url,
                    priority = entry.priority,
                    headers = emptyMap(),
                    allowedHeaderHosts = emptySet(),
                    mimeType = null,
                    urlSafety = UrlSafetyState.VALIDATED_HTTPS,
                )
            }
            .toList()

    /**
     * 若页面同时包含 `x-show="viewMode==='grid'"` 与 `x-show="viewMode==='list'"` 两个内容容器，
     * 严格截取 grid 到 list 区间，避开页面顶部同样含 `viewMode==='grid'/'list'` 的切换按钮。
     */
    private fun isolateGridScope(html: String): String {
        val gridMarker = """x-show="viewMode==='grid'""""
        val listMarker = """x-show="viewMode==='list'""""
        val gridIdx = html.indexOf(gridMarker)
        val listIdx = html.indexOf(listMarker)
        return when {
            gridIdx >= 0 && listIdx > gridIdx -> html.substring(gridIdx, listIdx)
            listIdx > 0 -> html.substring(0, listIdx)
            else -> html
        }
    }

    /** 卡片纯片名：优先 a[title]，其次主标题段落 font-bold，再其次 img[alt]，不拼接副信息。 */
    private fun extractCardTitle(anchorAttrs: String, body: String): String {
        TITLE_ATTR_RE.find(anchorAttrs)?.g(1)?.let { cleanText(it) }?.takeIf { it.isNotBlank() }?.let { return it }
        CARD_TITLE_P_RE.find(body)?.g(1)?.let { cleanText(it) }?.takeIf { it.isNotBlank() }?.let { return it }
        IMG_TAG_RE.find(body)?.g(1)?.let { ALT_ATTR_RE.find(it)?.g(1) }
            ?.let { cleanText(it) }?.takeIf { it.isNotBlank() }?.let { return it }
        // 仅当卡片内不含嵌套容器标签时才接受纯文本回退，避免拼接地区/年份/状态。
        val hasNestedBlock = body.contains("<div", ignoreCase = true) ||
            body.contains("<p", ignoreCase = true) ||
            body.contains("<span", ignoreCase = true)
        return if (hasNestedBlock) "" else cleanText(body)
    }

    /** 提取卡片弱化副信息（地区 · 年份）。 */
    private fun extractCardSubtitle(body: String): String {
        val parts = LinkedHashSet<String>()
        CARD_REGION_SPAN_RE.find(body)?.g(1)?.let { cleanText(it) }?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        CARD_YEAR_SPAN_RE.find(body)?.g(1)?.let { cleanText(it) }?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        return parts.joinToString(" · ")
    }

    /** 从首个 <img> 提取海报地址，优先 data-original / data-src，其次 src；空串直接返回空串。 */
    private fun extractFirstImageSrc(fragment: String): String {
        val imgAttrs = IMG_TAG_RE.find(fragment)?.g(1) ?: return ""
        DATA_ORIGINAL_RE.find(imgAttrs)?.g(1)?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        DATA_SRC_RE.find(imgAttrs)?.g(1)?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        return SRC_ATTR_RE.find(imgAttrs)?.g(1)?.trim().orEmpty()
    }

    /** 详情标题：优先 #hero-section 首个 h1，回退整页首个 h1，最后兼容旧模板 desc 容器。 */
    private fun extractTitle(primaryScope: String, fullHtml: String): String {
        H1_RE.findAll(primaryScope).map { cleanText(it.g(1)) }.firstOrNull { it.isNotBlank() }?.let { return it }
        if (primaryScope !== fullHtml) {
            H1_RE.findAll(fullHtml).map { cleanText(it.g(1)) }.firstOrNull { it.isNotBlank() }?.let { return it }
        }
        return DESC_RE.find(fullHtml)?.let { cleanText(it.g(1)) }.orEmpty()
    }

    /** 详情简介：锚定「剧情简介」小标题后的首个 p，缺省时回退旧模板 DESC_RE。 */
    private fun extractSynopsis(html: String): String {
        val anchored = SYNOPSIS_ANCHOR_RE.find(html)?.let { cleanText(it.g(1)) }
        if (!anchored.isNullOrBlank() && anchored.length >= 8) return anchored
        return DESC_RE.findAll(html).map { cleanText(it.g(1)) }
            .firstOrNull { it.length >= 8 }.orEmpty()
    }

    /**
     * 详情主海报：优先 #hero-section 内的 2:3 竖版主图 `img.mxu-ar23-cover`，
     * 次选 `<meta property="og:image">`。绝不使用泛 `object-cover` 回退，避免抓到顶部导航缩略图。
     */
    private fun extractPoster(heroScope: String?, fullHtml: String): String {
        val coverScope = heroScope ?: fullHtml
        HERO_COVER_IMG_RE.find(coverScope)?.let { extractFirstImageSrc(it.value) }
            ?.takeIf { it.isNotBlank() }?.let { return it }
        val og = META_RE.findAll(fullHtml)
            .firstOrNull { it.value.contains("og:image", ignoreCase = true) }
            ?.let { OG_IMAGE_CONTENT_RE.find(it.value)?.g(1)?.trim() }
        if (!og.isNullOrBlank()) return og
        return ""
    }

    /** 详情元信息胶囊：提取年份、地区、类型、集数与状态并去重，过滤裸时长数字。 */
    private fun extractMetaTags(heroScope: String?): List<String> {
        if (heroScope.isNullOrBlank()) return emptyList()
        val tags = LinkedHashSet<String>()
        HERO_META_LINE_RE.find(heroScope)?.g(1)?.let { cleanText(it) }?.split("·")?.forEach { raw ->
            val token = raw.trim()
            if (token.isNotBlank() && !BARE_RUNTIME_RE.matches(token) &&
                !PLACEHOLDER_TAG_RE.matches(token)
            ) tags.add(token)
        }
        HERO_VTAG_RE.findAll(heroScope).forEach { match ->
            val token = cleanText(match.g(1))
            if (token.isNotBlank() && !PLACEHOLDER_TAG_RE.matches(token)) tags.add(token)
        }
        HERO_STATUS_RE.find(heroScope)?.g(1)?.let { cleanText(it) }?.takeIf {
            it.isNotBlank() && !PLACEHOLDER_TAG_RE.matches(it)
        }?.let {
            tags.add(it)
        }
        return tags.take(6)
    }

    /** 提取 `#playlist` 中 `data-tab-target="detail_line_N"` 按钮的可读源名（保持页面源顺序）。 */
    private fun extractSourceNames(html: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (match in SOURCE_TAB_RE.findAll(html)) {
            val sourceId = match.g(1)
            val name = cleanText(match.g(2))
            if (sourceId.isNotBlank() && name.isNotBlank()) {
                result.putIfAbsent(sourceId, name)
            }
        }
        return result
    }

    /**
     * 选集提取：
     * 1. 存在 `#detail_line_N` 面板时，逐面板只采集 `a.episode-link`；
     * 2. 无面板但存在 `a.episode-link` 时，只采集 `a.episode-link`；
     * 3. 兼容旧合成模板 `vod_play_list`，过滤主操作区「立即播放」「进入播放页」。
     */
    private fun extractEpisodes(html: String, siteKey: String, workId: String): List<VodEpisode> {
        val episodes = LinkedHashMap<String, VodEpisode>()
        val panelStarts = DETAIL_LINE_START_RE.findAll(html).toList()
        if (panelStarts.isNotEmpty()) {
            val playlistEnd = html.indexOf("</section>", panelStarts.first().range.first)
                .takeIf { it > 0 } ?: html.length
            for (index in panelStarts.indices) {
                val panel = panelStarts[index]
                val from = panel.range.first
                val to = panelStarts.getOrNull(index + 1)?.range?.first ?: playlistEnd
                if (to <= from) continue
                val panelHtml = html.substring(from, to)
                val panelSourceId = panel.g(1)
                collectEpisodeLinks(
                    anchors = EPISODE_LINK_ANCHOR_RE.findAll(panelHtml),
                    siteKey = siteKey,
                    workId = workId,
                    fallbackSourceId = panelSourceId,
                    out = episodes,
                )
            }
            return episodes.values.toList()
        }

        val episodeLinks = EPISODE_LINK_ANCHOR_RE.findAll(html).toList()
        if (episodeLinks.isNotEmpty()) {
            collectEpisodeLinks(
                anchors = episodeLinks.asSequence(),
                siteKey = siteKey,
                workId = workId,
                fallbackSourceId = null,
                out = episodes,
            )
            return episodes.values.toList()
        }

        val legacyScope = LEGACY_PLAYLIST_DIV_RE.find(html)?.g(1) ?: html
        collectEpisodeLinks(
            anchors = EPISODE_RE.findAll(legacyScope),
            siteKey = siteKey,
            workId = workId,
            fallbackSourceId = null,
            out = episodes,
        )
        return episodes.values.toList()
    }

    private fun collectEpisodeLinks(
        anchors: Sequence<MatchResult>,
        siteKey: String,
        workId: String,
        fallbackSourceId: String?,
        out: LinkedHashMap<String, VodEpisode>,
    ) {
        for (link in anchors) {
            val attrs = link.g(1)
            val path = HREF_ATTR_RE.find(attrs)?.g(1) ?: continue
            if (!path.endsWith(".html")) continue
            val epMatch = EPISODE_ID_RE.find(path) ?: continue
            val label = cleanText(link.g(2))
            if (label.isBlank() || label in CTA_LABELS) continue
            val sourceId = fallbackSourceId ?: epMatch.g(1)
            val episodeId = "${epMatch.g(1)}-${epMatch.g(2)}"
            val dedupeKey = "$sourceId:$episodeId"
            val ref = VodEpisodeRef(
                siteKey = siteKey,
                workId = workId,
                sourceId = sourceId,
                episodeId = episodeId,
                playPageUrl = path.toAbsolute(siteKey),
                providerId = siteKey,
            )
            out.putIfAbsent(dedupeKey, VodEpisode(label, ref))
        }
    }

    /** groupValues 非空分组访问器：避免 MatchResult 可空链上直接下标访问。 */
    private fun MatchResult.g(index: Int): String = groupValues[index]

    /** 内联文本清洗：剥离高亮 `<span>` 等内联标签时不插入多余空格，防止中文片名断字。 */
    private fun cleanInlineText(raw: String): String =
        decodeEntities(TAG_RE.replace(raw, ""))
            .trim()
            .replace(Regex("\\s+"), " ")

    private fun cleanText(raw: String): String =
        decodeEntities(TAG_RE.replace(raw, " "))
            .trim()
            .replace(Regex("\\s+"), " ")

    private fun decodeEntities(text: String): String =
        text.replace("&nbsp;", " ")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")
            .replace("&quot;", "\"")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&hellip;", "…")
            .replace("&middot;", "·")
            .replace("&mdash;", "—")
            .replace("&#39;", "'")
            .replace("&amp;", "&")

    private fun String.toWorkId(): String? =
        SLUG_RE.find(substringBefore("?"))?.g(1)?.takeIf { it.isNotBlank() }

    private fun String.toAbsolute(siteKey: String): String =
        if (startsWith("http://") || startsWith("https://")) this
        else "https://www.xingfan.cc" + if (startsWith("/")) this else "/$this"
}
