package com.livetv.android.util

/**
 * 播放页按键路由纯策略（无 Android 依赖，可纯 JVM 单测）。
 *
 * 常量值与 `android.view.KeyEvent` 保持一致，覆盖：
 * - TV 端正常播放态：上下切台、左键/菜单键呼出侧边选台栏、OK 呼出控制器（错误态手动重置）；
 * - TV 端抽屉打开态：方向键与确认键交还列表，右键/返回键收起抽屉；
 * - 控制器打开态：方向键交还 `PlayerView`，返回键收起控制器；
 * - 触控端锁屏态：返回键仅提示解锁，防误退；
 * - 电视端 EPG 覆层态：纯播放态（含 4 秒切台轻提示期）维持左开抽屉、确认开控制条、上下切台，
 *   闲置右键按需展开节目流；展开态下左右移动节目焦点、确认或返回直接收起回纯播放态。
 */
object PlayerKeyPolicy {

    const val KEYCODE_BACK = 4
    const val KEYCODE_DPAD_UP = 19
    const val KEYCODE_DPAD_DOWN = 20
    const val KEYCODE_DPAD_LEFT = 21
    const val KEYCODE_DPAD_RIGHT = 22
    const val KEYCODE_DPAD_CENTER = 23
    const val KEYCODE_ENTER = 66
    const val KEYCODE_MENU = 82

    /**
     * 电视端 EPG 覆层状态。纯播放（[HIDDEN]）时按键语义与升级前逐字一致；
     * 生产覆层在 HIDDEN / EXPANDED 间切换，COMPACT 仅保留用于按键策略兼容与单测覆盖。
     */
    enum class EpgOverlayState {
        /** 覆层未呼出：纯播放态，沿用既有按键表。 */
        HIDDEN,

        /** 底部紧凑信息条可见：左右键与确认键展开节目流；仅保留用于按键策略兼容与单测覆盖。 */
        COMPACT,

        /** 展开节目流可见：左右键移动节目焦点，确认键收起回信息条。 */
        EXPANDED,
    }

    enum class KeyAction {
        PASS_THROUGH,
        SWITCH_PREV_CHANNEL,
        SWITCH_NEXT_CHANNEL,
        OPEN_DRAWER,
        CLOSE_DRAWER,
        OPEN_CONTROLLER,
        CLOSE_CONTROLLER,
        MANUAL_RESET,
        SHOW_LOCKED_HINT,
        /** 紧凑条 / 纯播放态呼出完整节目流。 */
        EXPAND_EPG_GUIDE,
        /** 展开态收起回紧凑信息条。 */
        COLLAPSE_EPG_GUIDE,
        /** 紧凑态收起覆层回纯播放。 */
        HIDE_EPG_GUIDE,
        /** 展开态左右键在节目间移动焦点。 */
        MOVE_EPG_FOCUS_PREV,
        MOVE_EPG_FOCUS_NEXT,
    }

