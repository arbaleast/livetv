package com.livetv.android.domain.vod.ui

/**
 * 双端交互策略（P5-1 冻结稿，纯 Kotlin，零 Android 依赖）。
 *
 * 手机端手势互斥：双击取消待定单击、Seek 暂停控制层自动隐藏、选集面板屏蔽底层手势、
 * 退出或切集递增手势会话代使旧延迟回调失效。TV 端 D-Pad 焦点：分类栏边界停止、海报网格
 * 焦点锚定与最近邻回退、详情页三区上下切换边界不越界。只归约状态与仲裁，不采集真实输入。
 */

// ---------------------------------------------------------------------------
// Mobile 手势互斥
// ---------------------------------------------------------------------------

/** 手机播放页手势种类。 */
enum class VodMobileGesture {
    SINGLE_TAP,
    DOUBLE_TAP,
    SEEK_DRAG,
    BRIGHTNESS_SWIPE,
    VOLUME_SWIPE,
    PANEL_SCROLL,
}

/** 手势仲裁结果。 */
enum class VodGestureDecision {
    /** 允许执行该手势。 */
    ALLOW,

    /** 忽略该手势。 */
    IGNORE,

    /** 取消此前待定的单击（双击命中）。 */
    CANCEL_PENDING_SINGLE,
}

/** 手机手势互斥策略。 */
object VodMobileGesturePolicy {

    /**
     * 单击在双击判定窗口结束后才生效；双击命中时取消待定单击，绝不产生额外单击。
     *
     * @param pendingSingle 是否存在待定单击
     * @param gesture 当前手势
     */
    fun arbitrate(pendingSingle: Boolean, gesture: VodMobileGesture): VodGestureDecision {
        if (gesture == VodMobileGesture.DOUBLE_TAP) {
            return if (pendingSingle) VodGestureDecision.CANCEL_PENDING_SINGLE else VodGestureDecision.ALLOW
        }
        if (gesture == VodMobileGesture.SINGLE_TAP && pendingSingle) {
            return VodGestureDecision.IGNORE
        }
        return VodGestureDecision.ALLOW
    }

    /** Seek 拖动期间暂停控制层自动隐藏。 */
    fun controlAutoHidePaused(gesture: VodMobileGesture): Boolean =
        gesture == VodMobileGesture.SEEK_DRAG

    /**
     * 任一抽屉（选集或线路）打开时独占手势：屏蔽底层单击、双击、Seek 快进、亮度与音量滑动，
     * 只有抽屉自身滚动与选中生效。宿主把「选集开 || 线路开」作为 [anyDrawerOpen] 传入。
     */
    fun isBlockedByPanel(anyDrawerOpen: Boolean, gesture: VodMobileGesture): Boolean =
        anyDrawerOpen && gesture != VodMobileGesture.PANEL_SCROLL

    /** 抽屉独占期间，所有底层播控手势（含亮度/音量滑动）都必须被屏蔽。 */
    fun isAnyPlaybackGestureBlocked(anyDrawerOpen: Boolean, gesture: VodMobileGesture): Boolean =
        anyDrawerOpen && gesture != VodMobileGesture.PANEL_SCROLL

    /**
     * 边缘防误触边界：抽屉手势只在其可滚动内容区内生效，系统边缘（返回手势区、挖孔安全区）
     * 与抽屉面板外的点击不被抽屉吞掉。坐标落在内容区内返回 true。
     *
     * @param x 触摸点横坐标
     * @param contentLeft 抽屉内容区左边界
     * @param contentRight 抽屉内容区右边界
     */
    fun isInsideDrawerContent(x: Int, contentLeft: Int, contentRight: Int): Boolean =
        contentRight > contentLeft && x >= contentLeft && x <= contentRight

    /** 抽屉打开时单击是否只用于收起抽屉，而不触发底层显隐切换。 */
    fun tapOnlyDismissesDrawer(anyDrawerOpen: Boolean, gesture: VodMobileGesture): Boolean =
        anyDrawerOpen && gesture == VodMobileGesture.SINGLE_TAP

    /** 锁屏态拦截除单击（切换解锁按钮）外的全部播控手势（双击、Seek、亮度/音量滑动、抽屉滚动）。 */
    fun isBlockedByLock(screenLocked: Boolean, gesture: VodMobileGesture): Boolean =
        screenLocked && gesture != VodMobileGesture.SINGLE_TAP

    /** 锁屏态下单击仅用于切换解锁按钮显隐，不唤出顶底播控栏。 */
    fun tapOnlyTogglesUnlock(screenLocked: Boolean, gesture: VodMobileGesture): Boolean =
        screenLocked && gesture == VodMobileGesture.SINGLE_TAP

