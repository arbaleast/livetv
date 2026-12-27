package com.livetv.android.data.vod.xifang

import com.livetv.android.domain.vod.VodPageResult
import com.livetv.android.domain.vod.VodSearchPageResult
import com.livetv.android.domain.vod.VodWorkSummary

/** xifang 分类页与搜索页纯解析器。 */
internal object XifangCatalogParser {

    fun parseCategoryPage(
        html: String,
        siteKey: String,
        categoryId: String,
        page: Int,
    ): VodPageResult {
        val root = XifangHtml.parse(html)
        val seen = HashSet<String>()
        val works = ArrayList<VodWorkSummary>()
        val cards = root.descendants().filter {
            it.name == "a" && it.hasClass("module-poster-item") && it.hasClass("module-item")
        }
        for (card in cards) {
            val item = parseCategoryCard(card, siteKey, categoryId) ?: continue
            if (seen.add(item.workId)) works.add(item)
        }
        return VodPageResult.Success(page = page, works = works, hasMore = hasMore(root, page))
    }

    fun parseSearchPage(
        html: String,
        siteKey: String,
        page: Int,
    ): VodSearchPageResult {
        val root = XifangHtml.parse(html)
        val seen = HashSet<String>()
        val works = ArrayList<VodWorkSummary>()
        val cards = root.descendants().filter {
            it.hasClass("module-card-item") && it.hasClass("module-item")
        }
        for (card in cards) {
            val item = parseSearchCard(card, siteKey) ?: continue
            if (seen.add(item.workId)) works.add(item)
        }
        return VodSearchPageResult.Success(
            page = page,
            works = works,
            hasMore = hasMore(root, page),
            totalCount = null,
        )
    }

    private fun parseCategoryCard(
        card: XifangHtmlNode,
        siteKey: String,
        categoryId: String,
    ): VodWorkSummary? {
        val href = card.attr("href") ?: return null
        val workId = XifangProtocol.parseDetailHref(href) ?: return null
        val detailUrl = XifangProtocol.detailPageUrl(workId) ?: return null
        val title = card.attrClean("title").ifEmpty {
            card.firstDescendant { it.hasClass("module-poster-item-title") }?.cleanText().orEmpty()
        }
        if (title.isBlank()) return null
        val badge = card.firstDescendant { it.hasClass("module-item-note") }?.cleanText().orEmpty()
        val rating = card.firstDescendant { it.hasClass("module-item-douban") }?.cleanText()?.let(::parseDoubanRating)
        return VodWorkSummary(
            siteKey = siteKey,
            workId = workId,
            categoryId = categoryId,
            title = title,
            posterUrl = posterFrom(card),
            detailPageUrl = detailUrl,
            badgeText = badge,
            doubanRating = rating,
        )
    }

    private fun parseSearchCard(card: XifangHtmlNode, siteKey: String): VodWorkSummary? {
        val href = searchHref(card) ?: return null
        val workId = XifangProtocol.parseDetailHref(href) ?: return null
        val detailUrl = XifangProtocol.detailPageUrl(workId) ?: return null
        val title = card.firstDescendant { it.hasClass("module-card-item-title") }?.cleanText().orEmpty()
        if (title.isBlank()) return null
        val badge = card.firstDescendant { it.hasClass("module-item-note") }?.cleanText().orEmpty()
        val rating = card.firstDescendant { it.hasClass("module-item-douban") }?.cleanText()?.let(::parseDoubanRating)
        val label = card.firstDescendant { it.hasClass("module-card-item-class") }?.cleanText().orEmpty()
        val meta = card.firstDescendant { it.hasClass("module-info-item-content") }?.cleanText().orEmpty()
        val parsedMeta = parseSearchMeta(meta)
        return VodWorkSummary(
            siteKey = siteKey,
            workId = workId,
            categoryId = categoryIdForSearchLabel(label),
            title = title,
            posterUrl = posterFrom(card),
            detailPageUrl = detailUrl,
            badgeText = badge,
            year = parsedMeta.year,
            area = parsedMeta.area,
            genres = parsedMeta.genres,
            doubanRating = rating,
        )
    }

    private fun searchHref(card: XifangHtmlNode): String? {
        card.firstDescendant { it.name == "a" && it.hasClass("module-card-item-poster") }?.attr("href")
            ?.let { return it }
        val titleNode = card.firstDescendant { it.hasClass("module-card-item-title") }
        titleNode?.firstDescendant { it.name == "a" }?.attr("href")?.let { return it }
        if (titleNode?.name == "a") titleNode.attr("href")?.let { return it }
        return null
    }

    private fun posterFrom(card: XifangHtmlNode): String {
        val images = card.descendants().filter { it.name == "img" }
        for (img in images) {
            val original = img.attr("data-original")?.takeIf { it.isNotBlank() }
            if (original != null) {
                val normalized = XifangProtocol.normalizePosterUrl(original)
                if (normalized.isNotBlank()) return normalized
                return ""
            }
            val raw = img.attr("src")?.takeIf { it.isNotBlank() } ?: continue
            val normalized = XifangProtocol.normalizePosterUrl(raw)
            if (normalized.isNotBlank()) return normalized
        }
        return ""
    }

    private fun parseDoubanRating(text: String): Double? =
        Regex("""豆瓣\s*[:：]\s*([0-9]+(?:\.[0-9]+)?)\s*分?""").find(text)?.groupValues?.get(1)?.toDoubleOrNull()

    private fun parseSearchMeta(text: String): SearchMeta {
        val parts = text.split('/').map { it.trim() }
        val year = parts.getOrNull(0)?.takeIf { Regex("""^\d{4}$""").matches(it) }?.toIntOrNull()
        if (year == null) return SearchMeta(null, null, emptyList())
        val area = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
        val genres = parts.getOrNull(2)?.takeIf { parts.size >= 3 }
            ?.split(Regex("[,，、]"))
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        return SearchMeta(year, area, genres)
    }

    private fun categoryIdForSearchLabel(label: String): String = when (label) {
        "电影" -> "dianying"
        "剧集", "电视剧" -> "dianshiju"
        "动漫" -> "dongman"
        "综艺" -> "zongyi"
        "短剧" -> "duanju"
        else -> ""
    }

    private fun hasMore(root: XifangHtmlNode, page: Int): Boolean {
        val region = root.firstDescendant { it.attr("id") == "page" } ?: root
        var maxPage: Int? = null
        for (node in region.descendants()) {
            if (!node.hasClass("page-link")) continue
            val parsed = pageNumber(node) ?: continue
            maxPage = maxOf(maxPage ?: parsed, parsed)
        }
        return (maxPage ?: page) > page
    }

    private fun pageNumber(node: XifangHtmlNode): Int? {
        val title = node.attr("title").orEmpty()
        Regex("""第\s*(\d+)\s*页""").find(title)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        node.cleanText().toIntOrNull()?.let { return it }
        val href = node.attr("href").orEmpty()
        val path = runCatching { java.net.URI(href).rawPath }.getOrNull()
            ?: href.substringBefore('?').substringBefore('#')
        return Regex("""-(\d+)---\.html$""").find(path)?.groupValues?.get(1)?.toIntOrNull()
    }

    private data class SearchMeta(
        val year: Int?,
        val area: String?,
        val genres: List<String>,
    )
}
