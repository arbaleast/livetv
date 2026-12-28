package com.livetv.android.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 端侧广告语音 KWS 模型与词表静态资产守卫测试。
 */
class AdKwsAssetsTest {

    private val assetsDir = File("src/main/assets/ad_kws")
    private val tokensTxt = "#0 0\nx 1\ny 2\n"

    @Test
    fun `all required model and vocabulary files exist and are non-empty`() {
        val required = listOf(
            "encoder.onnx",
            "decoder.onnx",
            "joiner.onnx",
            "tokens.txt",
            "keywords.txt",
        )
        required.forEach { name ->
            val file = File(assetsDir, name)
            assertTrue("缺少 KWS 资产文件: ${file.path}", file.isFile && file.length() > 0L)
        }
    }

    @Test
    fun `keywords_txt passes native parser validation`() {
        val tokensTxt = File(assetsDir, "tokens.txt").readText(Charsets.UTF_8)
        val keywordsTxt = File(assetsDir, "keywords.txt").readText(Charsets.UTF_8)

        val result = AdKwsKeywordsValidator.validate(tokensTxt, keywordsTxt)
        assertEquals(
            "keywords.txt 必须通过原生解析语义校验，实际: $result",
            AdKwsKeywordsValidator.Result.Accepted,
            result,
        )
        assertTrue(
            "keywords.txt 应至少包含 10 条规则",
            keywordsTxt.trimEnd('\n', '\r').lines().count() >= 10,
        )
    }

    @Test
    fun `comment lines and blank lines are rejected`() {
        assertRejected(
            keywordsTxt = "# A 级强广告词\nx :1.5 #0.2 @立即下单",
            expectedLine = 1,
            expectedToken = "#",
        )
        assertRejected(
            keywordsTxt = "x :1.5 #0.2 @立即下单\n\nx :1.5 #0.2 @立即下单",
            expectedLine = 2,
            expectedToken = null,
        )
        assertRejected(
            keywordsTxt = "x :1.5 #0.2 @立即下单\n\n",
            expectedLine = 2,
            expectedToken = null,
        )
    }

    @Test
    fun `invalid markers and unknown tokens are rejected`() {
        assertRejected("x #abc @关键词", expectedLine = 1, expectedToken = "#abc")
        assertRejected("x :abc @关键词", expectedLine = 1, expectedToken = ":abc")
        assertRejected("x z @关键词", expectedLine = 1, expectedToken = "z")
        assertRejected(":1.5 #0.2 @关键词", expectedLine = 1, expectedToken = ":1.5")
    }

    @Test
    fun `valid markers and hash tokens are accepted`() {
        assertEquals(
            AdKwsKeywordsValidator.Result.Accepted,
            AdKwsKeywordsValidator.validate(tokensTxt, "x :1.5 #0.35 @关键词\n"),
        )
        assertEquals(
            AdKwsKeywordsValidator.Result.Accepted,
            AdKwsKeywordsValidator.validate(tokensTxt, "#0 :1.5 @关键词"),
        )
        assertEquals(
            AdKwsKeywordsValidator.Result.Accepted,
            AdKwsKeywordsValidator.validate("#0 0\n", "#0 :1.5 @关键词"),
        )
    }

    private fun assertRejected(
        keywordsTxt: String,
        expectedLine: Int,
        expectedToken: String?,
    ) {
        val result = AdKwsKeywordsValidator.validate(tokensTxt, keywordsTxt)
        val rejected = result as? AdKwsKeywordsValidator.Result.Rejected
        assertTrue("应被拒绝: $keywordsTxt，实际: $result", rejected != null)
        rejected!!
        assertEquals(expectedLine, rejected.lineNumber)
        assertEquals(expectedToken, rejected.token)
        assertTrue("拒绝原因不应为空", rejected.reason.isNotBlank())
    }
}
