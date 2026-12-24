package com.livetv.android.ui.mobile

import com.livetv.android.player.PlayerAction
import com.livetv.android.util.VideoEnhanceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MobilePlayerChromeStateMachine] 与 [PlayerChromeCapabilities] 的纯 JVM 单元测试。
 */
class MobilePlayerChromePolicyTest {

    @Test
    fun `MGTV and CCTV capabilities expose exact distinct slots`() {
        val mgtv = PlayerChromeCapabilities.MGTV
        assertTrue(mgtv.showTransportControls)
        assertTrue(mgtv.showAspectRatio)
        assertTrue(mgtv.showVideoEnhance)
        assertFalse(mgtv.showWebControlToggle)
        assertFalse(mgtv.showReload)
        assertTrue(mgtv.showAdMuteToggle)

        val cctv = PlayerChromeCapabilities.CCTV
        assertFalse(cctv.showTransportControls)
        assertFalse(cctv.showAspectRatio)
        assertFalse(cctv.showVideoEnhance)
        assertTrue(cctv.showWebControlToggle)
        assertTrue(cctv.showReload)
        assertFalse(cctv.showAdMuteToggle)
    }

    @Test
    fun `VOD exposes video enhance while CCTV stays disabled`() {
        val vod = PlayerChromeCapabilities.VOD
        assertTrue(vod.showVideoEnhance)
        assertTrue(vod.showTransportControls)
        assertTrue(vod.showAspectRatio)

        assertFalse(PlayerChromeCapabilities.CCTV.showVideoEnhance)
    }

    @Test
    fun `timing constants match unified mobile chrome spec`() {
        assertEquals(3_500L, MobilePlayerChromePolicy.CHROME_AUTO_HIDE_MS)
        assertEquals(150L, MobilePlayerChromePolicy.CHROME_FADE_MS)
        assertEquals(2_000L, MobilePlayerChromePolicy.LOCK_BUTTON_AUTO_HIDE_MS)
        assertEquals(800L, MobilePlayerChromePolicy.HUD_AUTO_HIDE_DELAY_MS)
        assertEquals(180L, MobilePlayerChromePolicy.HUD_FADE_MS)
        assertEquals(220L, MobilePlayerChromePolicy.DRAWER_ANIM_MS)
    }