    /** 旧手势会话代的延迟回调失效。 */
    fun isCallbackCurrent(callbackGeneration: Long, currentGeneration: Long): Boolean =
        callbackGeneration == currentGeneration
}

// ---------------------------------------------------------------------------
// TV D-Pad 焦点
// ---------------------------------------------------------------------------

/** TV 焦点区。 */
enum class VodTvFocusZone {
    CATEGORY_BAR,
    POSTER_GRID,
    DETAIL_MAIN,
    DETAIL_SOURCE_GROUP,
    DETAIL_EPISODE_GRID,
}

/** D-Pad 方向。 */
enum class VodDpadDirection { LEFT, RIGHT, UP, DOWN }

/** 焦点移动结果。 */
data class VodFocusResult(
    val zone: VodTvFocusZone,
    val index: Int,
    /** 是否需要把焦点从当前区转移到跨区目标。 */
    val crossedZone: Boolean = false,
)

/** TV D-Pad 焦点策略。 */
object VodTvFocusPolicy {

    /** 线性索引在边界停止，不循环。 */
    fun moveLinear(current: Int, direction: VodDpadDirection, count: Int): Int {
        if (count <= 0) return 0
        val next = when (direction) {
            VodDpadDirection.LEFT -> current - 1
            VodDpadDirection.RIGHT -> current + 1
            else -> current
        }
        return next.coerceIn(0, count - 1)
    }

    /** 网格四向移动，按列数换算上下移动，边缘停止不越界。 */
    fun moveGrid(
        current: Int,
        direction: VodDpadDirection,
        columns: Int,
        count: Int,
    ): Int {
        if (count <= 0 || columns <= 0) return 0
        val next = when (direction) {
            VodDpadDirection.LEFT -> current - 1
            VodDpadDirection.RIGHT -> current + 1
            VodDpadDirection.UP -> current - columns
            VodDpadDirection.DOWN -> current + columns
        }
        return next.coerceIn(0, count - 1)
    }

    /**
     * 跨区转移：分类栏向下进海报网格（优先回到上次聚焦列），海报网格首行向上回分类栏；
     * 详情页三区上下切换。边界处不隐式跨区。
     *
     * @param lastGridFocusIndex 海报网格上次聚焦索引，用于回到上次聚焦列
     */
    fun crossZone(
        zone: VodTvFocusZone,
        direction: VodDpadDirection,
        lastGridFocusIndex: Int = 0,
    ): VodFocusResult? = when (zone) {
        VodTvFocusZone.CATEGORY_BAR -> if (direction == VodDpadDirection.DOWN) {
            VodFocusResult(VodTvFocusZone.POSTER_GRID, lastGridFocusIndex, crossedZone = true)
        } else {
            null
        }
        VodTvFocusZone.POSTER_GRID -> if (direction == VodDpadDirection.UP) {
            VodFocusResult(VodTvFocusZone.CATEGORY_BAR, 0, crossedZone = true)
        } else {
            null
        }
        VodTvFocusZone.DETAIL_MAIN -> if (direction == VodDpadDirection.DOWN) {
            VodFocusResult(VodTvFocusZone.DETAIL_SOURCE_GROUP, 0, crossedZone = true)
        } else {
            null
        }
        VodTvFocusZone.DETAIL_SOURCE_GROUP -> when (direction) {
            VodDpadDirection.UP -> VodFocusResult(VodTvFocusZone.DETAIL_MAIN, 0, crossedZone = true)
            VodDpadDirection.DOWN -> VodFocusResult(VodTvFocusZone.DETAIL_EPISODE_GRID, 0, crossedZone = true)
            else -> null
        }
        VodTvFocusZone.DETAIL_EPISODE_GRID -> if (direction == VodDpadDirection.UP) {
            VodFocusResult(VodTvFocusZone.DETAIL_SOURCE_GROUP, 0, crossedZone = true)
        } else {
            null
        }
    }

    /**
     * 翻页刷新后焦点锚定：原焦点作品仍在则回到原索引；否则回退到同索引最近邻；
     * 列表为空回退首项，不重置到固定首项以外的位置。
     */
    fun anchorAfterRefresh(
        previousIndex: Int,
        previousCount: Int,
        newCount: Int,
        previousWorkStillPresent: Boolean,
    ): Int {
        if (newCount <= 0) return 0
        if (previousWorkStillPresent && previousIndex in 0 until newCount) return previousIndex
        val nearest = previousIndex.coerceIn(0, newCount - 1)
        if (previousCount > 0 && nearest in 0 until newCount) return nearest
        return 0
    }
}
