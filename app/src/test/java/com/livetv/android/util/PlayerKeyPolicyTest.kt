package com.livetv.android.util

import com.livetv.android.util.PlayerKeyPolicy.KeyAction
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [PlayerKeyPolicy] 纯 JVM 单元测试：完整覆盖 TV 遥控器选台栏、切台、控制器与触控锁屏的按键仲裁。
 */
class PlayerKeyPolicyTest {

    @Test
    fun `tv normal playback maps up down to channel switch, left or menu to drawer, ok to controller`() {
        assertEquals(
            KeyAction.SWITCH_PREV_CHANNEL,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_UP,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = false,
            ),
        )
        assertEquals(
            KeyAction.SWITCH_NEXT_CHANNEL,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_DOWN,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = false,
            ),
        )
        assertEquals(
            KeyAction.OPEN_DRAWER,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_LEFT,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = false,
            ),
        )
        assertEquals(
            KeyAction.OPEN_DRAWER,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_MENU,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = false,
            ),
        )
        assertEquals(
            KeyAction.OPEN_CONTROLLER,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_CENTER,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = false,
            ),
        )
        assertEquals(
            KeyAction.EXPAND_EPG_GUIDE,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_RIGHT,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = false,
            ),
        )
    }

    @Test
    fun `ok key in error state triggers manual reset`() {
        assertEquals(
            KeyAction.MANUAL_RESET,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_CENTER,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = true,
            ),
        )
        assertEquals(
            KeyAction.MANUAL_RESET,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_ENTER,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = true,
            ),
        )
    }

    @Test
    fun `tv drawer open passes up down ok to list and uses right to close drawer`() {
        listOf(
            PlayerKeyPolicy.KEYCODE_DPAD_UP,
            PlayerKeyPolicy.KEYCODE_DPAD_DOWN,
            PlayerKeyPolicy.KEYCODE_DPAD_CENTER,
            PlayerKeyPolicy.KEYCODE_ENTER,
            PlayerKeyPolicy.KEYCODE_DPAD_LEFT,
        ).forEach { code ->
            assertEquals(
                KeyAction.PASS_THROUGH,
                PlayerKeyPolicy.resolveDispatchKeyDown(
                    keyCode = code,
                    isTouchChrome = false,
                    isDrawerOpen = true,
                    isControllerOpenedByUser = false,
                    isErrorState = false,
                ),
            )
        }
        assertEquals(
            KeyAction.CLOSE_DRAWER,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_RIGHT,
                isTouchChrome = false,
                isDrawerOpen = true,
                isControllerOpenedByUser = false,
                isErrorState = false,
            ),
        )
    }

    @Test
    fun `controller open passes all directional keys through to player view`() {
        listOf(
            PlayerKeyPolicy.KEYCODE_DPAD_UP,
            PlayerKeyPolicy.KEYCODE_DPAD_DOWN,
            PlayerKeyPolicy.KEYCODE_DPAD_LEFT,
            PlayerKeyPolicy.KEYCODE_DPAD_RIGHT,
            PlayerKeyPolicy.KEYCODE_DPAD_CENTER,
            PlayerKeyPolicy.KEYCODE_MENU,
        ).forEach { code ->
            assertEquals(
                KeyAction.PASS_THROUGH,
                PlayerKeyPolicy.resolveDispatchKeyDown(
                    keyCode = code,
                    isTouchChrome = false,
                    isDrawerOpen = false,
                    isControllerOpenedByUser = true,
                    isErrorState = false,
                ),
            )
        }
    }

    @Test
    fun `locked screen ignores dpad and center so hardware keys cannot switch channels`() {
        // 锁屏后：上/下/左/右/确认/菜单均不再切台、不再呼出控制器（保持锁屏语义一致）
        listOf(
            PlayerKeyPolicy.KEYCODE_DPAD_UP,
            PlayerKeyPolicy.KEYCODE_DPAD_DOWN,
            PlayerKeyPolicy.KEYCODE_DPAD_LEFT,
            PlayerKeyPolicy.KEYCODE_DPAD_RIGHT,
            PlayerKeyPolicy.KEYCODE_DPAD_CENTER,
            PlayerKeyPolicy.KEYCODE_ENTER,
            PlayerKeyPolicy.KEYCODE_MENU,
        ).forEach { keyCode ->
            assertEquals(
                "keyCode=$keyCode",
                KeyAction.PASS_THROUGH,
                PlayerKeyPolicy.resolveDispatchKeyDown(
                    keyCode = keyCode,
                    isTouchChrome = true,
                    isDrawerOpen = false,
                    isControllerOpenedByUser = false,
                    isErrorState = false,
                    isScreenLocked = true,
                ),
            )
        }
    }

    @Test
    fun `locked screen does not block unlocking via touch overlay`() {
        // 锁屏只吞按键，解锁按钮的点击链路不经过该策略，这里只固化"策略不返回额外动作"
        assertEquals(
            KeyAction.PASS_THROUGH,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_CENTER,
                isTouchChrome = true,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = true,
                isScreenLocked = true,
            ),
        )
    }

    @Test
    fun `back key prioritizes touch lock, then drawer on both tv and touch, then controller, then exit`() {
        assertEquals(
            KeyAction.SHOW_LOCKED_HINT,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = true,
                isScreenLocked = true,
                isDrawerOpen = false,
                isControllerVisible = false,
            ),
        )
        assertEquals(
            KeyAction.CLOSE_DRAWER,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = false,
                isScreenLocked = false,
                isDrawerOpen = true,
                isControllerVisible = false,
            ),
        )
        assertEquals(
            KeyAction.CLOSE_DRAWER,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = true,
                isScreenLocked = false,
                isDrawerOpen = true,
                isControllerVisible = true,
            ),
        )
        assertEquals(
            KeyAction.CLOSE_CONTROLLER,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = false,
                isScreenLocked = false,
                isDrawerOpen = false,
                isControllerVisible = true,
            ),
        )
        assertEquals(
            KeyAction.PASS_THROUGH,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = false,
                isScreenLocked = false,
                isDrawerOpen = false,
                isControllerVisible = false,
            ),
        )
    }

    @Test
    fun `visible error panel hands every dpad key back to the focus system`() {
        // 错误卡里的「重试」「选台」是真按钮：方向键必须能移动焦点，确认键必须能点击
        listOf(
            PlayerKeyPolicy.KEYCODE_DPAD_UP,
            PlayerKeyPolicy.KEYCODE_DPAD_DOWN,
            PlayerKeyPolicy.KEYCODE_DPAD_LEFT,
            PlayerKeyPolicy.KEYCODE_DPAD_RIGHT,
            PlayerKeyPolicy.KEYCODE_DPAD_CENTER,
            PlayerKeyPolicy.KEYCODE_ENTER,
            PlayerKeyPolicy.KEYCODE_MENU,
        ).forEach { keyCode ->
            assertEquals(
                "keyCode=$keyCode 应透传给错误卡按钮",
                KeyAction.PASS_THROUGH,
                PlayerKeyPolicy.resolveDispatchKeyDown(
                    keyCode = keyCode,
                    isTouchChrome = false,
                    isDrawerOpen = false,
                    isControllerOpenedByUser = false,
                    isErrorState = true,
                    isScreenLocked = false,
                    isErrorPanelVisible = true,
                ),
            )
        }
    }

    @Test
    fun `error state without error panel still reloads on center key`() {
        // 回归护栏：没有可聚焦错误卡（手机端/旧路径）时，确认键仍是重试
        assertEquals(
            KeyAction.MANUAL_RESET,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_CENTER,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = true,
                isScreenLocked = false,
                isErrorPanelVisible = false,
            ),
        )
    }

    // ---- 电视端 EPG 覆层态 ----

    private fun dispatchWithOverlay(keyCode: Int, overlay: PlayerKeyPolicy.EpgOverlayState) =
        PlayerKeyPolicy.resolveDispatchKeyDown(
            keyCode = keyCode,
            isTouchChrome = false,
            isDrawerOpen = false,
            isControllerOpenedByUser = false,
            isErrorState = false,
            epgOverlayState = overlay,
        )

    @Test
    fun `compact overlay keeps drawer and controller keys intact while right expands guide`() {
        val c = PlayerKeyPolicy.EpgOverlayState.COMPACT
        assertEquals(KeyAction.OPEN_DRAWER, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_DPAD_LEFT, c))
        assertEquals(KeyAction.EXPAND_EPG_GUIDE, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_DPAD_RIGHT, c))
        assertEquals(KeyAction.OPEN_CONTROLLER, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_DPAD_CENTER, c))
        assertEquals(KeyAction.OPEN_CONTROLLER, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_ENTER, c))
        assertEquals(KeyAction.SWITCH_PREV_CHANNEL, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_DPAD_UP, c))
        assertEquals(KeyAction.SWITCH_NEXT_CHANNEL, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_DPAD_DOWN, c))
    }

    @Test
    fun `expanded overlay left right move focus and center collapses`() {
        val e = PlayerKeyPolicy.EpgOverlayState.EXPANDED
        assertEquals(KeyAction.MOVE_EPG_FOCUS_PREV, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_DPAD_LEFT, e))
        assertEquals(KeyAction.MOVE_EPG_FOCUS_NEXT, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_DPAD_RIGHT, e))
        assertEquals(KeyAction.COLLAPSE_EPG_GUIDE, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_DPAD_CENTER, e))
        assertEquals(KeyAction.COLLAPSE_EPG_GUIDE, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_ENTER, e))
        assertEquals(KeyAction.SWITCH_PREV_CHANNEL, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_DPAD_UP, e))
        assertEquals(KeyAction.SWITCH_NEXT_CHANNEL, dispatchWithOverlay(PlayerKeyPolicy.KEYCODE_DPAD_DOWN, e))
    }

    @Test
    fun `overlay never bypasses locked error drawer controller priority`() {
        val e = PlayerKeyPolicy.EpgOverlayState.EXPANDED
        // 抽屉优先于覆层
        assertEquals(
            KeyAction.PASS_THROUGH,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_LEFT,
                isTouchChrome = false,
                isDrawerOpen = true,
                isControllerOpenedByUser = false,
                isErrorState = false,
                epgOverlayState = e,
            ),
        )
        // 错误卡优先于覆层
        assertEquals(
            KeyAction.PASS_THROUGH,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_CENTER,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = false,
                isErrorPanelVisible = true,
                epgOverlayState = e,
            ),
        )
        // 控制器打开时透传给 PlayerView
        assertEquals(
            KeyAction.PASS_THROUGH,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_RIGHT,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = true,
                isErrorState = false,
                epgOverlayState = e,
            ),
        )
    }

    @Test
    fun `overlay on touch chrome or error state keeps legacy semantics`() {
        // 手机端（触控 chrome）不吃覆层语义
        assertEquals(
            KeyAction.PASS_THROUGH,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_LEFT,
                isTouchChrome = true,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = false,
                epgOverlayState = PlayerKeyPolicy.EpgOverlayState.COMPACT,
            ),
        )
        // 错误态保留确认键重试，不被覆层吞掉
        assertEquals(
            KeyAction.MANUAL_RESET,
            PlayerKeyPolicy.resolveDispatchKeyDown(
                keyCode = PlayerKeyPolicy.KEYCODE_DPAD_CENTER,
                isTouchChrome = false,
                isDrawerOpen = false,
                isControllerOpenedByUser = false,
                isErrorState = true,
                epgOverlayState = PlayerKeyPolicy.EpgOverlayState.EXPANDED,
            ),
        )
    }

    @Test
    fun `back key steps out of overlay one layer at a time`() {
        assertEquals(
            KeyAction.COLLAPSE_EPG_GUIDE,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = false,
                isScreenLocked = false,
                isDrawerOpen = false,
                isControllerVisible = false,
                epgOverlayState = PlayerKeyPolicy.EpgOverlayState.EXPANDED,
            ),
        )
        assertEquals(
            KeyAction.HIDE_EPG_GUIDE,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = false,
                isScreenLocked = false,
                isDrawerOpen = false,
                isControllerVisible = false,
                epgOverlayState = PlayerKeyPolicy.EpgOverlayState.COMPACT,
            ),
        )
        // 隐藏态维持既有透传
        assertEquals(
            KeyAction.PASS_THROUGH,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = false,
                isScreenLocked = false,
                isDrawerOpen = false,
                isControllerVisible = false,
            ),
        )
    }

    @Test
    fun `back key overlay never bypasses locked drawer controller priority`() {
        assertEquals(
            KeyAction.SHOW_LOCKED_HINT,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = true,
                isScreenLocked = true,
                isDrawerOpen = false,
                isControllerVisible = false,
                epgOverlayState = PlayerKeyPolicy.EpgOverlayState.EXPANDED,
            ),
        )
        assertEquals(
            KeyAction.CLOSE_DRAWER,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = false,
                isScreenLocked = false,
                isDrawerOpen = true,
                isControllerVisible = false,
                epgOverlayState = PlayerKeyPolicy.EpgOverlayState.EXPANDED,
            ),
        )
        assertEquals(
            KeyAction.CLOSE_CONTROLLER,
            PlayerKeyPolicy.resolveBackKeyDown(
                isTouchChrome = false,
                isScreenLocked = false,
                isDrawerOpen = false,
                isControllerVisible = true,
                epgOverlayState = PlayerKeyPolicy.EpgOverlayState.COMPACT,
            ),
        )
    }

    @Test
    fun `overlay state homes to hidden when both compact bar and guide are gone`() {
        val current = PlayerKeyPolicy.EpgOverlayState.values()
        // 两视图都不可见（自动超时、抽屉、错误卡、收起、切台重置）：任何残留态都归位 HIDDEN，
        // 避免正常播放态的第一次返回键被误判为「收起覆层」而吞掉。
        current.forEach { state ->
            assertEquals(
                PlayerKeyPolicy.EpgOverlayState.HIDDEN,
                PlayerKeyPolicy.epgStateAfterOverlayHidden(
                    current = state,
                    epgBarVisible = false,
                    guideVisible = false,
                ),
            )
        }
    }

    @Test
    fun `overlay state stays put while compact bar or guide is still visible`() {
        // 展开态紧凑条同样 GONE，但展开面板仍可见：不能因紧凑条不可见就误归位，
        // 否则展开态会被打回 HIDDEN，左右键移动节目焦点随即失效。
        assertEquals(
            PlayerKeyPolicy.EpgOverlayState.EXPANDED,
            PlayerKeyPolicy.epgStateAfterOverlayHidden(
                current = PlayerKeyPolicy.EpgOverlayState.EXPANDED,
                epgBarVisible = false,
                guideVisible = true,
            ),
        )
        // 紧凑条可见、展开面板不可见：保留紧凑态，返回键仍按「收起覆层」消费一次。
        assertEquals(
            PlayerKeyPolicy.EpgOverlayState.COMPACT,
            PlayerKeyPolicy.epgStateAfterOverlayHidden(
                current = PlayerKeyPolicy.EpgOverlayState.COMPACT,
                epgBarVisible = true,
                guideVisible = false,
            ),
        )
        // 两视图都可见也保持原态（防御性，正常状态机不会出现该组合）。
        assertEquals(
            PlayerKeyPolicy.EpgOverlayState.EXPANDED,
            PlayerKeyPolicy.epgStateAfterOverlayHidden(
                current = PlayerKeyPolicy.EpgOverlayState.EXPANDED,
                epgBarVisible = true,
                guideVisible = true,
            ),
        )
    }
}
