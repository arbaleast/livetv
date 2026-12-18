package com.livetv.android.webplayer

import org.json.JSONArray
import kotlin.random.Random

/** CCTV-4K 轮播节目池单条官方点播专辑元数据。 */
data class Cctv4kVodItem(
    val title: String,
    val url: String,
)

/**
 * 4K 轮播洗牌袋的不可变状态快照（纯 Kotlin，可纯 JVM 单测）。
 *
 * - [remainingUrls] 当前洗牌周期内尚未抽取的官方点播页 URL，顺序即抽取顺序，首条为下一期；
 * - [lastUrl] 最近一次抽取返回的 URL，用于跨轮首尾避重；冷启动为 null。
 *
 * 快照一旦发布不再修改，抽取只返回新快照。
 */
data class VodShuffleState(
    val remainingUrls: List<String>,
    val lastUrl: String?,
)

/** 一次抽取结果：选中的条目与推进后的新快照；空池时 [item] 为 null 且 [state] 不变。 */
data class VodPickResult(
    val item: Cctv4kVodItem?,
    val state: VodShuffleState,
)

/**
 * CCTV-4K 官方专辑随机轮播池解析与抽取器（纯 Kotlin，可纯 JVM 单测）。
 *
 * - 解析 `assets/cctv_4k_vod_pool.json`，仅放行符合 [CctvWebNavigationPolicy] 的官方 `tv.cctv.com` URL；
 * - 损坏 JSON 或非法条目 fail-closed 忽略，不抛异常；
 * - 用洗牌袋选集：一个周期内每个节目只出现一次，跨轮首尾避重；随机源从外部注入。
 */
object Cctv4kVodPool {

    const val ASSET_FILE_NAME = "cctv_4k_vod_pool.json"

    fun parse(rawJson: String?): List<Cctv4kVodItem> {
        val text = rawJson?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        val array = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()

        val seenUrls = LinkedHashSet<String>()
        val result = ArrayList<Cctv4kVodItem>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val title = obj.optString("title", "").trim()
            val url = obj.optString("url", "").trim()
            if (title.isEmpty() || url.isEmpty()) continue
            if (!CctvWebNavigationPolicy.isAllowed(url)) continue
            if (seenUrls.add(url)) {
                result += Cctv4kVodItem(title = title, url = url)
            }
        }
        return result
    }

    /**
     * 跨轮首尾避重：已洗好的新袋首条等于 [lastUrl] 且允许避重时，用 [random] 在 `[1, size-1]`
     * 随机选一个下标与 0 交换，禁止固定与下标 1 交换，避免上一期固定排在新轮第 2 位。
     */
    internal fun swapHeadIfLast(
        shuffled: List<String>,
        lastUrl: String?,
        avoidLast: Boolean,
        random: Random,
    ): List<String> {
        if (!avoidLast || shuffled.size <= 1 || lastUrl == null || shuffled.first() != lastUrl) {
            return shuffled
        }
        val swapIndex = random.nextInt(1, shuffled.size)
        val out = shuffled.toMutableList()
        val head = out[0]
        out[0] = out[swapIndex]
        out[swapIndex] = head
        return out
    }

    /**
     * 洗牌袋抽取（纯函数）：先把快照 [state] 的袋内 URL 与当前有效池求交集剔除失效或变更项，
     * 袋空则用有效池重填并均匀洗牌（可注入 [random]），跨轮避重后取袋首，返回选中项与新快照。
     * [avoidLast] 只控制跨轮首尾避重，不控制常规抽取的消耗。
     */
    fun pickNextWithBag(
        items: List<Cctv4kVodItem>,
        state: VodShuffleState,
        avoidLast: Boolean,
        random: Random = Random.Default,
    ): VodPickResult {
        val validUrls = items.map { it.url }
        if (validUrls.isEmpty()) return VodPickResult(null, state)
        val validSet = validUrls.toSet()

        // 求交集：按池顺序剔除失效 / 变更条目；袋内仍有效则沿用，不重填
        var bag = state.remainingUrls.filter { it in validSet }
        if (bag.isEmpty()) {
            bag = swapHeadIfLast(
                shuffled = validUrls.shuffled(random),
                lastUrl = state.lastUrl,
                avoidLast = avoidLast,
                random = random,
            )
        }

        val pickedUrl = bag.first()
        val picked = items.first { it.url == pickedUrl }
        val nextState = VodShuffleState(
            remainingUrls = bag.subList(1, bag.size).toList(),
            lastUrl = pickedUrl,
        )
        return VodPickResult(picked, nextState)
    }

    /**
     * 无状态便捷入口：以 [currentUrl] 作为跨轮 `lastUrl` 的单步抽取，兼容无需延续袋子的调用方。
     */
    fun pickNext(
        items: List<Cctv4kVodItem>,
        currentUrl: String? = null,
        random: Random = Random.Default,
    ): Cctv4kVodItem? {
        val state = VodShuffleState(
            remainingUrls = emptyList(),
            lastUrl = currentUrl?.trim().orEmpty().ifEmpty { null },
        )
        return pickNextWithBag(
            items = items,
            state = state,
            avoidLast = state.lastUrl != null,
            random = random,
        ).item
    }
}
