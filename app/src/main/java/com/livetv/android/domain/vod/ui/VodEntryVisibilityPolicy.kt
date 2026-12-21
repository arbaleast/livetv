package com.livetv.android.domain.vod.ui

/**
 * VOD 入口可见性策略（P5-1 冻结稿，纯 Kotlin，零 Android 依赖）。
 *
 * 生产构建默认隐藏入口。入口可见需要同时满足两个条件：存在一个通过站点配置校验的
 * 合法配置，且被受控显式开关（调试或测试注入）打开。没有合法配置时只产出隐藏态，
 * 不产出空壳页、加载失败页或错误占位态。
 */

/** 入口可见性结果。 */
enum class VodEntryVisibility {
    /** 隐藏入口，不展示任何 VOD 页面。 */
    HIDDEN,

    /** 显示入口，允许进入 VOD 浏览页。 */
    VISIBLE,
}

object VodEntryVisibilityPolicy {

    /**
     * TV/Mobile 双端调试入口的显式开关值，单一权威。
     *
     * 双端主导航「按钮显隐判定」与目录页「入口二次校验」共用此值，
     * 保证入口一旦展示，点击后必能以相同 optIn 通过二次校验，不产生死按钮。
     */
    const val DEBUG_ENTRY_OPT_IN: Boolean = true

    /**
     * 归纳入口可见性。
     *
     * @param hasValidatedProfile 是否存在通过校验且已注册 schema 与策略版本的站点配置
     * @param explicitOptIn 受控显式开关是否打开（调试或测试注入）
     */
    fun resolve(hasValidatedProfile: Boolean, explicitOptIn: Boolean): VodEntryVisibility =
        if (hasValidatedProfile && explicitOptIn) VodEntryVisibility.VISIBLE else VodEntryVisibility.HIDDEN

    /** 生产构建且无显式开关时始终隐藏，避免空壳入口。 */
    fun resolveProduction(): VodEntryVisibility = VodEntryVisibility.HIDDEN
}
