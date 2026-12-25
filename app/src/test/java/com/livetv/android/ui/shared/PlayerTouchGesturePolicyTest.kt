package com.livetv.android.ui.shared

import com.livetv.android.ui.mobile.PlayerChromeCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 全局播放器共享手势仲裁状态机与 Chrome 能力位纯 JVM 单元测试。
 */
class PlayerTouchGesturePolicyTest {

    @Test
    fun `LIVE mode disables horizontal seek and long press speed while keeping basic gestures`() {
        val sm = PlayerTouchGestureStateMachine(
            capabilities = PlayerGestureCapabilities.LIVE,
            touchSlopPx = 16f,
            edgeExclusionPx = 48f,
        )

        // 按下中心区域：LIVE 不调度长按
        val scheduled = sm.onDown(
            xPx = 500f,
            yPx = 300f,
            viewWidthPx = 1000,
            isLocked = false,
            overlayBlocking = false,
            currentPositionMs = 60_000L,
            durationMs = 300_000L,
        )
        assertFalse("LIVE 模式禁止调度长按倍速", scheduled)
        assertEquals(
            PlayerGestureAction.None,
            sm.onLongPressTimeout(isLocked = false, overlayBlocking = false),
        )

        // 横向滑屏在 LIVE 模式下被静默屏蔽
        val horiz = sm.onMove(
            xPx = 700f,
            yPx = 305f,
            viewWidthPx = 1000,
            viewHeightPx = 600,
            isLocked = false,
            overlayBlocking = false,
        )
        assertEquals(PlayerGestureAction.None, horiz)
        assertEquals(PlayerGestureKind.NONE, sm.activeGesture)
        assertEquals(PlayerGestureAction.None, sm.onUpOrCancel(isCancel = false))

        // 单击、双击、左侧亮度、右侧音量正常生效
        assertEquals(
            PlayerGestureAction.ToggleControls,
            sm.onSingleTap(isLocked = false, overlayBlocking = false),
        )
        assertEquals(
            PlayerGestureAction.TogglePlayPause,
            sm.onDoubleTap(isLocked = false, overlayBlocking = false),
        )

        sm.onDown(xPx = 200f, yPx = 300f, viewWidthPx = 1000, isLocked = false, overlayBlocking = false)
        assertTrue(
            sm.onMove(200f, 200f, 1000, 600, isLocked = false, overlayBlocking = false)
                is PlayerGestureAction.AdjustBrightness,
        )
        assertEquals(PlayerGestureAction.DragEnded, sm.onUpOrCancel(isCancel = false))

        sm.onDown(xPx = 800f, yPx = 300f, viewWidthPx = 1000, isLocked = false, overlayBlocking = false)
        assertTrue(
            sm.onMove(800f, 200f, 1000, 600, isLocked = false, overlayBlocking = false)
                is PlayerGestureAction.AdjustVolume,
        )
        assertEquals(PlayerGestureAction.DragEnded, sm.onUpOrCancel(isCancel = false))
    }

    @Test
    fun `VOD mode horizontal drag previews target time and commits only on finger release`() {
        val sm = PlayerTouchGestureStateMachine(
            capabilities = PlayerGestureCapabilities.VOD,
            touchSlopPx = 16f,
            edgeExclusionPx = 48f,
        )
        val startMs = 24 * 60 * 1_000L + 10_000L // 00:24:10
        val durationMs = 2 * 3600 * 1_000L

        assertTrue(
            sm.onDown(
                xPx = 500f,
                yPx = 300f,
                viewWidthPx = 1000,
                isLocked = false,
                overlayBlocking = false,
                currentPositionMs = startMs,
                durationMs = durationMs,
            ),
        )

        // 右滑 1/6 屏宽（慢速 G(v)=1.0）→ +20s（120s * 1/6）
        val preview = sm.onMove(
            xPx = 500f + (1000f / 6f),
            yPx = 302f,
            viewWidthPx = 1000,
            viewHeightPx = 600,
            isLocked = false,
            overlayBlocking = false,
            eventTimeMs = 1_000L,
        ) as PlayerGestureAction.SeekPreview
        assertEquals(startMs + 20_000L, preview.targetPositionMs)
        assertEquals(durationMs, preview.durationMs)
        assertEquals(20_000L, preview.deltaMs)
        assertEquals("00:24:30 (+20s)", preview.formattedLabel)

        // 松手才执行一次精确 seek
        val committed = sm.onUpOrCancel(isCancel = false) as PlayerGestureAction.SeekCommitted
        assertEquals(startMs + 20_000L, committed.targetPositionMs)
        assertEquals(PlayerGestureKind.NONE, sm.activeGesture)

        // Cancel 时不提交 seek
        sm.onDown(500f, 300f, 1000, isLocked = false, overlayBlocking = false, startMs, durationMs)
        sm.onMove(300f, 300f, 1000, 600, isLocked = false, overlayBlocking = false)
        assertEquals(PlayerGestureAction.SeekCancelled, sm.onUpOrCancel(isCancel = true))
    }