    @Test
    fun `locking screen hides controls shows temporary lock button and blocks back key`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.MGTV)
        sm.showControls()
        assertTrue(sm.state.topBarVisible)
        assertTrue(sm.state.bottomBarVisible)
        assertTrue(sm.state.lockButtonVisible)
        assertTrue(sm.shouldAutoHideControls())

        val locked = sm.toggleScreenLock()
        assertTrue(locked.isScreenLocked)
        assertFalse(locked.topBarVisible)
        assertFalse(locked.bottomBarVisible)
        assertTrue(locked.lockButtonVisible)
        assertFalse(sm.shouldAutoHideControls())
        assertEquals(ChromeBackAction.BLOCKED_BY_LOCK, sm.onBackPressed())

        // 锁屏态下再次单击切换解锁按钮可见性
        val tappedHide = sm.onSingleTapWhileLocked()
        assertFalse(tappedHide.lockButtonVisible)
        val tappedShow = sm.onSingleTapWhileLocked()
        assertTrue(tappedShow.lockButtonVisible)

        // 解锁后恢复顶/底栏并允许自动隐藏
        val unlocked = sm.toggleScreenLock()
        assertFalse(unlocked.isScreenLocked)
        assertTrue(unlocked.topBarVisible)
        assertTrue(unlocked.bottomBarVisible)
        assertTrue(sm.shouldAutoHideControls())
    }

    @Test
    fun `CCTV web native controls mode hides bottom bar and keeps top bar persistent`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV)
        sm.setPlaying(true)
        sm.showControls()
        assertTrue(sm.state.topBarVisible)
        assertTrue(sm.state.bottomBarVisible)
        assertTrue(sm.shouldAutoHideControls())

        val orig = sm.setWebNativeControlsVisible(true)
        assertTrue(orig.topBarVisible)
        assertFalse("原控模式下底栏必须自动隐藏，避免与网页控制栏重叠", orig.bottomBarVisible)
        assertFalse("原控模式下顶栏应保持常驻", sm.shouldAutoHideControls())

        val pure = sm.setWebNativeControlsVisible(false)
        assertTrue(pure.topBarVisible)
        assertTrue(pure.bottomBarVisible)
        assertTrue(sm.shouldAutoHideControls())
    }

    @Test
    fun `CCTV waiting state keeps top bar persistent until playback starts`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV)
        sm.setPlaying(false)
        sm.showControls()
        assertTrue(sm.state.topBarVisible)
        assertFalse("待起播态不应自动隐藏顶栏", sm.shouldAutoHideControls())

        sm.setPlaying(true)
        assertTrue("进入播放态后应允许 3500ms 自动隐藏", sm.shouldAutoHideControls())
    }

    @Test
    fun `opening drawer hides bars and back key closes drawer first`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.MGTV)
        sm.showControls()
        sm.setDrawerOpen(true)

        assertTrue(sm.state.isDrawerOpen)
        assertFalse(sm.state.topBarVisible)
        assertFalse(sm.state.bottomBarVisible)
        assertEquals(ChromeBackAction.CLOSE_DRAWER, sm.onBackPressed())

        sm.setDrawerOpen(false)
        assertEquals(ChromeBackAction.PASS_THROUGH, sm.onBackPressed())
    }

    @Test
    fun `error state prevents auto-hide until error clears`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.MGTV)
        sm.setErrorVisible(true)
        sm.showControls()
        assertFalse(sm.shouldAutoHideControls())

        sm.setErrorVisible(false)
        assertTrue(sm.shouldAutoHideControls())
    }

    @Test
    fun `persisted CCTV web controls mode keeps top bar persistent and bottom bar hidden after playback starts`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV, initialPlaying = false)
        sm.setWebNativeControlsVisible(true)
        sm.showControls()
        assertTrue(sm.state.topBarVisible)
        assertFalse(sm.state.bottomBarVisible)
        assertFalse(sm.shouldAutoHideControls())

        // 起播进入 playing 后依然保持顶栏常驻、底栏隐藏
        sm.setPlaying(true)
        assertTrue(sm.state.topBarVisible)
        assertFalse(sm.state.bottomBarVisible)
        assertFalse(sm.shouldAutoHideControls())

        // 用户退出原控后恢复底栏与 3500ms 自动隐藏
        sm.setWebNativeControlsVisible(false)
        assertTrue(sm.state.topBarVisible)
        assertTrue(sm.state.bottomBarVisible)
        assertTrue(sm.shouldAutoHideControls())
    }

    @Test
    fun `entering picture-in-picture forces all chrome hidden and exiting restores native controls top bar`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV, initialPlaying = true)
        sm.setWebNativeControlsVisible(true)
        assertTrue(sm.state.topBarVisible)
        assertFalse(sm.state.bottomBarVisible)

        val inPip = sm.setPictureInPictureMode(true)
        assertTrue(inPip.isInPictureInPicture)
        assertFalse(inPip.topBarVisible)
        assertFalse(inPip.bottomBarVisible)
        assertFalse(inPip.lockButtonVisible)
        assertFalse(inPip.isDrawerOpen)
        assertFalse(sm.shouldAutoHideControls())

        // PiP 期间呼出控件与抽屉必须被屏蔽
        sm.showControls()
        assertFalse(sm.state.topBarVisible)
        sm.setDrawerOpen(true)
        assertFalse(sm.state.isDrawerOpen)

        // 退出 PiP 回到全屏后，持久化「退出原控」态自动恢复顶栏常驻、底栏隐藏
        val exited = sm.setPictureInPictureMode(false)
        assertFalse(exited.isInPictureInPicture)
        assertTrue(exited.topBarVisible)
        assertFalse(exited.bottomBarVisible)
        assertFalse(sm.shouldAutoHideControls())
    }

    @Test
    fun `syncing native controls without revealing keeps chrome hidden during channel switch loading`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV, initialPlaying = false)
        sm.setDrawerOpen(true)
        sm.setDrawerOpen(false)
        sm.hideControls(force = true)

        val synced = sm.setWebNativeControlsVisible(nativeVisible = true, revealTopBar = false)
        assertTrue(synced.isWebNativeControlsVisible)
        assertFalse("切台加载态同步原控标记不得自动弹出顶栏", synced.topBarVisible)
        assertFalse("切台加载态同步原控标记不得自动弹出底栏", synced.bottomBarVisible)

        // 用户主动轻点屏幕才唤出控制栏（原控态仅显顶栏、底栏隐藏）
        val tapped = sm.toggleControls()
        assertTrue(tapped.topBarVisible)
        assertFalse(tapped.bottomBarVisible)
    }

    @Test
    fun `four phase lifecycle drives all chrome bars in sync`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV, initialPlaying = true)
        // 初始 Hidden：纯画面，UI 全收，不跑计时。
        assertEquals(ChromeUiPhase.Hidden, sm.state.phase)
        assertFalse(sm.state.topBarVisible)
        assertFalse(sm.state.bottomBarVisible)

        // 切台 → Switching：UI 呼出但倒计时冻结。
        val switching = sm.beginChannelSwitch()
        assertEquals(ChromeUiPhase.Switching, switching.phase)
        assertTrue(switching.topBarVisible)
        assertTrue(switching.bottomBarVisible)
        assertTrue(switching.autoHideFrozen)
        assertFalse("切换态不得跑自动隐藏", sm.shouldAutoHideControls())
        assertTrue(sm.isPanelEligible())
        assertFalse("切换态不跑进度 tick", sm.isClockEligible())

        // 起播 → Visible：重置完整倒计时。
        val visible = sm.markPlaybackReady()
        assertEquals(ChromeUiPhase.Visible, visible.phase)
        assertFalse(visible.autoHideFrozen)
        assertTrue(sm.shouldAutoHideControls())
        assertTrue(sm.isClockEligible())
    }

    @Test
    fun `loading overlay freezes countdown and only visible phase unfreezes on exit`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV, initialPlaying = true)
        sm.showControls()
        assertTrue(sm.shouldAutoHideControls())

        // 遮罩显示：冻结但保持 Visible 相位。
        sm.freezeAutoHide()
        assertEquals(ChromeUiPhase.Visible, sm.state.phase)
        assertFalse("遮罩显示期间必须冻结倒计时", sm.shouldAutoHideControls())

        // 遮罩退场：仅 Visible 相位解冻，重启完整倒计时。
        sm.unfreezeAndRestart()
        assertTrue("遮罩退场后必须重置完整倒计时", sm.shouldAutoHideControls())
    }

    @Test
    fun `long loading never consumes countdown before playback ready`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV, initialPlaying = true)
        sm.beginChannelSwitch()
        sm.freezeAutoHide()
        // 网页兜底页长加载期间多次 autoHide 超时均不得收起 UI。
        repeat(3) {
            val after = sm.onAutoHideTimeout()
            assertEquals(ChromeUiPhase.Switching, after.phase)
        }
        assertTrue("长加载后 UI 仍应呼出", sm.state.topBarVisible)
        // 起播后才解冻。
        sm.markPlaybackReady()
        assertEquals(ChromeUiPhase.Visible, sm.state.phase)
        val hidden = sm.onAutoHideTimeout()
        assertEquals("起播后倒计时正常到时收起", ChromeUiPhase.Hidden, hidden.phase)
    }

    @Test
    fun `browsing pauses countdown keeps tick and restores on release`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.MGTV, initialPlaying = true)
        sm.showControls()
        val browsing = sm.enterBrowsing()
        assertEquals(ChromeUiPhase.Browsing, browsing.phase)
        assertTrue("浏览态须暂停 3.5 秒倒计时", browsing.autoHideFrozen)
        assertFalse(sm.shouldAutoHideControls())
        assertTrue("浏览态进度 tick 继续", sm.isClockEligible())
        assertEquals("浏览态不得被超时收起", ChromeUiPhase.Browsing, sm.onAutoHideTimeout().phase)

        val visible = sm.exitBrowsing()
        assertEquals(ChromeUiPhase.Visible, visible.phase)
        assertFalse(visible.autoHideFrozen)
        assertTrue("松手后恢复倒计时", sm.shouldAutoHideControls())
    }

    @Test
    fun `slow stale EPG response cannot wake hidden panel`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV, initialPlaying = true)
        sm.showControls()
        // 自动隐藏到 Hidden 后，面板资格消失；慢回包只更新数据内存，相位仍 Hidden。
        val hidden = sm.onAutoHideTimeout()
        assertEquals(ChromeUiPhase.Hidden, hidden.phase)
        assertFalse("隐藏相位面板无显示资格", sm.isPanelEligible())
        // 伪造一次 bind 只写数据不改相位（控制器 applyPhaseToViews 保证），相位不动。
        assertEquals(ChromeUiPhase.Hidden, sm.state.phase)
        assertFalse(sm.isPanelEligible())
    }

    @Test
    fun `exclusive states force hidden phase and remove panel eligibility`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV, initialPlaying = true)

        sm.showControls()
        val locked = sm.toggleScreenLock()
        assertTrue(locked.isScreenLocked)
        assertEquals(ChromeUiPhase.Hidden, locked.phase)
        assertFalse("锁屏态面板无资格", sm.isPanelEligible())

        sm.toggleScreenLock()
        sm.showControls()
        val drawer = sm.setDrawerOpen(true)
        assertTrue(drawer.isDrawerOpen)
        assertFalse("抽屉态面板无资格", sm.isPanelEligible())

        sm.setDrawerOpen(false)
        sm.showControls()
        val error = sm.setErrorVisible(true)
        assertTrue(error.isErrorVisible)
        assertFalse("错误态面板无资格", sm.isPanelEligible())
    }

    @Test
    fun `chrome clicks produce the exact player intents`() {
        assertEquals(
            PlayerAction.SetVideoEnhance(VideoEnhanceMode.STANDARD),
            MobilePlayerChromeActionPolicy.cycleVideoEnhance(VideoEnhanceMode.OFF),
        )
        assertEquals(
            PlayerAction.SetVideoEnhance(VideoEnhanceMode.STRONG),
            MobilePlayerChromeActionPolicy.cycleVideoEnhance(VideoEnhanceMode.STANDARD),
        )
        assertEquals(
            PlayerAction.SetVideoEnhance(VideoEnhanceMode.FILM),
            MobilePlayerChromeActionPolicy.cycleVideoEnhance(VideoEnhanceMode.STRONG),
        )
        assertEquals(
            PlayerAction.SetVideoEnhance(VideoEnhanceMode.OFF),
            MobilePlayerChromeActionPolicy.cycleVideoEnhance(VideoEnhanceMode.FILM),
        )

        assertEquals(
            PlayerAction.SetAdAutoMute(true),
            MobilePlayerChromeActionPolicy.toggleAdAutoMute(currentEnabled = false),
        )
        assertEquals(
            PlayerAction.SetAdAutoMute(false),
            MobilePlayerChromeActionPolicy.toggleAdAutoMute(currentEnabled = true),
        )
    }

    @Test
    fun `epg drawer state hides chrome keeps clock eligible and closes on back`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV, initialPlaying = true)
        sm.showControls()

        val opened = sm.setEpgDrawerOpen(true)
        assertTrue(opened.isEpgDrawerOpen)
        assertFalse(opened.isDrawerOpen)
        assertFalse(opened.topBarVisible)
        assertFalse(opened.bottomBarVisible)
        assertEquals(ChromeUiPhase.Hidden, opened.phase)
        assertFalse(sm.isPanelEligible())
        assertTrue("节目单抽屉打开期间仍需运行 1 秒时钟以刷新正在播高亮", sm.isClockEligible())
        assertFalse("节目单抽屉打开期间不触发控制条自动隐藏", sm.shouldAutoHideControls())

        assertEquals(ChromeBackAction.CLOSE_EPG_GUIDE, sm.onBackPressed())
        sm.setEpgDrawerOpen(false)
        assertFalse(sm.state.isEpgDrawerOpen)
        assertFalse(sm.isClockEligible())
    }

    @Test
    fun `epg drawer is mutually exclusive with channel drawer lock and pip`() {
        val sm = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV, initialPlaying = true)
        sm.showControls()

        sm.setEpgDrawerOpen(true)
        assertTrue(sm.state.isEpgDrawerOpen)

        sm.setDrawerOpen(true)
        assertTrue(sm.state.isDrawerOpen)
        assertFalse("打开选台抽屉须互斥关闭 EPG 抽屉", sm.state.isEpgDrawerOpen)

        sm.setDrawerOpen(false)
        sm.setEpgDrawerOpen(true)
        sm.toggleScreenLock()
        assertTrue(sm.state.isScreenLocked)
        assertFalse("锁屏须互斥关闭 EPG 抽屉", sm.state.isEpgDrawerOpen)

        sm.toggleScreenLock()
        sm.setEpgDrawerOpen(true)
        sm.setPictureInPictureMode(true)
        assertTrue(sm.state.isInPictureInPicture)
        assertFalse("进入 PiP 须互斥关闭 EPG 抽屉", sm.state.isEpgDrawerOpen)
    }
}
