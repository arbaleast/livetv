package com.livetv.android.data.vod.jisuzhuiju

import java.util.ArrayDeque
import java.util.Locale

/** 轻量只读 DOM 节点：只保留标签名、属性与子节点/文本，不执行脚本、不解析外部资源。 */
internal class JisuzhuijuHtmlNode(
    val name: String,
    val attrs: Map<String, String>,
) {
    val children: MutableList<Any> = ArrayList()

    fun attr(name: String): String? = attrs[name.lowercase(Locale.ROOT)]

    fun hasClass(token: String): Boolean =
        (attr("class") ?: "").split(Regex("\\s+")).any { it == token }

    fun descendants(): Sequence<JisuzhuijuHtmlNode> = sequence {
        for (part in children) {
            if (part is JisuzhuijuHtmlNode) {
                yield(part)
                yieldAll(part.descendants())
            }
        }
    }

    fun firstDescendant(predicate: (JisuzhuijuHtmlNode) -> Boolean): JisuzhuijuHtmlNode? =
        descendants().firstOrNull(predicate)

    fun text(): String {
        val out = StringBuilder()
        appendText(out)
        return out.toString()
    }

    /** 仅用于读取页面可见文本的粗略遍历，跳过脚本与样式中的源码。 */
    fun visibleText(): String {
        val out = StringBuilder()
        appendVisibleText(out)
        return out.toString()
    }

    private fun appendText(out: StringBuilder) {
        for (part in children) {
            when (part) {
                is JisuzhuijuHtmlNode -> {
                    if (part.name == "br") {
                        out.append(' ')
                    } else {
                        part.appendText(out)
                    }
                }
                is String -> out.append(JisuzhuijuHtml.decodeEntities(part))
            }
        }
    }

    private fun appendVisibleText(out: StringBuilder) {
        if (name == "script" || name == "style") return
        for (part in children) {
            when (part) {
                is JisuzhuijuHtmlNode -> {
                    if (part.name == "br") {
                        out.append(' ')
                    } else {
                        part.appendVisibleText(out)
                    }
                }
                is String -> out.append(JisuzhuijuHtml.decodeEntities(part))
            }
        }
    }
}

/** 容忍真实页面畸形标记的只读 HTML 树构建与取文本工具。 */
internal object JisuzhuijuHtml {
    private val TAG_NAME_RE = Regex("^[A-Za-z][A-Za-z0-9:-]*")
    private val ATTR_RE = Regex(
        """([^\s=/>"']+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?""",
    )
    private val VOID_TAGS = setOf(
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr",
    )
    private val RAW_TEXT_TAGS = setOf("script", "style")

    fun parse(html: String): JisuzhuijuHtmlNode {
        val root = JisuzhuijuHtmlNode("#document", emptyMap())
        val stack = ArrayDeque<JisuzhuijuHtmlNode>()
        stack.addLast(root)
        var index = 0
        val length = html.length
        while (index < length) {
            val lt = html.indexOf('<', index)
            if (lt < 0) {
                appendText(stack.last(), html.substring(index))
                break
            }
            if (lt > index) appendText(stack.last(), html.substring(index, lt))
            if (html.startsWith("<!--", lt)) {
                val end = html.indexOf("-->", lt + 4)
                index = if (end < 0) length else end + 3
                continue
            }
            if (html.startsWith("<!", lt) || html.startsWith("<?", lt)) {
                val end = html.indexOf('>', lt + 2)
                index = if (end < 0) length else end + 1
                continue
            }
            val closeTag = html.startsWith("</", lt)
            val gt = findTagEnd(html, lt + 1)
            if (gt < 0) {
                appendText(stack.last(), html.substring(lt))
                break
            }
            val raw = html.substring(lt + 1, gt).trim()
            index = gt + 1
            if (closeTag) {
                val name = raw.trimStart('/').trim().lowercase(Locale.ROOT)
                if (name.isNotEmpty()) closeElement(stack, name)
                continue
            }
            if (raw.isEmpty() || raw[0] == '!' || raw[0] == '?') continue
            val selfClosing = raw.endsWith("/")
            val body = if (selfClosing) raw.dropLast(1).trimEnd() else raw
            val name = TAG_NAME_RE.find(body)?.value?.lowercase(Locale.ROOT) ?: continue
            val attrs = parseAttrs(body.substring(TAG_NAME_RE.find(body)!!.range.last + 1))
            val node = JisuzhuijuHtmlNode(name, attrs)
            stack.last().children.add(node)
            if (name in RAW_TEXT_TAGS) {
                val closeMarker = "</$name"
                val closeAt = indexOfIgnoreCase(html, closeMarker, index)
                if (closeAt < 0) {
                    node.children.add(html.substring(index))
                    index = length
                } else {
                    node.children.add(html.substring(index, closeAt))
                    val closeGt = html.indexOf('>', closeAt)
                    index = if (closeGt < 0) length else closeGt + 1
                }
                continue
            }
            if (!selfClosing && name !in VOID_TAGS) stack.addLast(node)
        }
        return root
    }

