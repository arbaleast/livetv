package com.livetv.android.ui.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 远程加载文案配置模型（纯 Kotlin）。
 */
data class LoadingCopyConfig(
    val schemaVersion: Int,
    val minAppVersionCode: Int,
    val ttlSeconds: Long,
    val tips: LoadingTipsPool,
    val seasonal: List<SeasonalTips> = emptyList(),
)

data class LoadingTipsPool(
    val switch: List<String> = emptyList(),
    val cold: List<String> = emptyList(),
    val crossEngine: List<String> = emptyList(),
    val rapidSwitch: List<String> = emptyList(),
    val reconnect: List<String> = emptyList(),
    val byCategory: Map<String, List<String>> = emptyMap(),
    val byTimeSlot: Map<String, List<String>> = emptyMap(),
)

data class SeasonalTips(
    val id: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val tips: List<String>,
)

/**
 * 远程静态 JSON 解析与文本安全清洗器（纯 Kotlin，`org.json` 实现）。
 */
object LoadingCopyJsonParser {

    const val SUPPORTED_SCHEMA_VERSION = 1
    const val DEFAULT_TTL_SECONDS = 86_400L
    const val MAX_TIP_LENGTH = 32

    fun parse(rawJson: String, currentAppVersionCode: Int): LoadingCopyConfig? {
        if (rawJson.isBlank()) return null
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null

        val schemaVersion = root.optInt("schemaVersion", -1)
        if (schemaVersion != SUPPORTED_SCHEMA_VERSION) return null

        val minAppVersionCode = root.optInt("minAppVersionCode", 1)
        if (minAppVersionCode > currentAppVersionCode) return null

        val rawTtl = root.optLong("ttlSeconds", DEFAULT_TTL_SECONDS)
        val ttlSeconds = if (rawTtl > 0L) rawTtl else DEFAULT_TTL_SECONDS

        val tipsObj = root.optJSONObject("tips")
        val pool = if (tipsObj != null) {
            LoadingTipsPool(
                switch = parseTipList(tipsObj.optJSONArray("switch")),
                cold = parseTipList(tipsObj.optJSONArray("cold")),
                crossEngine = parseTipList(tipsObj.optJSONArray("crossEngine")),
                rapidSwitch = parseTipList(tipsObj.optJSONArray("rapidSwitch")),
                reconnect = parseTipList(tipsObj.optJSONArray("reconnect")),
                byCategory = parseTipMap(tipsObj.optJSONObject("byCategory")),
                byTimeSlot = parseTipMap(tipsObj.optJSONObject("byTimeSlot")),
            )
        } else {
            LoadingTipsPool()
        }

        val seasonal = parseSeasonalList(root.optJSONArray("seasonal"))

        return LoadingCopyConfig(
            schemaVersion = schemaVersion,
            minAppVersionCode = minAppVersionCode,
            ttlSeconds = ttlSeconds,
            tips = pool,
            seasonal = seasonal,
        )
    }

    /**
     * 清洗单条文案：trim 首尾空白；丢弃空串、含 `\r`/`\n`/控制字符及长度超过 32 的条目。
     */
    fun cleanTip(raw: String?): String? {
        if (raw == null) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_TIP_LENGTH) return null
        for (ch in trimmed) {
            if (ch == '\r' || ch == '\n' || ch.isISOControl()) return null
        }
        return trimmed
    }

    private fun parseTipList(array: JSONArray?): List<String> {
        if (array == null || array.length() == 0) return emptyList()
        val result = ArrayList<String>(array.length())
        for (i in 0 until array.length()) {
            val raw = array.optString(i, null) ?: continue
            val cleaned = cleanTip(raw) ?: continue
            result.add(cleaned)
        }
        return result
    }

    private fun parseTipMap(obj: JSONObject?): Map<String, List<String>> {
        if (obj == null) return emptyMap()
        val result = LinkedHashMap<String, List<String>>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val cleanedList = parseTipList(obj.optJSONArray(key))
            if (cleanedList.isNotEmpty()) {
                result[key] = cleanedList
            }
        }
        return result
    }

    private fun parseSeasonalList(array: JSONArray?): List<SeasonalTips> {
        if (array == null || array.length() == 0) return emptyList()
        val result = ArrayList<SeasonalTips>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("id", "").trim().ifEmpty { "seasonal_$i" }
            val start = runCatching { LocalDate.parse(item.optString("start", "").trim()) }.getOrNull() ?: continue
            val end = runCatching { LocalDate.parse(item.optString("end", "").trim()) }.getOrNull() ?: continue
            if (end.isBefore(start)) continue
            val tips = parseTipList(item.optJSONArray("tips"))
            if (tips.isNotEmpty()) {
                result.add(SeasonalTips(id = id, startDate = start, endDate = end, tips = tips))
            }
        }
        return result
    }
}

/**
 * 基于切台上下文动态拼装 Tip 候选池、安全替换白名单占位符并按最近 5 条窗口避重（纯 Kotlin）。
 */
