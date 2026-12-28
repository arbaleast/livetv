package com.livetv.android.data.vod.jisuzhuiju

import com.livetv.android.domain.vod.VodAsyncSourcesState
import com.livetv.android.domain.vod.VodDetailResult
import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodLoadError
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSiteError
import com.livetv.android.domain.vod.VodSourceAvailability
import com.livetv.android.domain.vod.VodSourceGroup
import com.livetv.android.domain.vod.VodWorkDetail
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** 极速追剧详情页纯解析器。 */
internal object JisuzhuijuDetailParser {

    @Suppress("UNUSED_PARAMETER")
    fun parseDetailPage(
        html: String,
        siteKey: String,
        workId: String,
        detailPageUrl: String,
    ): VodDetailResult {
        if (!JisuzhuijuProtocol.isDigits(workId)) return contractFailure()
        val root = JisuzhuijuHtml.parse(html)
        val title = root.descendants()
            .firstOrNull { it.name == "h1" && it.hasClass("detail-title") }
            ?.cleanText()
            .orEmpty()
        if (title.isBlank()) return contractFailure()

        val poster = root.descendants()
            .firstOrNull { it.hasClass("detail-poster-wrapper") }
            ?.firstDescendant { it.name == "img" }
            ?.attr("src")
            ?.let { JisuzhuijuProtocol.normalizePosterUrl(it) }
            .orEmpty()
        val synopsis = root.descendants()
            .firstOrNull { it.hasClass("synopsis-content") }
            ?.cleanText()
            .orEmpty()

        val tags = root.descendants()
            .filter { it.hasClass("tag-pill") }
            .map { it.cleanText() }
            .filter { it.isNotEmpty() }
            .toList()

        var year: Int? = null
        var area: String? = null
        var genres: List<String> = emptyList()
        for (item in root.descendants().filter { it.hasClass("meta-item") }) {
            val label = item.firstDescendant { it.hasClass("meta-label") }
                ?.cleanText()
                ?.trimEnd('：', ':')
                .orEmpty()
            val value = item.firstDescendant { it.hasClass("meta-value") }
                ?.cleanText()
                .orEmpty()
            if (value.isEmpty()) continue
            when (label) {
                "年份" -> if (YEAR_RE.matches(value)) year = value.toIntOrNull()
                "地区" -> area = value
                "类型" -> genres = value.split(',', '，', '、')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
            }
        }

        val mediaType = jsonLdMediaType(root) ?: return contractFailure()
        val isMovie = mediaType == "Movie"
        val tabNames = LinkedHashMap<String, String>()
        for (tab in root.descendants()) {
            if (tab.name != "button" || !tab.hasClass("source-tab")) continue
            val target = tab.attr("data-target") ?: continue
            if (target.isNotEmpty()) tabNames.putIfAbsent(target, tab.cleanText())
        }

        val groups = LinkedHashMap<String, MutableGroup>()
        val seenEpisodes = HashSet<Pair<String, String>>()
        val seenMovieSources = HashSet<String>()
        for (panel in root.descendants()) {
            if (panel.name != "div" || !panel.hasClass("source-panel")) continue
            val panelId = panel.attr("id") ?: continue
            if (panelId.isEmpty()) continue
            val displayName = tabNames[panelId].orEmpty()
            for (link in panel.descendants()) {
                if (link.name != "a" || !link.hasClass("episode-btn")) continue
                val parsed = JisuzhuijuProtocol.parsePlayHref(link.attr("href").orEmpty()) ?: continue
                if (parsed.workId != workId) continue
                val episodeTitle = link.cleanText()
                if (episodeTitle.isBlank()) continue
                if (isMovie && !seenMovieSources.add(parsed.playFrom)) continue
                if (!seenEpisodes.add(parsed.playFrom to parsed.index)) continue
                val playPageUrl =
                    JisuzhuijuProtocol.playPageUrl(workId, parsed.playFrom, parsed.index) ?: continue
                val group = groups.getOrPut(parsed.playFrom) {
                    MutableGroup(displayName = displayName)
                }
                group.episodes.add(
                    VodEpisode(
                        title = episodeTitle,
                        ref = VodEpisodeRef(
                            siteKey = siteKey,
                            workId = workId,
                            sourceId = parsed.playFrom,
                            episodeId = parsed.index,
                            playPageUrl = playPageUrl,
                            providerId = siteKey,
                        ),
                    ),
                )
            }
        }

        val sourceGroups = groups.map { (sourceId, group) ->
            VodSourceGroup(
                sourceId = sourceId,
                providerId = siteKey,
                displayName = group.displayName,
                availability = VodSourceAvailability.AVAILABLE,
                episodes = group.episodes,
            )
        }
        val primaryEpisodes = sourceGroups.firstOrNull()?.episodes.orEmpty()
        val seasons = if (primaryEpisodes.isEmpty()) {
            emptyList()
        } else {
            listOf(
                VodSeason(
                    seasonNumber = 1,
                    title = "第 1 季",
                    episodes = primaryEpisodes,
                    airYear = year,
                ),
            )
        }
        val sourceState = if (sourceGroups.isEmpty()) {
            VodAsyncSourcesState.Failed(VodSiteError.EmptyPlayableSources)
        } else {
            VodAsyncSourcesState.Loaded(sourceGroups)
        }
        val metaTags = LinkedHashSet<String>().apply {
            year?.let { add(it.toString()) }
            area?.let { add(it) }
            addAll(genres)
            addAll(tags)
        }.toList()
        return VodDetailResult.Success(
            VodWorkDetail(
                siteKey = siteKey,
                workId = workId,
                title = title,
                posterUrl = poster,
                synopsis = synopsis,
                seasons = seasons,
                metaTags = metaTags,
                year = year,
                area = area,
                genres = genres,
                tmdbRating = null,
                doubanRating = null,
                titleLogoUrl = null,
                verifiedAliases = emptyList(),
                sourcesState = sourceState,
            ),
        )
    }

    private class MutableGroup(
        val displayName: String,
        val episodes: MutableList<VodEpisode> = ArrayList(),
    )

    private fun jsonLdMediaType(root: JisuzhuijuHtmlNode): String? {
        for (script in root.descendants()) {
            if (script.name != "script") continue
            val type = script.attr("type").orEmpty().substringBefore(';').trim()
            if (!type.equals("application/ld+json", ignoreCase = true)) continue
            val value = runCatching { JSONTokener(script.text()).nextValue() }.getOrNull() ?: continue
            findMediaType(value)?.let { return it }
        }
        return null
    }

    private fun findMediaType(value: Any?): String? = when (value) {
        is JSONObject -> {
            val declared = mediaTypes(value.opt("@type"))
                .firstOrNull { it == "Movie" || it == "TVSeries" }
            declared ?: value.keys().asSequence()
                .mapNotNull { key -> findMediaType(value.opt(key)) }
                .firstOrNull()
        }
        is JSONArray -> (0 until value.length()).asSequence()
            .mapNotNull { index -> findMediaType(value.opt(index)) }
            .firstOrNull()
        else -> null
    }

    private fun mediaTypes(value: Any?): List<String> = when (value) {
        is String -> listOf(value)
        is JSONArray -> (0 until value.length()).mapNotNull {
            value.opt(it) as? String
        }
        else -> emptyList()
    }

    private fun contractFailure(): VodDetailResult.Failure =
        VodDetailResult.Failure(VodLoadError.PARSE, detailCode = "contract_mismatch")

    private val YEAR_RE = Regex("""^\d{4}$""")
}