    private fun appendText(parent: JisuzhuijuHtmlNode, text: String) {
        if (text.isNotEmpty()) parent.children.add(text)
    }

    private fun closeElement(stack: ArrayDeque<JisuzhuijuHtmlNode>, name: String) {
        if (stack.size <= 1) return
        val iterator = stack.descendingIterator()
        var found = false
        while (iterator.hasNext()) {
            if (iterator.next().name == name) {
                found = true
                break
            }
        }
        if (!found) return
        while (stack.size > 1) {
            val popped = stack.removeLast()
            if (popped.name == name) break
        }
    }

    private fun findTagEnd(html: String, from: Int): Int {
        var quote = '\u0000'
        var i = from
        while (i < html.length) {
            val c = html[i]
            when {
                quote != '\u0000' -> if (c == quote) quote = '\u0000'
                c == '"' || c == '\'' -> quote = c
                c == '>' -> return i
            }
            i++
        }
        return -1
    }

    private fun parseAttrs(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val attrs = LinkedHashMap<String, String>()
        for (match in ATTR_RE.findAll(raw)) {
            val name = match.groupValues[1].lowercase(Locale.ROOT)
            if (name.startsWith("/")) continue
            val value = when {
                match.groups[2] != null -> match.groupValues[2]
                match.groups[3] != null -> match.groupValues[3]
                match.groups[4] != null -> match.groupValues[4]
                else -> ""
            }
            attrs.putIfAbsent(name, decodeEntities(value))
        }
        return attrs
    }

    private fun indexOfIgnoreCase(text: String, needle: String, start: Int): Int {
        val max = text.length - needle.length
        var i = start
        while (i <= max) {
            if (text.regionMatches(i, needle, 0, needle.length, ignoreCase = true)) return i
            i++
        }
        return -1
    }

    fun decodeEntities(value: String): String {
        if ('&' !in value) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c != '&') {
                out.append(c)
                i++
                continue
            }
            val semi = value.indexOf(';', i + 1)
            if (semi < 0 || semi - i > 12) {
                out.append(c)
                i++
                continue
            }
            val entity = value.substring(i + 1, semi)
            val decoded = when {
                entity.equals("amp", true) -> "&"
                entity.equals("lt", true) -> "<"
                entity.equals("gt", true) -> ">"
                entity.equals("quot", true) -> "\""
                entity.equals("apos", true) -> "'"
                entity.equals("nbsp", true) -> " "
                entity.startsWith("#x", true) -> parseCodePoint(entity.substring(2), 16)
                entity.startsWith("#") -> parseCodePoint(entity.substring(1), 10)
                else -> null
            }
            if (decoded == null) {
                out.append(value, i, semi + 1)
            } else {
                out.append(decoded)
            }
            i = semi + 1
        }
        return out.toString()
    }

    private fun parseCodePoint(raw: String, radix: Int): String? {
        val code = raw.toIntOrNull(radix)?.takeIf { it in 1..0x10FFFF } ?: return null
        return String(Character.toChars(code))
    }

    fun cleanText(raw: String): String =
        raw.replace('\u00A0', ' ')
            .replace('\u3000', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
}

internal fun JisuzhuijuHtmlNode.cleanText(): String = JisuzhuijuHtml.cleanText(text())

internal fun JisuzhuijuHtmlNode.attrClean(name: String): String =
    JisuzhuijuHtml.cleanText(attr(name).orEmpty())
