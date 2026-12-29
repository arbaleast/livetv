package com.livetv.android.data.vod.lxyy

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LxyyPayloadParserTest {

    private fun searchRow(
        source: String,
        id: String,
        name: String,
        year: String? = "2023",
        type: String = "国产剧",
        area: String = "大陆",
        pic: String? = null,
    ): String = buildString {
        append("{")
        append("\"source\":${JSONObject.quote(source)},")
        append("\"id\":${JSONObject.quote(id)},")
        append("\"name\":${JSONObject.quote(name)},")
        if (year != null) append("\"year\":${JSONObject.quote(year)},")
        append("\"type\":${JSONObject.quote(type)},")
        append("\"area\":${JSONObject.quote(area)}")
        if (pic != null) append(",\"pic\":${JSONObject.quote(pic)}")
        append("}")
    }

    private fun searchBody(vararg rows: String, partial: Boolean = false): String =
        """{"success":true,"partial":$partial,"results":[${rows.joinToString(",")}]}"""

    private fun detailBody(
        source: String = "mj",
        id: String = "m1",
        episodes: String,
    ): String =
        """{"success":true,"details":[{"source":"$source","id":"$id","name":"三体","type":"国产剧","year":"2023","area":"大陆","content":"简介","pic":"https://img.example.invalid/p.jpg","episodes":$episodes}]}"""

    @Test
    fun `search groups rows by identity and skips unusable direct sources`() {
        val body = searchBody(
            searchRow("jl", "j1", "三体 第1季", area = "大陆"),
            searchRow("mj", "m1", "三体 第1季", area = "大陆"),
            searchRow("qilin", "q1", "三体 第1季", area = "大陆"),
        )

        val parsed = LxyyPayloadParser.parseSearch(body) as LxyyParseResult.Success
        assertFalse(parsed.partial)
        val group = parsed.value.single()
        assertEquals("三体", group.key.normalizedTitle)
        assertEquals(1, group.key.season)
        assertEquals(2023, group.key.year)
        assertEquals(LxyyMediaType.SERIES, group.key.mediaType)
        assertNotNull(LxyyProtocol.decodeWorkId(group.workId))
        assertEquals(listOf("mj"), group.usableRows().map { it.source })
        assertTrue(group.isVisible())
        assertEquals(listOf("mj", "jl", "qilin"), group.orderedRows().map { it.source })
    }

    @Test
    fun `duplicate upstream ids or excluded-only rows hide a source group`() {
        val duplicated = LxyyPayloadParser.parseSearch(
            searchBody(
                searchRow("mj", "1", "作品"),
                searchRow("mj", "2", "作品"),
                searchRow("360zy", "3", "作品"),
            ),
        ) as LxyyParseResult.Success
        assertEquals(listOf("360zy"), duplicated.value.single().usableRows().map { it.source })

        val excludedOnly = LxyyPayloadParser.parseSearch(
            searchBody(
                searchRow("jl", "8", "作品A"),
                searchRow("dytt", "9", "作品B"),
                searchRow("fy", "10", "作品C"),
            ),
        ) as LxyyParseResult.Success
        assertEquals(3, excludedOnly.value.size)
        assertTrue(excludedOnly.value.all { it.isVisible().not() })
        assertTrue(excludedOnly.value.all { it.usableRows().isEmpty() })
    }

    @Test
    fun `missing year and different media types form separate groups`() {
        val parsed = LxyyPayloadParser.parseSearch(
            searchBody(
                searchRow("mj", "1", "同名作品", year = "2023", type = "电影"),
                searchRow("360zy", "2", "同名作品", year = null, type = "电影"),
                searchRow("ik", "3", "同名作品", year = "2023", type = "国产剧"),
            ),
        ) as LxyyParseResult.Success

        assertEquals(setOf(2023 to LxyyMediaType.MOVIE, 2023 to LxyyMediaType.SERIES, null to LxyyMediaType.MOVIE), parsed.value.map { it.key.year to it.key.mediaType }.toSet())
    }

    @Test
    fun `unknown type merges into the only explicit type but stays unknown when mixed`() {
        val onlyMovie = LxyyPayloadParser.parseSearch(
            searchBody(
                searchRow("mj", "1", "作品", type = "电影"),
                searchRow("360zy", "2", "作品", type = "其他"),
            ),
        ) as LxyyParseResult.Success
        assertEquals(1, onlyMovie.value.size)
        assertEquals(LxyyMediaType.MOVIE, onlyMovie.value.single().key.mediaType)

        val mixed = LxyyPayloadParser.parseSearch(
            searchBody(
                searchRow("mj", "1", "作品", type = "电影"),
                searchRow("360zy", "2", "作品", type = "国产剧"),
                searchRow("ik", "3", "作品", type = "其他"),
            ),
        ) as LxyyParseResult.Success
        assertEquals(
            setOf(LxyyMediaType.MOVIE, LxyyMediaType.SERIES, LxyyMediaType.UNKNOWN),
            mixed.value.map { it.key.mediaType }.toSet(),
        )
    }

    @Test
    fun `partial envelope and aggregate errors are distinguished`() {
        val partial = LxyyPayloadParser.parseSearch(
            searchBody(searchRow("mj", "1", "作品"), partial = true),
        ) as LxyyParseResult.Success
        assertTrue(partial.partial)

        val captcha = LxyyPayloadParser.parseSearch("""{"success":false,"need_captcha":true}""")
        assertEquals(LxyyParseResult.Rejected("need_captcha"), captcha)

        val rejected = LxyyPayloadParser.parseSearch("""{"success":false}""")
        assertEquals(LxyyParseResult.Rejected("upstream_rejected"), rejected)

        assertTrue(LxyyPayloadParser.parseSearch("not-json") is LxyyParseResult.Invalid)
        assertTrue(LxyyPayloadParser.parseSearch("""{"results":[]}""") is LxyyParseResult.Invalid)
        assertTrue(LxyyPayloadParser.parseSearch("""{"success":true,"results":{}}""") is LxyyParseResult.Invalid)
    }

    @Test
    fun `detail groups drop duplicate normalized names and keep non-hls names`() {
        val episodes = """
            [
              {"group":"mjzy","episodes":[
                {"name":"第1集","url":"https://cdn.example.invalid/1.m3u8"},
                {"name":" 第1集 ","url":"https://cdn.example.invalid/1b.m3u8"},
                {"name":"第2集","url":"https://cdn.example.invalid/2.m3u8"},
                {"name":"第3集","url":"http://cdn.example.invalid/3.m3u8"}
              ]}
            ]
        """.trimIndent()

        val parsed = LxyyPayloadParser.parseDetails(detailBody(episodes = episodes), isMovie = false)
            as LxyyParseResult.Success
        val row = parsed.value.single()
        val group = row.groups.single()
        assertEquals(listOf("第2集"), group.episodes.map { it.name })
        assertEquals(setOf("第3集"), group.nonHlsNames)
        assertTrue(group.hadEpisodeEntries)
        assertTrue(group.hadDirectHlsEntry)
    }

    @Test
    fun `movie details keep only the first valid episode`() {
        val episodes = """
            [
              {"group":"mjzy","episodes":[
                {"name":"正片","url":"https://cdn.example.invalid/film.m3u8"},
                {"name":"花絮","url":"https://cdn.example.invalid/extra.m3u8"}
              ]}
            ]
        """.trimIndent()

        val parsed = LxyyPayloadParser.parseDetails(detailBody(episodes = episodes), isMovie = true)
            as LxyyParseResult.Success
        val group = parsed.value.single().groups.single()
        assertEquals(listOf("正片"), group.episodes.map { it.name })
    }

    @Test
    fun `detail payload validates required fields`() {
        assertTrue(
            LxyyPayloadParser.parseDetails("""{"success":false,"need_captcha":true}""", false)
                is LxyyParseResult.Rejected,
        )
        assertTrue(
            LxyyPayloadParser.parseDetails("""{"success":true,"details":{}}""", false)
                is LxyyParseResult.Invalid,
        )
        assertTrue(
            LxyyPayloadParser.parseDetails(
                """{"success":true,"details":[{"source":"mj","id":"1","name":"x"}]}""",
                false,
            ) is LxyyParseResult.Invalid,
        )
    }

    @Test
    fun `year fields use the range parser for strings and bounded numbers`() {
        val ranged = LxyyPayloadParser.parseSearch(
            searchBody(searchRow("mj", "1", "作品", year = "2023–2024")),
        ) as LxyyParseResult.Success
        assertEquals(2023, ranged.value.single().key.year)

        val trailingSeparator = LxyyPayloadParser.parseSearch(
            searchBody(searchRow("mj", "2", "作品", year = "2023-")),
        ) as LxyyParseResult.Success
        assertEquals(2023, trailingSeparator.value.single().key.year)

        val numeric = LxyyPayloadParser.parseSearch(
            """{"success":true,"results":[
                {"source":"mj","id":"3","name":"作品A","year":2024,"type":"国产剧","area":"大陆"},
                {"source":"360zy","id":"4","name":"作品B","year":1800,"type":"国产剧","area":"大陆"}
            ]}""",
        ) as LxyyParseResult.Success
        assertEquals(setOf(2024, null), numeric.value.map { it.key.year }.toSet())

        val detail = LxyyPayloadParser.parseDetails(
            """{"success":true,"details":[{"source":"mj","id":"5","name":"三体","type":"国产剧",
                "year":"2020–2021","area":"大陆","content":"简介","pic":"https://img.example.invalid/p.jpg",
                "episodes":[{"group":"g","episodes":[{"name":"第1集","url":"https://cdn.example.invalid/1.m3u8"}]}]}]}""",
            false,
        ) as LxyyParseResult.Success
        assertEquals(2020, detail.value.single().year)

        val trailingDetail = LxyyPayloadParser.parseDetails(
            """{"success":true,"details":[{"source":"mj","id":"6","name":"三体","type":"国产剧",
                "year":"2019–","area":"大陆","content":"简介","pic":"https://img.example.invalid/p.jpg",
                "episodes":[{"group":"g","episodes":[{"name":"第1集","url":"https://cdn.example.invalid/1.m3u8"}]}]}]}""",
            false,
        ) as LxyyParseResult.Success
        assertEquals(2019, trailingDetail.value.single().year)

        val invalidDetail = LxyyPayloadParser.parseDetails(
            """{"success":true,"details":[{"source":"mj","id":"7","name":"三体","type":"国产剧",
                "year":"2019-05-01","area":"大陆","content":"简介","pic":"https://img.example.invalid/p.jpg",
                "episodes":[{"group":"g","episodes":[{"name":"第1集","url":"https://cdn.example.invalid/1.m3u8"}]}]}]}""",
            false,
        ) as LxyyParseResult.Success
        assertNull(invalidDetail.value.single().year)
    }
}
