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
    fun `every token in keywords_txt exists in tokens_txt`() {
        val tokens = File(assetsDir, "tokens.txt")
            .readLines(Charsets.UTF_8)
            .mapNotNull { line -> line.trim().takeIf { it.isNotEmpty() }?.split(Regex("\\s+"))?.firstOrNull() }
            .toSet()
        assertTrue("tokens.txt 不应为空", tokens.isNotEmpty())

        val keywordLines = File(assetsDir, "keywords.txt")
            .readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }

        assertTrue("keywords.txt 应至少包含 10 条规则", keywordLines.size >= 10)
        val missing = mutableListOf<String>()
        keywordLines.forEach { line ->
            val parts = line.split(Regex("\\s+"))
            assertTrue("词条缺少 @展示词: $line", parts.any { it.startsWith("@") && it.length > 1 })
            parts.forEach { token ->
                if (!token.startsWith(":") && !token.startsWith("#") && !token.startsWith("@")) {
                    if (token !in tokens) {
                        missing += "$token (in: $line)"
                    }
                }
            }
        }
        assertEquals("发现 tokens.txt 未收录的词表音素", emptyList<String>(), missing)
    }
}
