package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodEpisode
import com.livetv.android.domain.vod.VodEpisodeRef
import com.livetv.android.domain.vod.VodHttpMethod
import com.livetv.android.domain.vod.VodMetadata
import com.livetv.android.domain.vod.VodMetadataMerger
import com.livetv.android.domain.vod.VodMetadataSource
import com.livetv.android.domain.vod.VodRequestPolicy
import com.livetv.android.domain.vod.VodRequestStage
import com.livetv.android.domain.vod.VodSeason
import com.livetv.android.domain.vod.VodSiteEndpointConfig
import com.livetv.android.domain.vod.VodSiteError
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

/** 发现层作品摘要（数据层输出，不绑定底层播放源流地址）。 */
data class VodDiscoveryItem(
    val canonicalId: String,
    val mediaType: String,
    val metadata: VodMetadata,
    val tmdbId: String? = null,
    val doubanId: String? = null,
)

/** 发现层作品详情（含分季列表与归并后的元数据）。 */
data class VodDiscoveryDetail(
    val canonicalId: String,
    val mediaType: String,
    val metadata: VodMetadata,
    val seasons: List<VodSeason> = emptyList(),
    val tmdbId: String? = null,
    val doubanId: String? = null,
    val imdbId: String? = null,
)

sealed interface VodDiscoveryResult<out T> {
    data class Success<T>(val data: T, val fromCache: Boolean = false) : VodDiscoveryResult<T>
    data class Failure(val error: VodSiteError) : VodDiscoveryResult<Nothing>
}

/** 统一元数据发现接口：负责目录、搜索、详情与分季拉取，不解析播放流。 */
interface VodDiscoveryProvider {
    fun isConfigured(): Boolean
    fun discover(mediaType: String, page: Int = 1): VodDiscoveryResult<List<VodDiscoveryItem>>
    fun search(query: String, page: Int = 1): VodDiscoveryResult<List<VodDiscoveryItem>>
    fun loadDetail(mediaType: String, tmdbId: String): VodDiscoveryResult<VodDiscoveryDetail>
    fun loadSeason(tmdbId: String, seasonNumber: Int): VodDiscoveryResult<VodSeason>
}

/** 可选豆瓣元数据适配器接口；默认不把未经许可的抓取作为强依赖。 */
interface DoubanMetadataAdapter {
    fun fetchSupplement(tmdbId: String, titleHint: String?): VodMetadataSource?
}

/** 默认空实现：未启用豆瓣适配时返回 null，TMDB 独立降级正常工作。 */
object NoOpDoubanMetadataAdapter : DoubanMetadataAdapter {
    override fun fetchSupplement(tmdbId: String, titleHint: String?): VodMetadataSource? = null
}

/**
 * 基于 [PinnedHttp1ControlClient] 的 TMDB 元数据客户端。
 *
 * - `Authorization: Bearer` 仅发往经 [VodMetadataConfigStore] 校验的 TMDB API 精确主机；
 * - 响应缓存于 [VodMetadataDiskCache]（`cacheDir/vod_metadata/`），绝不落盘 Token 或流地址；
 * - 可选结合 [DoubanMetadataAdapter] 通过 [VodMetadataMerger] 做字段级归并。
 */
