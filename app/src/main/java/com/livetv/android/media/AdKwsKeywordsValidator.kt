package com.livetv.android.media

/**
 * `ad_kws` 关键词资产校验器（纯 Kotlin，对齐 sherpa-onnx 原生解析语义）。
 *
 * 原生 `EncodeBase` 不跳过空行与 `#` 注释行；遇到裸 `#` 时会把空串传给
 * `std::stof`，在 JNI 层触发不可捕获的异常并终止进程。本校验器在调用
 * `KeywordSpotter` 前拦截这类输入。
 */
object AdKwsKeywordsValidator {

    sealed interface Result {
        data object Accepted : Result
        data class Rejected(
            val lineNumber: Int,
            val token: String?,
            val reason: String,
        ) : Result
    }

    private val whitespace = Regex("\\s+")

    fun validate(tokensTxt: String, keywordsTxt: String): Result {
        val tokenSet = parseTokenSet(tokensTxt)
        val lines = keywordsTxt.removeSuffix("\n").split('\n')
        for ((index, rawLine) in lines.withIndex()) {
            val lineNumber = index + 1
            if (rawLine.isBlank()) {
                return Result.Rejected(lineNumber, null, "blank line is not allowed")
            }
            val tokens = rawLine.trim().split(whitespace)
            var hasPhoneToken = false
            for (token in tokens) {
                if (token in tokenSet) {
                    hasPhoneToken = true
                    continue
                }
                when {
                    token.startsWith(":") -> {
                        if (!isFiniteFloat(token.substring(1))) {
                            return Result.Rejected(lineNumber, token, "invalid boost score")
                        }
                    }
                    token.startsWith("#") -> {
                        if (!isFiniteFloat(token.substring(1))) {
                            return Result.Rejected(
                                lineNumber,
                                token,
                                "invalid threshold or forbidden comment line",
                            )
                        }
                    }
                    token.startsWith("@") -> {
                        if (token.length <= 1) {
                            return Result.Rejected(lineNumber, token, "empty keyword phrase")
                        }
                    }
                    else -> return Result.Rejected(lineNumber, token, "unknown token")
                }
            }
            if (!hasPhoneToken) {
                return Result.Rejected(
                    lineNumber,
                    tokens.firstOrNull(),
                    "no phone token found in tokens.txt",
                )
            }
        }
        return Result.Accepted
    }

    private fun parseTokenSet(tokensTxt: String): Set<String> =
        tokensTxt.split('\n')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { it.split(whitespace).firstOrNull() }
            .toSet()

    private fun isFiniteFloat(value: String): Boolean =
        value.isNotEmpty() && value.toFloatOrNull()?.isFinite() == true
}