    @Test
    fun `speed gain G(v) is continuous within 1_0 to 3_0 without step jumps`() {
        assertEquals(1.0f, PlayerTouchGestureStateMachine.computeSpeedGain(0f), 0.0001f)
        assertEquals(1.0f, PlayerTouchGestureStateMachine.computeSpeedGain(300f), 0.0001f)
        assertEquals(3.0f, PlayerTouchGestureStateMachine.computeSpeedGain(2400f), 0.0001f)
        assertEquals(3.0f, PlayerTouchGestureStateMachine.computeSpeedGain(5000f), 0.0001f)

        var prev = PlayerTouchGestureStateMachine.computeSpeedGain(300f)
        for (v in 350..2400 step 50) {
            val cur = PlayerTouchGestureStateMachine.computeSpeedGain(v.toFloat())
            assertTrue("G(v) 必须单调不减且连续: v=$v, prev=$prev, cur=$cur", cur >= prev && (cur - prev) < 0.2f)
            prev = cur
        }
    }

    @Test
    fun `seek ignores deltas below 1000ms unknown duration and clamps to 0_D`() {
        val sm = PlayerTouchGestureStateMachine(
            capabilities = PlayerGestureCapabilities.VOD,
            touchSlopPx = 16f,
            edgeExclusionPx = 48f,
        )

        // 1) |deltaMs| < 1_000ms 不提交 seekTo
        sm.onDown(500f, 300f, 1000, isLocked = false, overlayBlocking = false, 5_000L, 10_000L)
        sm.onMove(520f, 300f, 1000, 600, isLocked = false, overlayBlocking = false)
        assertEquals(PlayerGestureAction.SeekCancelled, sm.onUpOrCancel(isCancel = false))

        // 2) 时长未知 (<= 0 / null) 忽略横向寻址
        sm.onDown(500f, 300f, 1000, isLocked = false, overlayBlocking = false, 30_000L, null)
        assertEquals(
            PlayerGestureAction.None,
            sm.onMove(800f, 300f, 1000, 600, isLocked = false, overlayBlocking = false),
        )

        // 3) 目标时间严格钳制在 [0, D]
        sm.onDown(500f, 300f, 1000, isLocked = false, overlayBlocking = false, 5_000L, 60_000L)
        val clampedMin = sm.onMove(100f, 300f, 1000, 600, isLocked = false, overlayBlocking = false)
            as PlayerGestureAction.SeekPreview
        assertEquals(0L, clampedMin.targetPositionMs)
        assertEquals(PlayerGestureAction.SeekCommitted(0L), sm.onUpOrCancel(isCancel = false))

        sm.onDown(500f, 300f, 1000, isLocked = false, overlayBlocking = false, 55_000L, 60_000L)
        val clampedMax = sm.onMove(950f, 300f, 1000, 600, isLocked = false, overlayBlocking = false)
            as PlayerGestureAction.SeekPreview
        assertEquals(60_000L, clampedMax.targetPositionMs)
    }

