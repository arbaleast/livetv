package com.livetv.android.domain.vod

/**
 * 手机影视首页「继续观看」Hero 横幅的纯策略：遮罩淡出、点击分流与两级底图裁决。
 * 不依赖 Android 类型，便于 JVM 单测锁定数值边界。
 */
object VodContinueHeroPolicy {
    const val OVERLAY_FADE_START = 0.55f
    const val OVERLAY_FADE_END = 0.82f
    const val EXPANDED_CLICK_THRESHOLD = 0.75f

    /** 可见宽度占比 -> 前景信息 alpha，区间 [0.55, 0.82] 线性淡入。 */
    fun overlayAlpha(visibleRatio: Float): Float {
        if (visibleRatio.isNaN()) return 0f
        val ratio = visibleRatio.coerceIn(0f, 1f)
        if (ratio <= OVERLAY_FADE_START) return 0f
        if (ratio >= OVERLAY_FADE_END) return 1f
        return (ratio - OVERLAY_FADE_START) / (OVERLAY_FADE_END - OVERLAY_FADE_START)
    }

    /** 主展开卡点击续播，右侧被挤压窄卡点击先滑动展开。 */
    fun isExpandedCard(visibleRatio: Float): Boolean =
        !visibleRatio.isNaN() && visibleRatio >= EXPANDED_CLICK_THRESHOLD

    /**
     * 两级底图裁决：优先横版剧照；缺失时用竖版海报模糊铺底并保留右侧清晰小海报；
     * 两者都缺失时为无底图态。
     */
    fun backdropKind(backdropUrl: String?, posterUrl: String?): VodHeroBackdropKind {
        if (!backdropUrl.isNullOrBlank()) return VodHeroBackdropKind.BACKDROP
        if (!posterUrl.isNullOrBlank()) return VodHeroBackdropKind.BLURRED_POSTER
        return VodHeroBackdropKind.NONE
    }
}

enum class VodHeroBackdropKind {
    BACKDROP,
    BLURRED_POSTER,
    NONE,
}
