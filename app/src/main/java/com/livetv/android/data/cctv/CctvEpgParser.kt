package com.livetv.android.data.cctv

import com.livetv.android.domain.epg.CctvEpgProgram
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * CCTV EPG 解析器（纯 Kotlin + `org.json`，无 Android 依赖）。
 *
 * 只接受已剥壳的普通 JSON（[stripJsonp] 的输出），按 `data.<频道>.list[]` 逐字段读取：
 * - 请求频道节点缺失、业务空响应、JSON 损坏：返回空列表，交给上层记为「未命中」，绝不抛异常；
 * - 单条节目的 `startTime` / `endTime` 非 JSON 数值类型、缺失或起止倒置：丢弃该条，不污染整档；
 * - 时间戳是 Unix 秒级绝对时刻，转成 [Instant]，不带时区。
 *
 * [channel] 必须与请求 `c` 参数一致（即项目 `epgId`），用于从 `data` 下取对应节点。
 */
object CctvEpgParser {

    /**
     * 解析已剥壳 JSON，返回按开始时刻升序的节目列表；空列表表示业务空或未命中。
     */
    fun parse(strippedJson: String?, channel: String): List<CctvEpgProgram> {
        if (strippedJson.isNullOrBlank() || channel.isBlank()) return emptyList()
        val root = runCatching { JSONObject(strippedJson) }.getOrNull() ?: return emptyList()
        val data = root.optJSONObject("data") ?: return emptyList()
        val apiChannel = CctvEpgEndpoints.apiChannel(channel)
        val normalized = CctvEpgEndpoints.normalizeEpgId(channel)
        val channelNode = data.optJSONObject(apiChannel)
            ?: data.optJSONObject(normalized)
            ?: data.optJSONObject(channel)
            ?: return emptyList()
        val list = channelNode.optJSONArray("list") ?: return emptyList()
        return parseList(list)
    }

    private fun parseList(list: JSONArray): List<CctvEpgProgram> {
        val result = ArrayList<CctvEpgProgram>(list.length())
        for (i in 0 until list.length()) {
            val item = runCatching { list.optJSONObject(i) }.getOrNull() ?: continue
            val program = parseProgram(item) ?: continue
            result.add(program)
        }
        result.sortBy { it.startInstant }
        return result
    }

    /**
     * 解析单条节目。时间字段必须是 JSON 数值（number）类型；字符串形式的日期、null、
     * 缺失一律丢弃该条。起止时刻相等或倒置同样丢弃，避免区间为空的脏数据。
     */
    private fun parseProgram(item: JSONObject): CctvEpgProgram? {
        val title = item.optString("title", "").trim()
        if (title.isEmpty()) return null

        val startSeconds = jsonNumberOrNull(item, "startTime") ?: return null
        val endSeconds = jsonNumberOrNull(item, "endTime") ?: return null
        if (endSeconds <= startSeconds) return null

        val start = runCatching { Instant.ofEpochSecond(startSeconds) }.getOrNull() ?: return null
        val end = runCatching { Instant.ofEpochSecond(endSeconds) }.getOrNull() ?: return null
        return CctvEpgProgram(title = title, startInstant = start, endInstant = end)
    }

    /**
     * 仅接受真正的 JSON 数值类型。org.json 会把 JSON number 解析为 [Number]，
     * 字符串 `"2026-12-14"` / `"1797181755"` / null 都不是 [Number]，一律返回 null。
     */
    private fun jsonNumberOrNull(obj: JSONObject, key: String): Long? {
        val value = obj.opt(key) ?: return null
        if (value !is Number) return null
        return runCatching { value.toLong() }.getOrNull()
    }
}
