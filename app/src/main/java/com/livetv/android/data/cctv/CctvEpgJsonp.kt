package com.livetv.android.data.cctv

/**
 * JSONP 剥壳纯函数（无副作用，便于单测）。
 *
 * 央视网 EPG 接口默认返回普通 JSON，加 `callback=<名称>` 参数时返回 `callback({...})` 包装。
 * 本函数只识别「回调名( ... )」外壳：
 * - 普通 JSON（首字符 `{` 或 `[`）原样 trim 后返回；
 * - JSONP 包装剥掉首尾括号，返回内部 JSON 文本；
 * - 剥壳失败（括号不匹配、缺右括号、空壳）返回 `null`，交由解析层记为未命中。
 *
 * 不解析 JSON 内容本身， Content 校验交给 [CctvEpgParser]。
 */
fun stripJsonp(raw: String): String? {
    val text = raw.trim()
    if (text.isEmpty()) return null

    // 普通 JSON：原样返回。
    if (text.first() == '{' || text.first() == '[') return text

    // JSONP：形如 callback({...}) 或 callback({...});
    val openParen = text.indexOf('(')
    if (openParen <= 0) return null
    val callbackName = text.substring(0, openParen).trim()
    if (callbackName.isEmpty()) return null

    var end = text.length
    if (text.endsWith(';')) end -= 1
    while (end > 0 && text[end - 1].isWhitespace()) end -= 1
    if (end <= 0 || text[end - 1] != ')') return null

    val inner = text.substring(openParen + 1, end - 1).trim()
    if (inner.isEmpty()) return null
    if (inner.first() != '{' && inner.first() != '[') return null
    return inner
}
