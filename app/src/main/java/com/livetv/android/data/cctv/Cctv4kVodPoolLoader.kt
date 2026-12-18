package com.livetv.android.data.cctv

import com.livetv.android.domain.stream.Cctv4kVodItem
import com.livetv.android.domain.stream.Cctv4kVodPoolProvider
import com.livetv.android.domain.stream.CctvVodUrlPolicy
import org.json.JSONArray

/**
 * 4K 轮播池资产加载器（实现 [Cctv4kVodPoolProvider]）。
 *
 * 用 `org.json` 读取 `assets/cctv_4k_vod_pool.json`，经 [CctvVodUrlPolicy] 过滤官方域、去重，
 * 损坏 JSON / 非法条目 fail-closed 忽略、不抛异常。资产读取以 [assetReader] 注入，
 * 便于纯 JVM 单测替换；生产装配由 `LiveTvApplication` 传入 `assets.open(...)`。
 *
 * 只依赖 domain 的 [Cctv4kVodPoolProvider] / [CctvVodUrlPolicy] / [Cctv4kVodItem]，
 * 不 import 任何 `webplayer` 类型。
 */
class Cctv4kVodPoolLoader(
    private val assetReader: () -> String?,
) : Cctv4kVodPoolProvider {

    override fun loadPool(): List<Cctv4kVodItem> = parse(assetReader())

    companion object {
        const val ASSET_FILE_NAME = "cctv_4k_vod_pool.json"

        /** 纯函数解析：官方域白名单 + 去重 + fail-closed，可独立单测。 */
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
                if (!CctvVodUrlPolicy.isAllowed(url)) continue
                if (seenUrls.add(url)) {
                    result += Cctv4kVodItem(title = title, url = url)
                }
            }
            return result
        }
    }
}
