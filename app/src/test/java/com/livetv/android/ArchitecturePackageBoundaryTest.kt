package com.livetv.android

import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * 全仓包边界静态守卫（纯 JVM）。
 *
 * 扫描 `app/src/main/java/com/livetv/android/**/*.kt`，去除注释与字符串字面量后，
 * 同时校验 `import` 与源码内 FQN（`com.livetv.android.<pkg>.`），防止跨层穿刺回流。
 */
class ArchitecturePackageBoundaryTest {

    private data class BoundaryRule(
        val name: String,
        val sourceDirPrefix: String,
        val forbiddenPrefixes: List<String>,
    )

    private val rules = listOf(
        BoundaryRule(
            name = "domain/** 零 Android 与上层依赖",
            sourceDirPrefix = "domain/",
            forbiddenPrefixes = listOf(
                "android.",
                "androidx.",
                "com.livetv.android.data.",
                "com.livetv.android.ui.",
                "com.livetv.android.player.",
                "com.livetv.android.media.",
                "com.livetv.android.webplayer.",
            ),
        ),
        BoundaryRule(
            name = "data/** 禁止反向依赖 ui/** 与 media/**",
            sourceDirPrefix = "data/",
            forbiddenPrefixes = listOf(
                "com.livetv.android.ui.",
                "com.livetv.android.media.",
            ),
        ),
        BoundaryRule(
            name = "player/** 禁止依赖 data/** 与 ui/**",
            sourceDirPrefix = "player/",
            forbiddenPrefixes = listOf(
                "com.livetv.android.data.",
                "com.livetv.android.ui.",
            ),
        ),
        BoundaryRule(
            name = "media/** 禁止依赖 data/**、ui/** 与 player/**",
            sourceDirPrefix = "media/",
            forbiddenPrefixes = listOf(
                "com.livetv.android.data.",
                "com.livetv.android.ui.",
                "com.livetv.android.player.",
            ),
        ),
        BoundaryRule(
            name = "ui/shared/** 禁止反向依赖 ui/tv/** 与 ui/mobile/**",
            sourceDirPrefix = "ui/shared/",
            forbiddenPrefixes = listOf(
                "com.livetv.android.ui.tv.",
                "com.livetv.android.ui.mobile.",
            ),
        ),
        BoundaryRule(
            name = "ui/tv/** 禁止依赖 ui/mobile/**",
            sourceDirPrefix = "ui/tv/",
            forbiddenPrefixes = listOf(
                "com.livetv.android.ui.mobile.",
            ),
        ),
        BoundaryRule(
            name = "ui/mobile/** 禁止依赖 ui/tv/**",
            sourceDirPrefix = "ui/mobile/",
            forbiddenPrefixes = listOf(
                "com.livetv.android.ui.tv.",
            ),
        ),
    )

    @Test
    fun `enforce package dependency boundaries across main kotlin sources`() {
        val rootDir = File("src/main/java/com/livetv/android")
        require(rootDir.isDirectory) { "Missing source root: ${rootDir.absolutePath}" }

        val violations = ArrayList<String>()
        rootDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                val relPath = file.relativeTo(rootDir).path.replace(File.separatorChar, '/')
                val matchingRules = rules.filter { relPath.startsWith(it.sourceDirPrefix) }
                if (matchingRules.isEmpty()) return@forEach

                val strippedLines = stripCommentsAndStrings(file.readText(Charsets.UTF_8)).lines()
                strippedLines.forEachIndexed { index, line ->
                    val lineNo = index + 1
                    for (rule in matchingRules) {
                        for (forbidden in rule.forbiddenPrefixes) {
                            if (containsPackageReference(line, forbidden)) {
                                violations += "[${rule.name}] $relPath:$lineNo 命中禁止前缀 `$forbidden` -> ${line.trim()}"
                            }
                        }
                    }
                }
            }

        if (violations.isNotEmpty()) {
            fail("检测到 ${violations.size} 处架构包边界违规：\n" + violations.joinToString("\n"))
        }
    }

    @Test
    fun `vod packages must not reference live channel switch sequence`() {
        val rootDir = File("src/main/java/com/livetv/android")
        require(rootDir.isDirectory) { "Missing source root: ${rootDir.absolutePath}" }

        val vodPrefixes = listOf("ui/vod/", "domain/vod/", "data/vod/")
        val forbiddenSymbols = listOf(
            "ChannelNavigator",
            "PlaybackReducer",
            "CctvWebSwitchGeneration",
        )
        val symbolRegexes = forbiddenSymbols.associateWith { Regex("\\b$it\\b") }

        val violations = ArrayList<String>()
        rootDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                val relPath = file.relativeTo(rootDir).path.replace(File.separatorChar, '/')
                if (vodPrefixes.none { relPath.startsWith(it) }) return@forEach

                val strippedLines = stripCommentsAndStrings(file.readText(Charsets.UTF_8)).lines()
                strippedLines.forEachIndexed { index, line ->
                    val lineNo = index + 1
                    for ((symbol, regex) in symbolRegexes) {
                        if (regex.containsMatchIn(line)) {
                            violations += "[VOD 禁止复用直播切台序列] $relPath:$lineNo 命中禁止符号 `$symbol` -> ${line.trim()}"
                        }
                    }
                }
            }

        if (violations.isNotEmpty()) {
            fail("检测到 ${violations.size} 处 VOD 复用直播切台序列违规：\n" + violations.joinToString("\n"))
        }
    }

    private fun containsPackageReference(line: String, prefix: String): Boolean {
        var idx = line.indexOf(prefix)
        while (idx >= 0) {
            val prevOk = idx == 0 || !line[idx - 1].isJavaIdentifierPart() && line[idx - 1] != '.'
            if (prevOk) return true
            idx = line.indexOf(prefix, idx + 1)
        }
        return false
    }

    /** 保留换行符以维持精确行号，剥离块注释、行注释与字符串/字符字面量。 */
    private fun stripCommentsAndStrings(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else '\u0000'
            when {
                // 行注释
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                }
                // 块注释（支持嵌套）
                c == '/' && next == '*' -> {
                    var depth = 1
                    i += 2
                    while (i < n && depth > 0) {
                        if (source[i] == '\n') out.append('\n')
                        if (i + 1 < n && source[i] == '/' && source[i + 1] == '*') {
                            depth++
                            i += 2
                        } else if (i + 1 < n && source[i] == '*' && source[i + 1] == '/') {
                            depth--
                            i += 2
                        } else {
                            i++
                        }
                    }
                }
                // 原始三引号字符串
                c == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"' -> {
                    i += 3
                    while (i < n) {
                        if (source[i] == '\n') out.append('\n')
                        if (i + 2 < n && source[i] == '"' && source[i + 1] == '"' && source[i + 2] == '"') {
                            i += 3
                            break
                        }
                        i++
                    }
                }
                // 普通双引号字符串
                c == '"' -> {
                    i++
                    while (i < n) {
                        if (source[i] == '\\' && i + 1 < n) {
                            i += 2
                        } else if (source[i] == '"') {
                            i++
                            break
                        } else {
                            if (source[i] == '\n') out.append('\n')
                            i++
                        }
                    }
                }
                // 字符字面量
                c == '\'' -> {
                    i++
                    while (i < n) {
                        if (source[i] == '\\' && i + 1 < n) {
                            i += 2
                        } else if (source[i] == '\'') {
                            i++
                            break
                        } else {
                            i++
                        }
                    }
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }
}
