package com.livetv.android.data.vod.xifang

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

/** xifang 详情页纯解析器：标题、元数据、来源 tab 与剧集列表。 */
internal object XifangDetailParser {

    @Suppress("UNUSED_PARAMETER")
    fun parseDetailPage(
        html: String,
        siteKey: String,
        workId: String,
        detailPageUrl: String,
    ): VodDetailResult {
        if (!XifangProtocol.isDigits(workId)) return contractFailure()
        if (XifangProtocol.isMissingHint(html)) {
            return VodDetailResult.Failure(VodLoadError.UPSTREAM, detailCode = "not_found")
        }
        val root = XifangHtml.parse(html)
        val heading = root.firstDescendant { it.hasClass("module-info-heading") }
        val title = (heading?.firstDescendant { it.name == "h1" } ?: heading)?.cleanText().orEmpty()
        if (title.isBlank()) return contractFailure()

        val poster = root.firstDescendant { it.hasClass("module-info-poster") }
            ?.let(::posterFrom)
            .orEmpty()
        val synopsis = root.firstDescendant { it.hasClass("module-info-introduction-content") }
            ?.cleanText().orEmpty()

        val tagTexts = root.descendants()
            .filter { it.hasClass("module-info-tag-link") }
            .flatMap { container ->
                container.descendants()
                    .filter { it.name == "a" }
                    .map { it.cleanText() }
                    .filter { it.isNotBlank() }
            }
            .toList()
        var year: Int? = null
        var area: String? = null
        val extraTags = ArrayList<String>()
        for (tag in tagTexts) {
            if (year == null && YEAR_RE.matches(tag)) {
                year = tag.toIntOrNull()
            } else if (area == null) {
                area = tag
            } else {
                extraTags.add(tag)
            }
        }
        val genres = extraTags.flatMap { tag ->
            tag.split(Regex("[,，、]")).map { it.trim() }.filter { it.isNotEmpty() }
        }
        val metaTags = buildList {
            year?.let { add(it.toString()) }
            area?.let { add(it) }
            addAll(genres)
        }

        val tabs = root.descendants()
            .filter { it.hasClass("module-tab-item") && it.hasClass("tab-item") }
            .toList()
        val tabNames = tabs.map { tab ->
            val attr = tab.attrClean("data-dropdown-value")
            attr.ifEmpty {
                tab.firstDescendant { it.name == "span" }?.cleanText().orEmpty()
            }
        }
        val lists = root.descendants()
            .filter { it.hasClass("module-play-list") }
            .toList()
        val namesMatched = tabNames.size == lists.size

        val groups = ArrayList<VodSourceGroup>()
        val seenSids = HashSet<String>()
        val seenEpisodes = HashSet<Pair<String, String>>()
        for ((index, list) in lists.withIndex()) {
            var groupSid: String? = null
            val episodes = ArrayList<VodEpisode>()
            for (link in list.descendants().filter {
                it.name == "a" && it.hasClass("module-play-list-link")
            }) {
                val href = link.attr("href") ?: continue
                val parsed = XifangProtocol.parsePlayHref(href) ?: continue
                val (linkWorkId, sid, nid) = parsed
                if (XifangProtocol.normalizeDigits(linkWorkId) != XifangProtocol.normalizeDigits(workId)) continue
                if (groupSid == null) {
                    groupSid = sid
                } else if (groupSid != sid) {
                    continue
                }
                val episodeTitle = link.cleanText()
                if (episodeTitle.isBlank()) continue
                val pair = sid to nid
                if (!seenEpisodes.add(pair)) continue
                val sourceId = "sid-$sid"
                val episodeId = "nid-$nid"
                val playPageUrl = XifangProtocol.playPageUrl(workId, sid, nid) ?: continue
                episodes.add(
                    VodEpisode(
                        title = episodeTitle,
                        ref = VodEpisodeRef(
                            siteKey = siteKey,
                            workId = workId,
                            sourceId = sourceId,
                            episodeId = episodeId,
                            playPageUrl = playPageUrl,
                            providerId = siteKey,
                        ),
                    ),
                )
            }
            val sid = groupSid ?: continue
            if (!seenSids.add(sid) || episodes.isEmpty()) continue
            groups.add(
                VodSourceGroup(
                    sourceId = "sid-$sid",
                    providerId = siteKey,
                    displayName = if (namesMatched) tabNames.getOrElse(index) { "" } else "",
                    availability = VodSourceAvailability.AVAILABLE,
                    episodes = episodes,
                ),
            )
        }

        val primaryEpisodes = groups.firstOrNull()?.episodes.orEmpty()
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
        val sourcesState = if (groups.isEmpty()) {
            VodAsyncSourcesState.Failed(VodSiteError.EmptyPlayableSources)
        } else {
            VodAsyncSourcesState.Loaded(groups)
        }
        val detail = VodWorkDetail(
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
            doubanRating = null,
            tmdbRating = null,
            verifiedAliases = emptyList(),
            sourcesState = sourcesState,
        )
        return VodDetailResult.Success(detail)
    }

    private fun posterFrom(scope: XifangHtmlNode): String {
        val images = scope.descendants().filter { it.name == "img" }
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

    private fun contractFailure(): VodDetailResult.Failure =
        VodDetailResult.Failure(VodLoadError.PARSE, detailCode = "contract_mismatch")

    private val YEAR_RE = Regex("""^\d{4}$""")
}