    /**
     * 解析方向键 / 确认键的路由动作。
     *
     * 优先级（先判定者胜出，覆层态不得绕过）：锁屏 → 错误卡 → 抽屉 → 控制器 → EPG 覆层 →
     * 纯播放。所有新增参数都有默认值，既有调用点与单测无需改动即保持原行为。
     */
    fun resolveDispatchKeyDown(
        keyCode: Int,
        /** 是否由触控端共享外框接管按键语义（手机端传 `true`，TV 端传 `false`）。 */
        isTouchChrome: Boolean,
        isDrawerOpen: Boolean,
        isControllerOpenedByUser: Boolean,
        isErrorState: Boolean,
        /** 触控端"锁屏"标记：锁屏后硬件方向键/确认键不得再切台或呼出控制器。 */
        isScreenLocked: Boolean = false,
        /**
         * TV 端错误卡是否可见。错误卡内「重试」「选台」是真实可聚焦按钮，
         * 此时方向键与确认键必须透传给焦点系统，不能被仲裁成切台/重载。
         */
        isErrorPanelVisible: Boolean = false,
        /** 电视端 EPG 覆层状态，默认 [EpgOverlayState.HIDDEN] 保持既有语义。 */
        epgOverlayState: EpgOverlayState = EpgOverlayState.HIDDEN,
    ): KeyAction {
        // 锁屏语义只对触控端生效，但策略层保持纯粹：锁屏时一律透传，由视图层决定忽略。
        if (isScreenLocked) {
            return KeyAction.PASS_THROUGH
        }
        // 错误卡接管输入：先于抽屉/控制器/覆层判断，避免确认键被映射为 MANUAL_RESET 或展开而抢走按钮焦点。
        if (isErrorPanelVisible) {
            return KeyAction.PASS_THROUGH
        }
        if (isDrawerOpen) {
            return if (!isTouchChrome && keyCode == KEYCODE_DPAD_RIGHT) {
                KeyAction.CLOSE_DRAWER
            } else {
                KeyAction.PASS_THROUGH
            }
        }
        if (isControllerOpenedByUser) {
            return KeyAction.PASS_THROUGH
        }

        // EPG 展开态：仅 TV 端、且非错误态时改写左右键与确认键；上下键恒为切台。
        if (!isTouchChrome && !isErrorState && epgOverlayState == EpgOverlayState.EXPANDED) {
            when (keyCode) {
                KEYCODE_DPAD_UP -> return KeyAction.SWITCH_PREV_CHANNEL
                KEYCODE_DPAD_DOWN -> return KeyAction.SWITCH_NEXT_CHANNEL
                KEYCODE_DPAD_LEFT -> return KeyAction.MOVE_EPG_FOCUS_PREV
                KEYCODE_DPAD_RIGHT -> return KeyAction.MOVE_EPG_FOCUS_NEXT
                KEYCODE_DPAD_CENTER, KEYCODE_ENTER -> return KeyAction.COLLAPSE_EPG_GUIDE
                else -> Unit // 其余键（含菜单键）落到下面的纯播放分支，保持抽屉可达
            }
        }

        // 纯播放分支（含 4 秒轻提示期）：左键开抽屉、确认开控制条维持不变，闲置右键按需展开节目流。
        return when (keyCode) {
            KEYCODE_DPAD_UP -> KeyAction.SWITCH_PREV_CHANNEL
            KEYCODE_DPAD_DOWN -> KeyAction.SWITCH_NEXT_CHANNEL
            KEYCODE_DPAD_LEFT, KEYCODE_MENU ->
                if (!isTouchChrome) KeyAction.OPEN_DRAWER else KeyAction.PASS_THROUGH
            KEYCODE_DPAD_RIGHT ->
                if (!isTouchChrome && !isErrorState) KeyAction.EXPAND_EPG_GUIDE else KeyAction.PASS_THROUGH
            KEYCODE_DPAD_CENTER, KEYCODE_ENTER ->
                if (isErrorState) KeyAction.MANUAL_RESET else KeyAction.OPEN_CONTROLLER
            else -> KeyAction.PASS_THROUGH
        }
    }

    /**
     * 解析返回键。优先级：触控锁屏 → 抽屉 → 控制器 → EPG 覆层逐层退回 → 透传退出。
     *
     * 覆层态下返回不退出播放器：展开态先收起回紧凑条，紧凑态再收起回纯播放，两层都
     * 消费掉返回事件；只有纯播放态才把返回交还 Activity。
     */
    fun resolveBackKeyDown(
        isTouchChrome: Boolean,
        isScreenLocked: Boolean,
        isDrawerOpen: Boolean,
        isControllerVisible: Boolean,
        /** 电视端 EPG 覆层状态，默认 [EpgOverlayState.HIDDEN] 保持既有语义。 */
        epgOverlayState: EpgOverlayState = EpgOverlayState.HIDDEN,
    ): KeyAction = when {
        isTouchChrome && isScreenLocked -> KeyAction.SHOW_LOCKED_HINT
        isDrawerOpen -> KeyAction.CLOSE_DRAWER
        isControllerVisible -> KeyAction.CLOSE_CONTROLLER
        epgOverlayState == EpgOverlayState.EXPANDED -> KeyAction.COLLAPSE_EPG_GUIDE
        epgOverlayState == EpgOverlayState.COMPACT -> KeyAction.HIDE_EPG_GUIDE
        else -> KeyAction.PASS_THROUGH
    }

    /**
     * 覆层视图收起后的状态归位（无 Android 依赖，可纯 JVM 单测）。
     *
     * 自动超时、打开抽屉、错误卡、收起、切台重置等路径都会把紧凑条或展开面板移出视图。
     * 只要紧凑条与展开面板都不再可见，状态必须落到 [EpgOverlayState.HIDDEN]；否则残留的
     * COMPACT / EXPANDED 会把正常播放态的第一次返回键误判为「收起覆层」而吞掉。
     *
     * 注意展开态下紧凑条同样不可见，因此不能只看紧凑条，必须两个视图一起判定。
     * 任一视图仍可见时保留当前状态，交给对应状态机继续处理。
     */
    fun epgStateAfterOverlayHidden(
        current: EpgOverlayState,
        epgBarVisible: Boolean,
        guideVisible: Boolean,
    ): EpgOverlayState = if (!epgBarVisible && !guideVisible) EpgOverlayState.HIDDEN else current
}