    @Test
    fun `feedback layer is non-intercepting and haptics only use performHapticFeedback`() {
        val layout = File("src/main/res/layout/view_mobile_player_chrome.xml").readText(Charsets.UTF_8)
        val layerBlock = layout.substringAfter("@+id/chrome_gesture_feedback_layer").substringBefore(">")
        assertTrue(layerBlock.contains("android:clickable=\"false\""))
        assertTrue(layerBlock.contains("android:focusable=\"false\""))

        val vodPlayer = File("src/main/java/com/livetv/android/ui/vod/VodPlayerActivity.kt").readText(Charsets.UTF_8)
        val livePlayer = File("src/main/java/com/livetv/android/ui/mobile/MobileNativePlayerActivity.kt").readText(Charsets.UTF_8)
        val chrome = File("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt").readText(Charsets.UTF_8)
        assertTrue("VodPlayerActivity 失焦必须释放手势", vodPlayer.contains("gestureController.release()"))
        assertTrue("MobileNativePlayerActivity 失焦必须释放手势", livePlayer.contains("gestureController?.release()"))
        assertTrue(vodPlayer.contains("performHapticFeedback("))
        assertTrue(chrome.contains("performHapticFeedback("))
        assertFalse("严禁直接调用 Vibrator", vodPlayer.contains("Vibrator") || livePlayer.contains("Vibrator") || chrome.contains("Vibrator"))
    }

    @Test
    fun `VOD mode long press activates 2x speed and restores original speed on release or cancel`() {
        val sm = PlayerTouchGestureStateMachine(
            capabilities = PlayerGestureCapabilities.VOD,
            touchSlopPx = 16f,
            edgeExclusionPx = 48f,
        )
        assertTrue(
            sm.onDown(
                xPx = 500f,
                yPx = 300f,
                viewWidthPx = 1000,
                isLocked = false,
                overlayBlocking = false,
            ),
        )
        val started = sm.onLongPressTimeout(
            isLocked = false,
            overlayBlocking = false,
            currentSpeed = 1.25f,
        ) as PlayerGestureAction.SpeedStarted
        assertEquals(2.0f, started.speed, 0.0001f)
        assertEquals(PlayerGestureKind.LONG_PRESS_SPEED, sm.activeGesture)

        // 抬手立即恢复长按前的原倍速
        val ended = sm.onUpOrCancel(isCancel = false) as PlayerGestureAction.SpeedEnded
        assertEquals(1.25f, ended.restoreSpeed, 0.0001f)
        assertEquals(PlayerGestureKind.NONE, sm.activeGesture)

        // CANCEL 同样恢复原倍速
        sm.onDown(500f, 300f, 1000, isLocked = false, overlayBlocking = false)
        sm.onLongPressTimeout(isLocked = false, overlayBlocking = false, currentSpeed = 1.0f)
        val cancelled = sm.onUpOrCancel(isCancel = true) as PlayerGestureAction.SpeedEnded
        assertEquals(1.0f, cancelled.restoreSpeed, 0.0001f)
    }

    @Test
    fun `horizontal swipe cancels pending long press and active long press blocks seek and taps`() {
        val sm = PlayerTouchGestureStateMachine(
            capabilities = PlayerGestureCapabilities.VOD,
            touchSlopPx = 16f,
            edgeExclusionPx = 48f,
        )

        // 场景 A：横向滑动超过阈值即取消长按判定
        assertTrue(
            sm.onDown(
                xPx = 500f,
                yPx = 300f,
                viewWidthPx = 1000,
                isLocked = false,
                overlayBlocking = false,
                currentPositionMs = 30_000L,
                durationMs = 120_000L,
            ),
        )
        assertTrue(
            sm.onMove(540f, 300f, 1000, 600, isLocked = false, overlayBlocking = false)
                is PlayerGestureAction.SeekPreview,
        )
        assertFalse("进入滑动后必须取消待触发长按", sm.longPressPending)
        assertEquals(
            PlayerGestureAction.None,
            sm.onLongPressTimeout(isLocked = false, overlayBlocking = false),
        )
        sm.onUpOrCancel(isCancel = true)

        // 场景 B：进入长按倍速后锁定，滑动/单击/双击均不得误触
        sm.onDown(500f, 300f, 1000, isLocked = false, overlayBlocking = false, 30_000L, 120_000L)
        assertTrue(
            sm.onLongPressTimeout(isLocked = false, overlayBlocking = false)
                is PlayerGestureAction.SpeedStarted,
        )
        assertEquals(
            PlayerGestureAction.None,
            sm.onMove(700f, 300f, 1000, 600, isLocked = false, overlayBlocking = false),
        )
        assertEquals(
            PlayerGestureAction.None,
            sm.onSingleTap(isLocked = false, overlayBlocking = false),
        )
        assertEquals(
            PlayerGestureAction.None,
            sm.onDoubleTap(isLocked = false, overlayBlocking = false),
        )
    }