class TmdbMetadataClient(
    private val configStore: VodMetadataConfigStore,
    private val diskCache: VodMetadataDiskCache? = null,
    private val httpClient: PinnedHttp1ControlClient = PinnedHttp1ControlClient(),
    private val doubanAdapter: DoubanMetadataAdapter = NoOpDoubanMetadataAdapter,
) : VodDiscoveryProvider {

    override fun isConfigured(): Boolean = configStore.isConfigured()

    override fun discover(mediaType: String, page: Int): VodDiscoveryResult<List<VodDiscoveryItem>> {
        val safePage = page.coerceAtLeast(1)
        val normalized = mediaType.trim().lowercase()
        val (endpointType, extraQuery) = when (normalized) {
            "movie" -> "movie" to ""
            "tv" -> "tv" to ""
            "anime" -> "tv" to "&with_genres=16"
            "variety" -> "tv" to "&with_genres=10764|10767"
            else -> return VodDiscoveryResult.Failure(
                VodSiteError.ContractMismatch(VodRequestStage.CATALOG, "mediaType"),
            )
        }
        val cacheKey = "tmdb:discover:$normalized:$safePage"
        return fetchJson(
            pathAndQuery = "/discover/$endpointType?language=zh-CN&sort_by=popularity.desc&page=$safePage$extraQuery",
            stage = VodRequestStage.CATALOG,
            cacheKey = cacheKey,
        ) { json ->
            parseListItems(json.optJSONArray("results"), endpointType)
        }
    }

    override fun search(query: String, page: Int): VodDiscoveryResult<List<VodDiscoveryItem>> {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) return VodDiscoveryResult.Success(emptyList())
        val safePage = page.coerceAtLeast(1)
        val encoded = URLEncoder.encode(cleaned, Charsets.UTF_8.name())
        val cacheKey = "tmdb:search:$cleaned:$safePage"
        return fetchJson(
            pathAndQuery = "/search/multi?language=zh-CN&query=$encoded&page=$safePage",
            stage = VodRequestStage.CATALOG,
            cacheKey = cacheKey,
        ) { json ->
            parseListItems(json.optJSONArray("results"), fallbackMediaType = null)
        }
    }

    override fun loadDetail(mediaType: String, tmdbId: String): VodDiscoveryResult<VodDiscoveryDetail> {
        val type = normalizeMediaType(mediaType) ?: return VodDiscoveryResult.Failure(
            VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "mediaType"),
        )
        val id = normalizeNumericTmdbId(tmdbId) ?: return VodDiscoveryResult.Failure(
            VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "tmdbId"),
        )
        val cacheKey = "tmdb:detail:$type:$id"
        return fetchJson(
            pathAndQuery = "/$type/$id?language=zh-CN&append_to_response=external_ids,credits",
            stage = VodRequestStage.DETAIL,
            cacheKey = cacheKey,
        ) { json ->
            parseDetail(json, type, id)
        }
    }

    override fun loadSeason(tmdbId: String, seasonNumber: Int): VodDiscoveryResult<VodSeason> {
        val id = normalizeNumericTmdbId(tmdbId)
        if (id == null || seasonNumber < 0) {
            return VodDiscoveryResult.Failure(VodSiteError.ContractMismatch(VodRequestStage.DETAIL, "season"))
        }
        val cacheKey = "tmdb:season:$id:$seasonNumber"
        return fetchJson(
            pathAndQuery = "/tv/$id/season/$seasonNumber?language=zh-CN",
            stage = VodRequestStage.DETAIL,
            cacheKey = cacheKey,
        ) { json ->
            parseSeason(json, id, seasonNumber)
        }
    }

    private fun <T> fetchJson(
        pathAndQuery: String,
        stage: VodRequestStage,
        cacheKey: String,
        parser: (JSONObject) -> T,
    ): VodDiscoveryResult<T> {
        val token = configStore.getTmdbReadAccessToken()
            ?: return VodDiscoveryResult.Failure(VodSiteError.GeoOrRoleBlocked)
        val cached = diskCache?.get(cacheKey)
        if (cached != null) {
            val parsed = runCatching { parser(JSONObject(cached)) }.getOrNull()
            if (parsed != null) return VodDiscoveryResult.Success(parsed, fromCache = true)
            diskCache?.remove(cacheKey)
        }
        val baseUrl = configStore.effectiveApiBaseUrl()
        val host = runCatching { URI(baseUrl).host }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return VodDiscoveryResult.Failure(VodSiteError.TlsOrSafetyReject("invalid api base host"))
        val endpoint = VodSiteEndpointConfig(
            baseUrl = baseUrl,
            categoryPaths = emptyMap(),
            exactSiteHeaderHosts = setOf(host),
        )
        val policy = VodRequestPolicy(
            stage = stage,
            method = VodHttpMethod.GET,
            siteHeaders = linkedMapOf(
                "Authorization" to "Bearer $token",
                "Accept" to "application/json",
                "Accept-Encoding" to "gzip",
            ),
            followRedirects = false,
            timeoutMs = TMDB_REQUEST_TIMEOUT_MS,
        )
        val url = "$baseUrl$pathAndQuery"
        var result = httpClient.execute(url, policy, endpoint)
        if (result is ControlHttpResult.Failure &&
            (result.error is VodSiteError.Timeout || result.error == VodSiteError.NetworkUnavailable)
        ) {
            result = httpClient.execute(url, policy, endpoint)
        }
        return when (val finalResult = result) {
            is ControlHttpResult.Failure -> VodDiscoveryResult.Failure(finalResult.error)
            is ControlHttpResult.Success -> {
                val body = finalResult.response.body
                val parsed = runCatching { parser(JSONObject(body)) }.getOrElse {
                    return VodDiscoveryResult.Failure(VodSiteError.ContractMismatch(stage, "json"))
                }
                diskCache?.put(cacheKey, body)
                VodDiscoveryResult.Success(parsed, fromCache = false)
            }
        }
    }

    private fun parseListItems(array: JSONArray?, fallbackMediaType: String?): List<VodDiscoveryItem> {
        if (array == null) return emptyList()
        val imageBase = configStore.effectiveImageBaseUrl()
        val out = ArrayList<VodDiscoveryItem>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val type = fallbackMediaType ?: normalizeMediaType(obj.optString("media_type")) ?: continue
            val id = obj.optInt("id", -1).takeIf { it > 0 }?.toString() ?: continue
            val tmdbSource = toMetadataSource(obj, type, imageBase)
            val merged = VodMetadataMerger.merge(tmdbSource, null) ?: continue
            out += VodDiscoveryItem(
                canonicalId = "tmdb:$type:$id",
                mediaType = type,
                metadata = merged,
                tmdbId = id,
            )
        }
        return out
    }

    private fun parseDetail(obj: JSONObject, mediaType: String, tmdbId: String): VodDiscoveryDetail {
        val imageBase = configStore.effectiveImageBaseUrl()
        val tmdbSource = toMetadataSource(obj, mediaType, imageBase)
        val doubanSupplement = doubanAdapter.fetchSupplement(tmdbId, tmdbSource.titleZh)
        val merged = VodMetadataMerger.merge(tmdbSource, doubanSupplement)
            ?: throw IllegalArgumentException("missing title in tmdb detail")
        val seasons = mutableListOf<VodSeason>()
        val seasonsArr = obj.optJSONArray("seasons")
        if (seasonsArr != null) {
            for (i in 0 until seasonsArr.length()) {
                val s = seasonsArr.optJSONObject(i) ?: continue
                val num = s.optInt("season_number", -1)
                if (num < 0) continue
                val name = s.optString("name").trim().ifEmpty { "第 $num 季" }
                val poster = s.optString("poster_path").trim()
                    .takeIf { it.startsWith("/") }
                    ?.let { "$imageBase/w500$it" }
                    .orEmpty()
                seasons += VodSeason(
                    seasonNumber = num,
                    title = name,
                    posterUrl = poster,
                    isSpecial = num == 0,
                )
            }
        }
        val imdbId = obj.optJSONObject("external_ids")
            ?.optString("imdb_id")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return VodDiscoveryDetail(
            canonicalId = "tmdb:$mediaType:$tmdbId",
            mediaType = mediaType,
            metadata = merged,
            seasons = seasons,
            tmdbId = tmdbId,
            imdbId = imdbId,
        )
    }

    private fun parseSeason(obj: JSONObject, tmdbId: String, seasonNumber: Int): VodSeason {
        val imageBase = configStore.effectiveImageBaseUrl()
        val title = optCleanString(obj, "name") ?: "第 $seasonNumber 季"
        val poster = optCleanString(obj, "poster_path")
            ?.takeIf { it.startsWith("/") }
            ?.let { "$imageBase/w500$it" }
            .orEmpty()
        val epArray = obj.optJSONArray("episodes")
        val episodes = ArrayList<VodEpisode>(epArray?.length() ?: 0)
        if (epArray != null) {
            for (i in 0 until epArray.length()) {
                val ep = epArray.optJSONObject(i) ?: continue
                val epNum = ep.optInt("episode_number", -1)
                if (epNum < 1) continue
                val epName = optCleanString(ep, "name") ?: "第 $epNum 集"
                episodes += VodEpisode(
                    title = epName,
                    ref = VodEpisodeRef(
                        siteKey = "tmdb",
                        workId = tmdbId,
                        sourceId = "s$seasonNumber",
                        episodeId = "s${seasonNumber}e$epNum",
                        playPageUrl = null,
                        providerId = "tmdb",
                    ),
                )
            }
        }
        return VodSeason(
            seasonNumber = seasonNumber,
            title = title,
            posterUrl = poster,
            isSpecial = seasonNumber == 0,
            episodes = episodes,
        )
    }

    private fun optCleanString(obj: JSONObject, key: String): String? {
        if (obj.isNull(key)) return null
        return obj.optString(key, "").trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    private fun normalizeNumericTmdbId(raw: String?): String? {
        val candidate = raw?.trim()?.substringAfterLast(':')?.trim().orEmpty()
        return candidate.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun toMetadataSource(obj: JSONObject, mediaType: String, imageBase: String): VodMetadataSource {
        val title = if (mediaType == "tv") obj.optString("name") else obj.optString("title")
        val originalTitle = if (mediaType == "tv") obj.optString("original_name") else obj.optString("original_title")
        val releaseDate = if (mediaType == "tv") obj.optString("first_air_date") else obj.optString("release_date")
        val posterPath = obj.optString("poster_path").trim().takeIf { it.startsWith("/") }
        val backdropPath = obj.optString("backdrop_path").trim().takeIf { it.startsWith("/") }
        val regions = obj.optJSONArray("origin_country")
        val region = if (regions != null && regions.length() > 0) regions.optString(0) else null
        val cast = buildList {
            val castArr = obj.optJSONObject("credits")?.optJSONArray("cast")
            if (castArr != null) {
                for (i in 0 until minOf(castArr.length(), 10)) {
                    val name = castArr.optJSONObject(i)?.optString("name")?.trim()
                    if (!name.isNullOrEmpty()) add(name)
                }
            }
        }
        val vote = obj.optDouble("vote_average", 0.0).takeIf { it > 0.0 }
        return VodMetadataSource(
            titleZh = title.trim().ifEmpty { null },
            originalTitle = originalTitle.trim().ifEmpty { null },
            posterUrl = posterPath?.let { "$imageBase/w500$it" },
            backdropUrl = backdropPath?.let { "$imageBase/w1280$it" },
            releaseDate = releaseDate.trim().ifEmpty { null },
            region = region?.trim()?.ifEmpty { null },
            castAndCrew = cast,
            synopsis = obj.optString("overview").trim().ifEmpty { null },
            rating = vote,
        )
    }

    private fun normalizeMediaType(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "movie" -> "movie"
        "tv" -> "tv"
        else -> null
    }

    companion object {
        private const val TMDB_REQUEST_TIMEOUT_MS = 15_000
    }
}
