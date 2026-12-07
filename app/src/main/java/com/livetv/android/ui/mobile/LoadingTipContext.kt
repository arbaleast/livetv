package com.livetv.android.ui.mobile

import com.livetv.android.domain.model.ChannelCategory
import com.livetv.android.ui.shared.ChannelCategoryPolicy

/**
 * 标准化频道分类键（复用 [ChannelCategoryPolicy] 口径收口为三大类）。
 */
enum class LoadingCategoryKey(
    val key: String,
    val displayName: String?,
) {
    CCTV(key = "cctv", displayName = "央视"),
    SATELLITE(key = "satellite", displayName = "卫视"),
    OTHER(key = "other", displayName = null),
}

/**
 * 切台瞬间传给加载遮罩与 Tip 渲染器的只读上下文快照（纯 Kotlin）。
 */
data class LoadingTipContext(
    val scene: MobileLoadingScene,
    val channelName: String = "",
    val categoryKey: LoadingCategoryKey = LoadingCategoryKey.OTHER,
    val isCrossEngine: Boolean = scene == MobileLoadingScene.SCENE_C_CROSS_ENGINE_TO_CCTV,
    val isRapidSwitch: Boolean = false,
    val isReconnecting: Boolean = false,
    val isRetrying: Boolean = false,
    val nowPlaying: String? = null,
)

/**
 * 根据频道 ID、频道名与当前目录分类列表解析标准化 [LoadingCategoryKey]。
 */
object LoadingCategoryResolver {

    fun resolve(
        channelId: String,
        channelName: String,
        categories: List<ChannelCategory>,
    ): LoadingCategoryKey {
        val matchedCategory = categories.firstOrNull { cat ->
            cat.id != com.livetv.android.ui.shared.FAVORITE_CATEGORY_ID &&
                cat.channels.any { it.id == channelId }
        }
        val chId = channelId.trim().lowercase()
        val catId = matchedCategory?.id?.trim()?.lowercase().orEmpty()
        val chName = channelName.trim()
        val catName = matchedCategory?.name?.trim().orEmpty()

        if (isCctv(chId, catId, chName, catName)) return LoadingCategoryKey.CCTV
        if (isSatelliteOrMango(chId, catId, chName, catName)) return LoadingCategoryKey.SATELLITE
        return LoadingCategoryKey.OTHER
    }

    private fun isCctv(chId: String, catId: String, chName: String, catName: String): Boolean =
        chId.startsWith("cctv:") ||
            catId.startsWith("cctv:") ||
            catId == ChannelCategoryPolicy.ID_CCTV ||
            chName.contains("cctv", ignoreCase = true) ||
            chName.contains("cgtn", ignoreCase = true) ||
            chName.contains("央视") ||
            chName.contains("中央") ||
            catName.contains("央视") ||
            catName.contains("cctv", ignoreCase = true)

    private fun isSatelliteOrMango(chId: String, catId: String, chName: String, catName: String): Boolean =
        chId.startsWith("mgtv:") ||
            catId.startsWith("mgtv:") ||
            catId == ChannelCategoryPolicy.ID_SATELLITE ||
            chName.contains("卫视") ||
            chName.contains("芒果") ||
            chName.contains("湖南") ||
            chName.contains("金鹰") ||
            catName.contains("卫视") ||
            catName.contains("芒果")
}