    @Test
    fun `locked screen and 24dp edge exclusion block all playback gestures`() {
        val sm = PlayerTouchGestureStateMachine(
            capabilities = PlayerGestureCapabilities.VOD,
            touchSlopPx = 16f,
            edgeExclusionPx = 48f,
        )

        // 锁屏拦截全部手势：首次越过拖拽阈值触发一次 LockedDragIntercepted，后续 MOVE 不重复刷屏
        assertFalse(
            sm.onDown(500f, 300f, 1000, isLocked = true, overlayBlocking = false, 30_000L, 120_000L),
        )
        assertEquals(
            PlayerGestureAction.LockedDragIntercepted,
            sm.onMove(700f, 300f, 1000, 600, isLocked = true, overlayBlocking = false),
        )
        assertEquals(
            PlayerGestureAction.None,
            sm.onMove(760f, 300f, 1000, 600, isLocked = true, overlayBlocking = false),
        )
        assertEquals(
            PlayerGestureAction.None,
            sm.onLongPressTimeout(isLocked = true, overlayBlocking = false),
        )
        assertEquals(
            PlayerGestureAction.None,
            sm.onDoubleTap(isLocked = true, overlayBlocking = false),
        )
        assertEquals(
            PlayerGestureAction.ToggleLockHint,
            sm.onSingleTap(isLocked = true, overlayBlocking = false),
        )

        // 左右 24dp 边缘安全区拦截滑动与长按
        assertFalse(
            sm.onDown(20f, 300f, 1000, isLocked = false, overlayBlocking = false, 30_000L, 120_000L),
        )
        assertEquals(
            PlayerGestureAction.None,
            sm.onMove(200f, 300f, 1000, 600, isLocked = false, overlayBlocking = false),
        )
        assertFalse(
            sm.onDown(980f, 300f, 1000, isLocked = false, overlayBlocking = false, 30_000L, 120_000L),
        )
        assertEquals(
            PlayerGestureAction.None,
            sm.onLongPressTimeout(isLocked = false, overlayBlocking = false),
        )
    }

    @Test
    fun `chrome VOD capabilities enable more panel secondary info and preserve LIVE regression boundary`() {
        val vod = PlayerChromeCapabilities.VOD
        assertTrue("VOD 必须开放更多面板", vod.hasMorePanelItems)
        assertTrue("VOD 更多面板必须包含换一条", vod.showVodSkipLine)
        assertTrue("VOD 更多面板应包含画面比例", vod.showAspectRatio)
        assertTrue(vod.supportsSeek)
        assertTrue(vod.supportsSpeed)

        val mgtv = PlayerChromeCapabilities.MGTV
        assertTrue(mgtv.hasMorePanelItems)
        assertFalse("LIVE 不得开启寻址", mgtv.supportsSeek)
        assertFalse("LIVE 不得开启倍速", mgtv.supportsSpeed)
        assertFalse("LIVE 不得开启点播换线", mgtv.showVodSkipLine)

        val layout = File("src/main/res/layout/view_mobile_player_chrome.xml").readText(Charsets.UTF_8)
        val topBarBlock = layout.substringAfter("@+id/chrome_top_bar").substringBefore("<!-- 顶部居中轻量倍速提示胶囊")
        assertTrue("顶栏必须包含只读次级信息槽位", topBarBlock.contains("@+id/chrome_secondary_info"))
        assertTrue("顶栏右上角必须包含更多按钮容器", topBarBlock.contains("@+id/chrome_more_btn_container"))
        val controller = File("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt")
            .readText(Charsets.UTF_8)
        assertTrue(controller.contains("fun setSecondaryInfoLabel("))
        assertFalse("Chrome 控制器保持零 domain/vod 依赖", controller.contains("com.livetv.android.domain.vod"))
    }
}
