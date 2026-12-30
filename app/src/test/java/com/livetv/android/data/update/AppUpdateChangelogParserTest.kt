package com.livetv.android.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateChangelogParserTest {

    @Test
    fun `parses standard grouped changelog sections`() {
        val text = """
            【新增】
            支持后台下载
            【优化】
            优化更新弹窗
            【修复】
            修复启动崩溃
        """.trimIndent()

        assertEquals(
            listOf(
                AppUpdateChangelogParser.Section("新增", listOf("支持后台下载")),
                AppUpdateChangelogParser.Section("优化", listOf("优化更新弹窗")),
                AppUpdateChangelogParser.Section("修复", listOf("修复启动崩溃")),
            ),
            AppUpdateChangelogParser.parse(text),
        )
    }

    @Test
    fun `strips leading bullets and surrounding whitespace`() {
        val text = """
            【新增】
              -   支持后台下载
              • 支持后台下载
              * 支持后台下载
            【优化】
               优化更新弹窗
            【修复】
            -   修复启动崩溃
        """.trimIndent()

        assertEquals(
            listOf(
                AppUpdateChangelogParser.Section(
                    "新增",
                    listOf("支持后台下载", "支持后台下载", "支持后台下载"),
                ),
                AppUpdateChangelogParser.Section("优化", listOf("优化更新弹窗")),
                AppUpdateChangelogParser.Section("修复", listOf("修复启动崩溃")),
            ),
            AppUpdateChangelogParser.parse(text),
        )
    }

    @Test
    fun `legacy ungrouped plain text degrades to one untitled section`() {
        val text = """
            修复已知问题
            - 提升播放稳定性

            * 优化启动速度
        """.trimIndent()

        assertEquals(
            listOf(
                AppUpdateChangelogParser.Section(
                    title = null,
                    entries = listOf("修复已知问题", "提升播放稳定性", "优化启动速度"),
                ),
            ),
            AppUpdateChangelogParser.parse(text),
        )
    }

    @Test
    fun `drops empty groups and merges repeated titles in first appearance order`() {
        val text = """
            【新增】
            A 条目
            【修复】
            B 条目
            【新增】
            C 条目
            【优化】
        """.trimIndent()

        assertEquals(
            listOf(
                AppUpdateChangelogParser.Section("新增", listOf("A 条目", "C 条目")),
                AppUpdateChangelogParser.Section("修复", listOf("B 条目")),
            ),
            AppUpdateChangelogParser.parse(text),
        )
    }

    @Test
    fun `malformed headers are treated as ordinary entries`() {
        val text = """
            【新增
            新增】
            【新增】后面还有文字
            【】
            - 正常条目
        """.trimIndent()

        assertEquals(
            listOf(
                AppUpdateChangelogParser.Section(
                    title = null,
                    entries = listOf("【新增", "新增】", "【新增】后面还有文字", "【】", "正常条目"),
                ),
            ),
            AppUpdateChangelogParser.parse(text),
        )
    }

    @Test
    fun `empty and blank input produce no sections`() {
        assertTrue(AppUpdateChangelogParser.parse("").isEmpty())
        assertTrue(AppUpdateChangelogParser.parse(" \n\t\r\n ").isEmpty())
    }

    @Test
    fun `group titles are trimmed and the whole line must be a header`() {
        val text = """
            【 新增 】
            条目
            【优化】条目
        """.trimIndent()

        assertEquals(
            listOf(
                AppUpdateChangelogParser.Section("新增", listOf("条目", "【优化】条目")),
            ),
            AppUpdateChangelogParser.parse(text),
        )
    }
}
