package com.livetv.android.domain.vod.ui

/**
 * 返回键分层退栈策略（P5-1 冻结稿，纯 Kotlin，零 Android 依赖）。
 *
 * 逐层回退防止一次按键直接退出应用：浮层或抽屉 → L3 → L2 → L1 → 退出。播完态操作区直接退出
 * 播放页回详情，不滞留播完区。每一步回退都携带焦点恢复目标。
 */

/** 返回键所在层级。 */
enum class VodBackLayer {
    /** 播放页，可能叠加选集浮层或控制层。 */
    L3_PLAYER,

    /** 详情页。 */
    L2_DETAIL,

    /** 分类浏览页。 */
    L1_CATALOG,
}

/** 返回键产生的动作。 */
enum class VodBackAction {
    /** 锁屏态拦截返回，提示用户先解锁。 */
    BLOCKED_BY_LOCK,

    /** 收起选集浮层。 */
    DISMISS_EPISODE_PANEL,

    /** 收起线路浮层。 */
    DISMISS_LINE_PANEL,

    /** 收起控制层。 */
    DISMISS_CONTROL_LAYER,

    /** 退出播放页回详情页。 */
    EXIT_PLAYER_TO_DETAIL,

    /** 回分类浏览页并恢复卡片焦点。 */
    BACK_TO_CATALOG,

    /** 离开 VOD 回直播入口。 */
    LEAVE_VOD,
}

/** 回退结果：动作加焦点恢复目标。 */
data class VodBackResult(
    val action: VodBackAction,
    val focusTarget: String?,
)

object VodBackStackPolicy {

    /**
     * 归纳返回键行为。
     *
     * @param layer 当前层级
     * @param episodePanelOpen 选集浮层是否打开
     * @param linePanelOpen 线路浮层是否打开（与选集浮层互斥）
     * @param controlLayerOpen 控制层是否展开
     * @param ended 播放页是否处于播完态
     * @param detailFocusKey 详情页回到浏览页时要恢复的卡片焦点键
     * @param linePanelOpen 线路浮层是否打开（与选集浮层互斥）
     * @param screenLocked 是否处于防误触锁屏态（优先级高于抽屉与退页）
     */
    fun resolve(
        layer: VodBackLayer,
        episodePanelOpen: Boolean,
        controlLayerOpen: Boolean,
        ended: Boolean,
        detailFocusKey: String? = null,
        linePanelOpen: Boolean = false,
        screenLocked: Boolean = false,
    ): VodBackResult = when (layer) {
        VodBackLayer.L3_PLAYER -> when {
            screenLocked -> VodBackResult(VodBackAction.BLOCKED_BY_LOCK, null)
            episodePanelOpen -> VodBackResult(VodBackAction.DISMISS_EPISODE_PANEL, null)
            linePanelOpen -> VodBackResult(VodBackAction.DISMISS_LINE_PANEL, null)
            ended -> VodBackResult(VodBackAction.EXIT_PLAYER_TO_DETAIL, detailFocusKey)
            controlLayerOpen -> VodBackResult(VodBackAction.DISMISS_CONTROL_LAYER, null)
            else -> VodBackResult(VodBackAction.EXIT_PLAYER_TO_DETAIL, detailFocusKey)
        }
        VodBackLayer.L2_DETAIL -> VodBackResult(VodBackAction.BACK_TO_CATALOG, detailFocusKey)
        VodBackLayer.L1_CATALOG -> VodBackResult(VodBackAction.LEAVE_VOD, null)
    }
}
