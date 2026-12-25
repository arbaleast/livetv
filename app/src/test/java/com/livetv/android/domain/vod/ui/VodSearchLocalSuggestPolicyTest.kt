package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VodSearchLocalSuggestPolicyTest {

    private fun suggest(
        query: String,
        history: List<String> = emptyList(),
        favorites: List<VodSearchSuggestEntry> = emptyList(),
        watchHistory: List<VodSearchSuggestEntry> = emptyList(),
        catalog: List<VodSearchSuggestEntry> = emptyList(),
    ) = VodSearchLocalSuggestPolicy.suggest(query, history, favorites, watchHistory, catalog)

    @Test
    fun `blank query produces no suggestions`() {
        assertTrue(suggest("   ").isEmpty())
        assertTrue(suggest("").isEmpty())
    }

    @Test
    fun `source priority is history then favorite then watch then catalog`() {
        val result = suggest(
            query = "三",
            history = listOf("三体"),
            favorites = listOf(VodSearchSuggestEntry("三体动画", "anime")),
            watchHistory = listOf(VodSearchSuggestEntry("三体剧集", "tv")),
            catalog = listOf(VodSearchSuggestEntry("三体电影", "movie")),
        )

        assertEquals(listOf("三体", "三体动画", "三体剧集", "三体电影"), result.map { it.title })
        assertEquals(
            listOf("历史", "收藏 · 动漫", "观看 · 剧集", "片库 · 电影"),
            result.map { it.label },
        )
    }

    @Test
    fun `prefix match sorts before substring within the same source`() {
        val result = suggest(
            query = "地球",
            catalog = listOf(
                VodSearchSuggestEntry("地球", "anime"),
                VodSearchSuggestEntry("流浪地球", "movie"),
                VodSearchSuggestEntry("地球脉动", "tv"),
            ),
        )

        assertEquals(listOf("地球", "地球脉动", "流浪地球"), result.map { it.title })
    }

    @Test
    fun `dedupe ignores case and whitespace while keeping first source`() {
        val result = suggest(
            query = " dune ",
            history = listOf("Dune"),
            favorites = listOf(VodSearchSuggestEntry("dune", "movie")),
            catalog = listOf(VodSearchSuggestEntry("  DUNE  ", "tv")),
        )

        assertEquals(1, result.size)
        assertEquals("Dune", result.single().title)
        assertEquals("历史", result.single().label)
        assertEquals("", result.single().typeLabel)
    }

    @Test
    fun `titles are cleaned and capped at eight suggestions`() {
        val catalog = (1..12).map {
            VodSearchSuggestEntry("测试  片名$it", "movie")
        }

        val result = suggest(query = "测试", catalog = catalog)

        assertEquals(VodSearchLocalSuggestPolicy.MAX_SUGGESTIONS, result.size)
        assertEquals("测试 片名1", result.first().title)
    }

    @Test
    fun `unknown media type falls back to generic label`() {
        val result = suggest(
            query = "未知",
            favorites = listOf(VodSearchSuggestEntry("未知作品", "")),
        )

        assertEquals("收藏 · 影视", result.single().label)
    }
}
