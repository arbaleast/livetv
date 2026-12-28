package com.livetv.android.data.vod.jisuzhuiju

import com.livetv.android.domain.vod.VodWorkSummary

data class JisuzhuijuCatalogParseResult(
    val works: List<VodWorkSummary>,
    val hasMore: Boolean,
)

data class JisuzhuijuSearchParseResult(
    val works: List<VodWorkSummary>,
    val hasMore: Boolean,
    val totalCount: Int?,
)

/** 极速追剧分类页与搜索页解析。 */
object JisuzhuijuCatalogParser {

    fun parseCategoryPage(
        html: String,
        categoryId: String,
        page: Int,
    ): JisuzhuijuCatalogParseResult {
        val root = JisuzhuijuHtml.parse(html)
        val seen = HashSet<String>()
        val works = ArrayList<VodWorkSummary>()
        for (anchor in root.descendants()) {
            if (anchor.name != "a") continue
            val card = anchor.children.firstOrNull { it is JisuzhuijuHtmlNode && it.hasClass("vod-card") }
                as? JisuzhuijuHtmlNode ?: continue
            val workId = JisuzhuijuProtocol.parseDetailHref(anchor.attr("href").orEmpty()) ?: continue
            if (!seen.add(workId)) continue
            val title = card.firstDescendant { it.hasClass("vod-title") }?.cleanText().orEmpty()
            if (title.isBlank()) continue
            val poster = card.firstDescendant { it.hasClass("vod-cover") }
                ?.firstDescendant { it.name == "img" }
                ?.attr("src")
                ?.let { JisuzhuijuProtocol.normalizePosterUrl(it) }
                .orEmpty()
            works.add(
                VodWorkSummary(
                    siteKey = JisuzhuijuSiteProfile.SITE_KEY,
                    workId = workId,
                    categoryId = categoryId,
                    title = title,
                    posterUrl = poster,
                    detailPageUrl = JisuzhuijuProtocol.detailPageUrl(workId).orEmpty(),
                    badgeText = card.firstDescendant { it.hasClass("vod-badge") }?.cleanText().orEmpty(),
                    subtitle = card.firstDescendant { it.hasClass("vod-subtitle") }?.cleanText().orEmpty(),
                ),
            )
        }
        return JisuzhuijuCatalogParseResult(
            works = works,
            hasMore = works.isNotEmpty() && hasMore(root, page),
        )
    }

    fun parseSearchPage(html: String, page: Int): JisuzhuijuSearchParseResult {
        val root = JisuzhuijuHtml.parse(html)
        val seen = HashSet<String>()
        val works = ArrayList<VodWorkSummary>()
        for (card in root.descendants()) {
            if (!card.hasClass("search-item")) continue
            val titleNode = card.firstDescendant { it.hasClass("search-item-title") }
            val title = titleNode?.cleanText().orEmpty()
            if (title.isBlank()) continue
            val posterAnchor = card.firstDescendant {
                it.name == "a" && it.hasClass("search-item-poster")
            }
            val hrefNode = posterAnchor
                ?: titleNode?.takeIf { it.name == "a" }
                ?: titleNode?.firstDescendant { it.name == "a" }
            val workId = JisuzhuijuProtocol.parseDetailHref(hrefNode?.attr("href").orEmpty()) ?: continue
            if (!seen.add(workId)) continue
            val poster = card.firstDescendant { it.hasClass("search-item-poster") }
                ?.firstDescendant { it.name == "img" }
                ?.attr("src")
                ?.let { JisuzhuijuProtocol.normalizePosterUrl(it) }
                .orEmpty()
            val categoryId = when (
                card.firstDescendant { it.hasClass("search-item-type") }?.cleanText()
            ) {
                "电影" -> JisuzhuijuSiteProfile.CATEGORY_MOVIE
                "电视剧", "剧集" -> JisuzhuijuSiteProfile.CATEGORY_TV
                "动漫" -> JisuzhuijuSiteProfile.CATEGORY_ANIME
                "综艺" -> JisuzhuijuSiteProfile.CATEGORY_VARIETY
                "短剧" -> JisuzhuijuSiteProfile.CATEGORY_SHORT
                else -> ""
            }
            val meta = searchTypeMeta(card)
            works.add(
                VodWorkSummary(
                    siteKey = JisuzhuijuSiteProfile.SITE_KEY,
                    workId = workId,
                    categoryId = categoryId,
                    title = title,
                    posterUrl = poster,
                    detailPageUrl = JisuzhuijuProtocol.detailPageUrl(workId).orEmpty(),
                    year = meta.year,
                    area = meta.area,
                    genres = meta.genres,
                ),
            )
        }
        return JisuzhuijuSearchParseResult(
            works = works,
            hasMore = works.isNotEmpty() && hasMore(root, page),
            totalCount = totalCount(root),
        )
    }

    private fun hasMore(root: JisuzhuijuHtmlNode, page: Int): Boolean {
        val pageData = root.descendants().firstOrNull { it.attr("id") == "pageData" } ?: return false
        val totalPages = pageData.attr("data-totalpages")?.trim()?.toIntOrNull() ?: return false
        return page < totalPages
    }

    private fun totalCount(root: JisuzhuijuHtmlNode): Int? {
        val match = TOTAL_RE.find(root.visibleText()) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private data class SearchMeta(
        val year: Int? = null,
        val area: String? = null,
        val genres: List<String> = emptyList(),
    )

    private fun searchTypeMeta(card: JisuzhuijuHtmlNode): SearchMeta {
        val item = card.descendants().firstOrNull { node ->
            node.hasClass("search-meta-item") &&
                node.firstDescendant { it.hasClass("search-meta-label") }
                    ?.cleanText()
                    ?.trimEnd('：', ':') == "类型"
        } ?: return SearchMeta()
        val raw = item.firstDescendant { it.hasClass("search-meta-value") }
            ?.cleanText()
            .orEmpty()
        if (raw.isBlank()) return SearchMeta()
        val parts = raw.split('·').map { it.trim() }
        val genres = parts.firstOrNull()
            ?.split(',', '，', '、')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val year = parts.getOrNull(1)
            ?.trim()
            ?.takeIf { YEAR_RE.matches(it) }
            ?.toIntOrNull()
        val area = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
        return SearchMeta(year = year, area = area, genres = genres)
    }

    private val YEAR_RE = Regex("""^(19|20)[0-9]{2}$""")
    private val TOTAL_RE = Regex("""共\s*(\d+)\s*个结果""")
}
