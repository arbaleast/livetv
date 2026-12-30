package com.livetv.android.data.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 3 严格匹配器：P1/P2/P3/P4、媒体隔离、首季过滤与短词黑名单。 */
class DoubanMatcherTest {

    private fun anchor(
        mediaType: String = "movie",
        titleZh: String? = "测试片名",
        originalTitle: String? = "Test Original",
        year: Int? = 2020,
        imdbId: String? = null,
        directors: List<String> = emptyList(),
        actors: List<String> = emptyList(),
        zhTitles: List<String> = listOfNotNull(titleZh),
    ) = DoubanMatchAnchor(
        workKey = "movie:100",
        mediaType = mediaType,
        tmdbId = "100",
        titleZh = titleZh,
        originalTitle = originalTitle,
        year = year,
        imdbId = imdbId,
        directors = directors,
        actors = actors,
        releaseDate = year?.toString(),
        tmdbFingerprint = "fp",
        matcherVersion = 1,
        zhTitles = zhTitles,
        casts = actors,
    )

    private fun candidate(
        id: String = "1292052",
        mediaType: DoubanMediaType = DoubanMediaType.MOVIE,
        title: String = "测试片名",
        originalTitle: String? = null,
        aka: List<String> = emptyList(),
        year: Int? = 2020,
        directors: List<String> = emptyList(),
        actors: List<String> = emptyList(),
        imdbId: String? = null,
    ) = DoubanSearchCandidate(
        doubanId = id,
        mediaType = mediaType,
        title = title,
        originalTitle = originalTitle,
        aka = aka,
        year = year,
        directors = directors,
        actors = actors,
        imdbId = imdbId,
    )

    private fun subject(id: String, imdbId: String?) = DoubanRawSubject(
        doubanId = id,
        mediaType = DoubanMediaType.MOVIE,
        title = "测试片名",
        imdbId = imdbId,
    )

    @Test
    fun `p1 matches direct imdb id without detail lookup`() {
        var lookupCalls = 0
        val result = DoubanMatcher.match(
            anchor = anchor(imdbId = "tt0111161"),
            candidates = listOf(
                candidate(id = "1001", imdbId = "tt0111161"),
                candidate(id = "1002", title = "别片"),
            ),
            detailLookup = {
                lookupCalls++
                DoubanTransportResult.NotFound
            },
        )
        assertTrue(result is DoubanMatchResult.Matched)
        assertEquals("P1", (result as DoubanMatchResult.Matched).matchLevel)
        assertEquals("1001", result.candidate.doubanId)
        assertEquals(0, lookupCalls)
    }

    @Test
    fun `p1 checks at most top two details and stops at first match`() {
        val calls = mutableListOf<String>()
        val result = DoubanMatcher.match(
            anchor = anchor(imdbId = "tt0111161"),
            candidates = listOf(
                candidate(id = "1001"),
                candidate(id = "1002"),
                candidate(id = "1003"),
            ),
            detailLookup = { id ->
                calls += id
                when (id) {
                    "1001" -> DoubanTransportResult.SubjectSuccess(subject(id, "tt9999999"))
                    "1002" -> DoubanTransportResult.SubjectSuccess(subject(id, "tt0111161"))
                    else -> DoubanTransportResult.SubjectSuccess(subject(id, "tt0111161"))
                }
            },
        )
        assertTrue(result is DoubanMatchResult.Matched)
        assertEquals("P1", (result as DoubanMatchResult.Matched).matchLevel)
        assertEquals("1002", result.candidate.doubanId)
        assertEquals(listOf("1001", "1002"), calls)

        val firstCalls = mutableListOf<String>()
        val firstHit = DoubanMatcher.match(
            anchor = anchor(imdbId = "tt0111161"),
            candidates = listOf(candidate(id = "1001"), candidate(id = "1002")),
            detailLookup = { id ->
                firstCalls += id
                DoubanTransportResult.SubjectSuccess(subject(id, "tt0111161"))
            },
        )
        assertTrue(firstHit is DoubanMatchResult.Matched)
        assertEquals(listOf("1001"), firstCalls)
    }

    @Test
    fun `p2 matches normalized chinese title and alternative title with year tolerance`() {
        val result = DoubanMatcher.match(
            anchor = anchor(
                titleZh = "肖申克的救赎",
                originalTitle = "The Shawshank Redemption",
                year = 1994,
                zhTitles = listOf("肖申克的救赎", "月黑高飛"),
            ),
            candidates = listOf(
                candidate(
                    id = "1292052",
                    title = "月黑高飛",
                    originalTitle = "The Shawshank Redemption",
                    year = 1995,
                ),
            ),
        )
        assertTrue(result is DoubanMatchResult.Matched)
        assertEquals("P2", (result as DoubanMatchResult.Matched).matchLevel)
        assertEquals("1292052", result.candidate.doubanId)

        val viaAka = DoubanMatcher.match(
            anchor = anchor(
                titleZh = "肖申克的救赎",
                originalTitle = "The Shawshank Redemption",
                year = 1994,
            ),
            candidates = listOf(
                candidate(
                    id = "1292052",
                    title = "刺激1995",
                    aka = listOf("肖申克的救赎"),
                    year = 1994,
                ),
            ),
        )
        assertTrue(viaAka is DoubanMatchResult.Matched)
        assertEquals("P2", (viaAka as DoubanMatchResult.Matched).matchLevel)
    }

