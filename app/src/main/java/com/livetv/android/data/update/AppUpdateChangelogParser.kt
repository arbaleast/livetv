package com.livetv.android.data.update

/**
 * 应用内更新日志的零依赖解析策略。
 *
 * 输入沿用 `update.json` 的 `changelog` 文本：整行为 `【...】` 的分组标题行建立小节，
 * 其余非空行作为条目；旧版无分组纯文本降级为单个无标题小节。
 */
object AppUpdateChangelogParser {

    data class Section(
        val title: String?,
        val entries: List<String>,
    )

    private val groupHeaderRegex = Regex("^【([^】]+)】$")
    private val leadingBulletRegex = Regex("^[-•*]+\\s*")

    fun parse(text: String): List<Section> {
        if (text.isBlank()) return emptyList()
        val sections = mutableListOf<MutableSection>()
        var current: MutableSection? = null
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val groupTitle = parseGroupTitle(line)
            if (groupTitle != null) {
                current = sections.firstOrNull { it.title == groupTitle }
                    ?: MutableSection(groupTitle).also { sections.add(it) }
                continue
            }
            val entry = stripLeadingBullet(line)
            if (entry.isEmpty()) continue
            val section = current ?: MutableSection(title = null).also {
                sections.add(it)
                current = it
            }
            section.entries.add(entry)
        }
        return sections
            .filter { it.entries.isNotEmpty() }
            .map { Section(title = it.title, entries = it.entries.toList()) }
    }

    private fun parseGroupTitle(line: String): String? {
        val match = groupHeaderRegex.matchEntire(line) ?: return null
        return match.groupValues[1].trim().takeIf { it.isNotEmpty() }
    }

    private fun stripLeadingBullet(line: String): String =
        leadingBulletRegex.replace(line, "").trim()

    private class MutableSection(val title: String?) {
        val entries: MutableList<String> = mutableListOf()
    }
}