object LoadingTipRenderer {

    const val RECENT_DEDUP_WINDOW = 5
    const val PLACEHOLDER_CHANNEL = "{channel}"
    const val PLACEHOLDER_CATEGORY = "{category}"
    const val PLACEHOLDER_NOW_PLAYING = "{nowPlaying}"

    fun resolveTimeSlot(dateTime: LocalDateTime): String? {
        val hour = dateTime.hour
        return when {
            hour in 6..9 -> "morning"
            hour == 23 || hour in 0..4 -> "lateNight"
            else -> null
        }
    }

    /**
     * 安全替换白名单占位符：严禁使用 `String.format`；
     * 若模板包含某占位符但对应上下文字段为空/不可用，返回 `null`（跳过该模板）。
     */
    fun renderTemplate(template: String, context: LoadingTipContext): String? {
        var result = template
        if (result.contains(PLACEHOLDER_CHANNEL)) {
            val channel = context.channelName.trim()
            if (channel.isEmpty()) return null
            result = result.replace(PLACEHOLDER_CHANNEL, channel)
        }
        if (result.contains(PLACEHOLDER_CATEGORY)) {
            val category = context.categoryKey.displayName ?: return null
            result = result.replace(PLACEHOLDER_CATEGORY, category)
        }
        if (result.contains(PLACEHOLDER_NOW_PLAYING)) {
            val program = context.nowPlaying?.trim().orEmpty()
            if (program.isEmpty()) return null
            result = result.replace(PLACEHOLDER_NOW_PLAYING, program)
        }
        return result
    }

    /**
     * 生成当前上下文对应的已渲染 Tip 候选列表（去重且保留优先级顺序）。
     */
    fun buildCandidates(
        config: LoadingCopyConfig?,
        context: LoadingTipContext,
        fallbackSwitchTips: List<String>,
        fallbackColdTips: List<String>,
        now: LocalDateTime = LocalDateTime.now(),
    ): List<String> {
        val templates = LinkedHashSet<String>()
        val today = now.toLocalDate()
        val timeSlot = resolveTimeSlot(now)

        if (config != null) {
            for (item in config.seasonal) {
                if (!today.isBefore(item.startDate) && !today.isAfter(item.endDate)) {
                    templates.addAll(item.tips)
                }
            }
            if (context.scene == MobileLoadingScene.SCENE_D_COLD_START) {
                if (timeSlot != null) {
                    templates.addAll(config.tips.byTimeSlot[timeSlot].orEmpty())
                }
                val coldPool = config.tips.cold.ifEmpty { fallbackColdTips }
                templates.addAll(coldPool)
            } else {
                if (context.isReconnecting || context.isRetrying) {
                    templates.addAll(config.tips.reconnect)
                }
                if (context.isCrossEngine || context.scene == MobileLoadingScene.SCENE_C_CROSS_ENGINE_TO_CCTV) {
                    templates.addAll(config.tips.crossEngine)
                }
                if (context.isRapidSwitch) {
                    templates.addAll(config.tips.rapidSwitch)
                }
                templates.addAll(config.tips.byCategory[context.categoryKey.key].orEmpty())
                if (timeSlot != null) {
                    templates.addAll(config.tips.byTimeSlot[timeSlot].orEmpty())
                }
                val switchPool = config.tips.switch.ifEmpty { fallbackSwitchTips }
                templates.addAll(switchPool)
            }
        } else {
            val fallback = if (context.scene == MobileLoadingScene.SCENE_D_COLD_START) {
                fallbackColdTips
            } else {
                fallbackSwitchTips
            }
            templates.addAll(fallback)
        }

        val rendered = LinkedHashSet<String>(templates.size)
        for (tpl in templates) {
            val text = renderTemplate(tpl, context) ?: continue
            if (text.isNotBlank()) {
                rendered.add(text)
            }
        }

        if (rendered.isEmpty()) {
            val fallback = if (context.scene == MobileLoadingScene.SCENE_D_COLD_START) {
                fallbackColdTips
            } else {
                fallbackSwitchTips
            }
            for (tpl in fallback) {
                val text = renderTemplate(tpl, context) ?: continue
                if (text.isNotBlank()) rendered.add(text)
            }
        }
        return rendered.toList()
    }

    /**
     * 基于最近 5 条已展示文案的滑动窗口避重抽取。
     */
    fun pickNextTip(
        candidates: List<String>,
        recentTips: List<String>,
        randomInt: (bound: Int) -> Int,
    ): String? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]

        val recentWindow = recentTips.takeLast(RECENT_DEDUP_WINDOW).toSet()
        val available = candidates.filterNot { it in recentWindow }
        val pool = when {
            available.isNotEmpty() -> available
            recentTips.isNotEmpty() -> {
                val last = recentTips.last()
                candidates.filterNot { it == last }.ifEmpty { candidates }
            }
            else -> candidates
        }
        val idx = randomInt(pool.size).coerceIn(0, pool.size - 1)
        return pool[idx]
    }
}