    @Test
    fun `p2 rejects year gap multiple candidates and director original veto`() {
        val yearGap = DoubanMatcher.match(
            anchor = anchor(titleZh = "同名片", originalTitle = "Same", year = 2000),
            candidates = listOf(candidate(title = "同名片", originalTitle = "Same", year = 2003)),
        )
        assertTrue(yearGap is DoubanMatchResult.NotFound)

        val multiple = DoubanMatcher.match(
            anchor = anchor(titleZh = "同名片", originalTitle = "Same", year = 2000),
            candidates = listOf(
                candidate(id = "1", title = "同名片", year = 2000),
                candidate(id = "2", title = "同名片", year = 2001),
            ),
        )
        assertTrue(multiple is DoubanMatchResult.Ambiguous)

        val veto = DoubanMatcher.match(
            anchor = anchor(
                titleZh = "同名片",
                originalTitle = "Original A",
                year = 2000,
                directors = listOf("导演 A"),
            ),
            candidates = listOf(
                candidate(
                    title = "同名片",
                    originalTitle = "Original B",
                    year = 2000,
                    directors = listOf("导演 B"),
                ),
            ),
        )
        assertTrue(veto is DoubanMatchResult.Ambiguous)
    }

    @Test
    fun `p3 matches original title and enforces short word intersection`() {
        val matched = DoubanMatcher.match(
            anchor = anchor(titleZh = "中文名", originalTitle = "The Original", year = 2000),
            candidates = listOf(
                candidate(id = "2001", title = "别的名字", originalTitle = "The Original", year = 2000),
            ),
        )
        assertTrue(matched is DoubanMatchResult.Matched)
        assertEquals("P3", (matched as DoubanMatchResult.Matched).matchLevel)

        val shortRejected = DoubanMatcher.match(
            anchor = anchor(titleZh = "飞屋环游记", originalTitle = "Up", year = 2009),
            candidates = listOf(
                candidate(id = "3001", title = "Up", originalTitle = "Up", year = 2009),
            ),
        )
        assertTrue(shortRejected is DoubanMatchResult.Ambiguous)

        val shortAllowed = DoubanMatcher.match(
            anchor = anchor(
                titleZh = "飞屋环游记",
                originalTitle = "Up",
                year = 2009,
                actors = listOf("卡尔"),
            ),
            candidates = listOf(
                candidate(
                    id = "3001",
                    title = "Up",
                    originalTitle = "Up",
                    year = 2009,
                    actors = listOf("卡尔"),
                ),
            ),
        )
        assertTrue(shortAllowed is DoubanMatchResult.Matched)
        assertEquals("P3", (shortAllowed as DoubanMatchResult.Matched).matchLevel)

        val numericRejected = DoubanMatcher.match(
            anchor = anchor(titleZh = "末日", originalTitle = "2012", year = 2009),
            candidates = listOf(
                candidate(id = "3002", title = "2012", originalTitle = "2012", year = 2009),
            ),
        )
        assertTrue(numericRejected is DoubanMatchResult.Ambiguous)
    }

    @Test
    fun `media type and non first season candidates are hard filtered`() {
        val nonFirst = listOf(
            candidate(id = "1", mediaType = DoubanMediaType.MOVIE, title = "暗黑", year = 2017),
            candidate(id = "2", mediaType = DoubanMediaType.TV, title = "暗黑 第二季", year = 2017),
            candidate(id = "3", mediaType = DoubanMediaType.TV, title = "Dark Season 2", year = 2017),
            candidate(id = "4", mediaType = DoubanMediaType.TV, title = "Dark S02", year = 2017),
            candidate(id = "5", mediaType = DoubanMediaType.TV, title = "Dark Part 2", year = 2017),
        )
        val rejected = DoubanMatcher.match(
            anchor = anchor(
                mediaType = "tv",
                titleZh = "暗黑",
                originalTitle = "Dark",
                year = 2017,
                zhTitles = listOf("暗黑"),
            ),
            candidates = nonFirst,
        )
        assertTrue(rejected is DoubanMatchResult.NotFound)

        val firstSeason = DoubanMatcher.match(
            anchor = anchor(
                mediaType = "tv",
                titleZh = "暗黑",
                originalTitle = "Dark",
                year = 2017,
                zhTitles = listOf("暗黑"),
            ),
            candidates = nonFirst + candidate(
                id = "6",
                mediaType = DoubanMediaType.TV,
                title = "暗黑",
                originalTitle = "Dark",
                year = 2017,
            ),
        )
        assertTrue(firstSeason is DoubanMatchResult.Matched)
        assertEquals("6", (firstSeason as DoubanMatchResult.Matched).candidate.doubanId)
    }

    @Test
    fun `p4 never binds substring or fuzzy title only`() {
        val result = DoubanMatcher.match(
            anchor = anchor(
                titleZh = "The Matrix",
                originalTitle = "The Matrix",
                year = 1999,
                zhTitles = listOf("The Matrix"),
            ),
            candidates = listOf(
                candidate(id = "1", title = "Matrix", originalTitle = "Matrix", year = 1999),
                candidate(id = "2", title = "The Matrix Reloaded", originalTitle = "The Matrix Reloaded", year = 2003),
            ),
        )
        assertTrue(result is DoubanMatchResult.NotFound)
    }

    @Test
    fun `detail check candidate ids returns top two filtered ids only`() {
        val anchor = anchor(mediaType = "movie", imdbId = "tt0111161")
        val ids = DoubanMatcher.detailCheckCandidateIds(
            anchor,
            listOf(
                candidate(id = "1", mediaType = DoubanMediaType.MOVIE),
                candidate(id = "2", mediaType = DoubanMediaType.MOVIE),
                candidate(id = "3", mediaType = DoubanMediaType.MOVIE),
                candidate(id = "4", mediaType = DoubanMediaType.TV),
            ),
        )
        assertEquals(listOf("1", "2"), ids)
        assertNotNull(anchor)
    }
}
