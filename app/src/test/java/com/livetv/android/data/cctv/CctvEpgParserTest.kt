package com.livetv.android.data.cctv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * [CctvEpgParser] 与 [stripJsonp] 的纯 JVM 测试。
 *
 * 使用文档脱敏 fixture，覆盖普通 JSON / JSONP 两种响应与五类异常契约：
 * 业务空、JSON 损坏、JSONP 损坏、缺频道节点、时间字段缺失或类型错误。
 * 统一结论：按未命中处理、不抛异常、返回空列表，不污染整档。
 */
class CctvEpgParserTest {

    private val validJson = """
        {"data":{"cctv1":{"isLive":"脱敏-直播中节目名","liveSt":1797250020,
        "channelName":"CCTV-1 综合",
        "list":[
          {"title":"脱敏-节目A","startTime":1797181755,"endTime":1797184395,"showTime":"01:09"},
          {"title":"脱敏-节目B","startTime":1797184395,"endTime":1797186315,"showTime":"01:53"}
        ]}}}
    """.trimIndent()

    @Test
    fun `parses plain json into ascending programs`() {
        val programs = CctvEpgParser.parse(validJson, "cctv1")

        assertEquals(2, programs.size)
        assertEquals("脱敏-节目A", programs[0].title)
        assertEquals(Instant.ofEpochSecond(1797181755), programs[0].startInstant)
        assertEquals(2640L, programs[0].durationSeconds)
        assertEquals("脱敏-节目B", programs[1].title)
    }

    @Test
    fun `strips jsonp and parses identically to plain json`() {
        val jsonp = "epgCallback($validJson);"
        val stripped = stripJsonp(jsonp)

        assertTrue(stripped != null)
        assertEquals(CctvEpgParser.parse(validJson, "cctv1"), CctvEpgParser.parse(stripped, "cctv1"))
    }

    @Test
    fun `stripJsonp keeps plain json unchanged`() {
        assertEquals(validJson, stripJsonp("  $validJson  "))
    }

    @Test
    fun `broken jsonp returns null`() {
        // 缺右括号与分号
        assertEquals(null, stripJsonp("""epgCallback({"data":{}}"""))
        assertEquals(null, stripJsonp("epgCallback()"))
        assertEquals(null, stripJsonp("not-jsonp"))
        assertEquals(null, stripJsonp(""))
    }

    @Test
    fun `empty business data yields empty list`() {
        val result = CctvEpgParser.parse("""{"errcode":"1001","msg":"params error"}""", "cctv1")
        assertTrue(result.isEmpty())
    }

    @Test
    fun `broken json yields empty list without throwing`() {
        assertTrue(CctvEpgParser.parse("""{"data":""", "cctv1").isEmpty())
        assertTrue(CctvEpgParser.parse(null, "cctv1").isEmpty())
    }

    @Test
    fun `missing channel node yields empty list`() {
        val result = CctvEpgParser.parse("""{"data":{"cctv5":{"list":[]}}}""", "cctv1")
        assertTrue(result.isEmpty())
    }

    @Test
    fun `drops programs with missing or non numeric time`() {
        val json = """
            {"data":{"cctv1":{"list":[
              {"title":"字符串时间","startTime":"2026-12-14","endTime":1797186315},
              {"title":"空时间","startTime":null,"endTime":1797186315},
              {"title":"缺结束","startTime":1797181755},
              {"title":"有效","startTime":1797181755,"endTime":1797184395}
            ]}}}
        """.trimIndent()

        val result = CctvEpgParser.parse(json, "cctv1")

        assertEquals(1, result.size)
        assertEquals("有效", result[0].title)
    }

    @Test
    fun `drops programs with inverted or equal time range`() {
        val json = """
            {"data":{"cctv1":{"list":[
              {"title":"倒置","startTime":200,"endTime":100},
              {"title":"相等","startTime":100,"endTime":100},
              {"title":"有效","startTime":100,"endTime":200}
            ]}}}
        """.trimIndent()

        val result = CctvEpgParser.parse(json, "cctv1")

        assertEquals(1, result.size)
        assertEquals("有效", result[0].title)
    }
}
