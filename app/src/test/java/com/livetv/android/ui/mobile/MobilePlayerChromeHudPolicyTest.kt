package com.livetv.android.ui.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手机横屏播放器 HUD 纯 JVM 守卫：暗幕矮屏防崩 + 「更多」面板状态机与激活点。
 */
class MobilePlayerChromeHudPolicyTest {

    private fun visibleMgtv(): MobilePlayerChromeStateMachine =
        MobilePlayerChromeStateMachine(PlayerChromeCapabilities.MGTV).apply { showControls() }

    @Test
    fun `scrim height keeps safe bounds on 360dp short landscape`() {
        val top = MobilePlayerChromeHudPolicy.resolveScrimHeightPx(360, 112, 96, 0.18f)
        val bottom = MobilePlayerChromeHudPolicy.resolveScrimHeightPx(360, 152, 140, 0.38f)
        assertEquals(65, top)
        assertEquals(137, bottom)
        assertTrue(top + bottom < 360)
    }

    @Test
    fun `scrim height uses reference on 720dp viewport`() {
        assertEquals(112, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(720, 112, 96, 0.18f))
        assertEquals(152, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(720, 152, 140, 0.38f))
    }

    @Test
    fun `scrim height clamps to ratio cap on 412dp viewport without throwing`() {
        assertEquals(74, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(412, 112, 96, 0.18f))
        assertEquals(152, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(412, 152, 140, 0.38f))
    }

    @Test
    fun `scrim height returns zero for invalid viewport`() {
        assertEquals(0, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(0, 112, 96, 0.18f))
        assertEquals(0, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(-720, 152, 140, 0.38f))
        assertEquals(0, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(720, 0, 96, 0.18f))
        assertEquals(0, MobilePlayerChromeHudPolicy.resolveScrimHeightPx(720, 112, 0, 0.18f))
    }

    @Test
    fun `more panel pauses auto hide and restores it on close`() {
        val policy = visibleMgtv()
        policy.setMorePanelOpen(true)
        assertTrue(policy.state.isMorePanelOpen)
        assertFalse(policy.shouldAutoHideControls())
        assertEquals(ChromeBackAction.CLOSE_MORE_PANEL, policy.onBackPressed())
        policy.setMorePanelOpen(false)
        assertFalse(policy.state.isMorePanelOpen)
        assertTrue(policy.shouldAutoHideControls())
    }

    @Test
    fun `video info alone does not pause auto hide and stays visible after chrome hides`() {
        val policy = visibleMgtv()
        policy.setVideoInfoVisible(true)

        assertTrue("信息卡不是模态浮层，不得阻断 HUD 自动隐藏", policy.shouldAutoHideControls())
        val hidden = policy.onAutoHideTimeout()
        assertEquals(ChromeUiPhase.Hidden, hidden.phase)
        assertTrue("HUD 自动隐藏后信息卡仍保持可见", hidden.isVideoInfoVisible)
    }

    @Test
    fun `drawer and epg drawer pause auto hide and restore it when closed`() {
        val drawer = visibleMgtv()
        drawer.setDrawerOpen(true)
        assertFalse(drawer.shouldAutoHideControls())
        drawer.setDrawerOpen(false)
        drawer.showControls()
        assertTrue(drawer.shouldAutoHideControls())

        val epg = visibleMgtv()
        epg.setEpgDrawerOpen(true)
        assertFalse(epg.shouldAutoHideControls())
        epg.setEpgDrawerOpen(false)
        epg.showControls()
        assertTrue(epg.shouldAutoHideControls())
    }

    @Test
    fun `opening more panel keeps video info and info item closes both`() {
        val policy = visibleMgtv()
        policy.setVideoInfoVisible(true)
        policy.setMorePanelOpen(true)

        assertTrue(policy.state.isMorePanelOpen)
        assertTrue("打开更多面板不得关闭信息卡", policy.state.isVideoInfoVisible)
        assertTrue(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(
                    capabilities = PlayerChromeCapabilities.MGTV,
                    videoInfoVisible = policy.state.isVideoInfoVisible,
                ),
            ),
        )

        val next = policy.toggleVideoInfoFromMorePanel()
        assertFalse("点击面板内信息项应收起更多面板", next.isMorePanelOpen)
        assertFalse("点击面板内信息项应关闭信息卡", next.isVideoInfoVisible)
    }

    @Test
    fun `lock drawer epg drawer error and pip mutually close more panel`() {
        visibleMgtv().run {
            setMorePanelOpen(true)
            toggleScreenLock()
            assertFalse(state.isMorePanelOpen)
            assertTrue(state.isScreenLocked)
        }
        visibleMgtv().run {
            setMorePanelOpen(true)
            setDrawerOpen(true)
            assertFalse(state.isMorePanelOpen)
        }
        visibleMgtv().run {
            setMorePanelOpen(true)
            setEpgDrawerOpen(true)
            assertFalse(state.isMorePanelOpen)
        }
        visibleMgtv().run {
            setMorePanelOpen(true)
            setErrorVisible(true)
            assertFalse(state.isMorePanelOpen)
        }
        visibleMgtv().run {
            setMorePanelOpen(true)
            setPictureInPictureMode(true)
            assertFalse(state.isMorePanelOpen)
        }
    }

    @Test
    fun `cctv engine without more entries cannot open panel`() {
        val policy = MobilePlayerChromeStateMachine(PlayerChromeCapabilities.CCTV).apply { showControls() }
        policy.setMorePanelOpen(true)
        assertFalse(policy.state.isMorePanelOpen)
    }

    @Test
    fun `more indicator lights for any active entry and respects capability mask`() {
        val mgtv = PlayerChromeCapabilities.MGTV
        assertFalse(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(mgtv),
            ),
        )
        assertTrue(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(mgtv, adAutoMuteEnabled = true),
            ),
        )
        assertTrue(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(mgtv, videoEnhanceEnabled = true),
            ),
        )
        assertTrue(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(mgtv, videoInfoVisible = true),
            ),
        )
        assertTrue(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(mgtv, aspectRatioNonDefault = true),
            ),
        )
        assertFalse(
            MobilePlayerChromeActionPolicy.shouldShowMoreIndicator(
                MobilePlayerMoreIndicatorState(
                    capabilities = PlayerChromeCapabilities.CCTV,
                    adAutoMuteEnabled = true,
                    videoEnhanceEnabled = true,
                    videoInfoVisible = true,
                    aspectRatioNonDefault = true,
                ),
            ),
        )
    }

    @Test
    fun `more panel bottom margin follows measured EPG anchor`() {
        assertEquals(
            162,
            MobilePlayerChromeHudPolicy.resolveMorePanelBottomMarginPx(
                viewportHeightPx = 720,
                bottomStackTopPx = 568,
                epgVisible = true,
                bottomScrimHeightPx = 152,
                bottomBarHeightPx = 64,
                gapPx = 10,
            ),
        )
        assertEquals(
            74,
            MobilePlayerChromeHudPolicy.resolveMorePanelBottomMarginPx(
                viewportHeightPx = 720,
                bottomStackTopPx = 656,
                epgVisible = false,
                bottomScrimHeightPx = 152,
                bottomBarHeightPx = 64,
                gapPx = 10,
            ),
        )
    }

    @Test
    fun `more panel bottom margin falls back by EPG visibility`() {
        assertEquals(
            164,
            MobilePlayerChromeHudPolicy.resolveMorePanelBottomMarginPx(
                viewportHeightPx = 720,
                bottomStackTopPx = 0,
                epgVisible = true,
                bottomScrimHeightPx = 152,
                bottomBarHeightPx = 64,
                gapPx = 12,
            ),
        )
        assertEquals(
            76,
            MobilePlayerChromeHudPolicy.resolveMorePanelBottomMarginPx(
                viewportHeightPx = 720,
                bottomStackTopPx = -1,
                epgVisible = false,
                bottomScrimHeightPx = 152,
                bottomBarHeightPx = 64,
                gapPx = 12,
            ),
        )
        assertEquals(
            0,
            MobilePlayerChromeHudPolicy.resolveMorePanelBottomMarginPx(
                viewportHeightPx = 0,
                bottomStackTopPx = 0,
                epgVisible = true,
                bottomScrimHeightPx = 152,
                bottomBarHeightPx = 64,
                gapPx = 12,
            ),
        )
    }

    @Test
    fun `more panel end margin aligns its right edge with the more button`() {
        assertEquals(
            90,
            MobilePlayerChromeHudPolicy.resolveMorePanelEndMarginPx(
                viewportWidthPx = 960,
                anchorRightPx = 870,
                panelWidthPx = 284,
                safeLeftPx = 24,
                safeRightPx = 24,
            ),
        )
    }

    @Test
    fun `more panel end margin stays inside horizontal safe bounds`() {
        // 右侧越界时夹在右安全区
        assertEquals(
            48,
            MobilePlayerChromeHudPolicy.resolveMorePanelEndMarginPx(
                viewportWidthPx = 960,
                anchorRightPx = 940,
                panelWidthPx = 284,
                safeLeftPx = 0,
                safeRightPx = 48,
            ),
        )
        // 左侧越界时夹在左安全区
        assertEquals(
            628,
            MobilePlayerChromeHudPolicy.resolveMorePanelEndMarginPx(
                viewportWidthPx = 960,
                anchorRightPx = 100,
                panelWidthPx = 284,
                safeLeftPx = 48,
                safeRightPx = 0,
            ),
        )
        // 面板宽度已接近视口时优先不越过安全区
        assertEquals(
            40,
            MobilePlayerChromeHudPolicy.resolveMorePanelEndMarginPx(
                viewportWidthPx = 320,
                anchorRightPx = 280,
                panelWidthPx = 280,
                safeLeftPx = 40,
                safeRightPx = 40,
            ),
        )
        assertEquals(
            0,
            MobilePlayerChromeHudPolicy.resolveMorePanelEndMarginPx(
                viewportWidthPx = 0,
                anchorRightPx = 100,
                panelWidthPx = 100,
                safeLeftPx = 0,
                safeRightPx = 0,
            ),
        )
    }

    @Test
    fun `only info item closes more panel while other actions keep it open`() {
        val controller = java.io.File(
            "src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt",
        ).readText()
        val infoStart = controller.indexOf("binding.chromeInfo.setOnClickListener")
        val adStart = controller.indexOf("binding.chromeAdMute.setOnClickListener")
        val enhanceStart = controller.indexOf("binding.chromeEnhance.setOnClickListener")
        val aspectStart = controller.indexOf("binding.chromeAspect.setOnClickListener")
        val pipStart = controller.indexOf("binding.chromePip.setOnClickListener")
        assertTrue(adStart >= 0 && infoStart > adStart && enhanceStart > infoStart)
        assertTrue(aspectStart > enhanceStart && pipStart > aspectStart)
        val adBlock = controller.substring(adStart, infoStart)
        val infoBlock = controller.substring(infoStart, enhanceStart)
        val enhanceBlock = controller.substring(enhanceStart, aspectStart)
        val aspectBlock = controller.substring(aspectStart, pipStart)

        assertTrue(infoBlock.contains("if (wasMorePanelOpen) closeMorePanel(restoreFocus = true)"))
        assertFalse("广告静音操作不得收起更多面板", adBlock.contains("closeMorePanel"))
        assertFalse("超分切换操作不得收起更多面板", enhanceBlock.contains("closeMorePanel"))
        assertFalse("比例切换操作不得收起更多面板", aspectBlock.contains("closeMorePanel"))
    }

    @Test
    fun `back closes channel drawer and epg drawer with focus and timer restore`() {
        val controller = java.io.File(
            "src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt",
        ).readText()
        assertTrue(
            controller.contains(
                "ChromeBackAction.CLOSE_DRAWER -> closeDrawer(restoreControls = true, restoreFocus = true)",
            ),
        )
        assertTrue(controller.contains("binding.chromeChannels.requestFocus()"))
        assertTrue(controller.contains("binding.chromeEpgNextBtn.requestFocus()"))
        assertTrue(controller.contains("scrollToPositionWithOffset(targetIndex, 0)"))
        assertFalse(controller.contains("binding.chromeDrawerList.height / 3"))
        assertTrue(controller.contains("addOnScrollListener"))
    }

    @Test
    fun `channel drawer uses unified pill tabs translucent glass panel and compact dual-tone rows`() {
        val filterChip = java.io.File("src/main/res/layout/item_player_drawer_filter_chip.xml").readText()
        assertTrue(filterChip.contains("@drawable/bg_cb_category_chip"))
        assertTrue(filterChip.contains("@color/color_cb_category_text"))
        assertTrue(filterChip.contains("@dimen/cb_drawer_filter_chip_height"))

        val chrome = java.io.File("src/main/res/layout/view_mobile_player_chrome.xml").readText()
        assertTrue(chrome.contains("@drawable/bg_cb_drawer_glass_panel"))
        assertTrue(chrome.contains("@color/cb_drawer_glass_edge"))

        val row = java.io.File("src/main/res/layout/item_mobile_player_drawer_channel.xml").readText()
        assertTrue(row.contains("@dimen/cb_drawer_channel_row_height"))
        assertTrue(row.contains("drawer_channel_subtitle"))
        assertTrue(row.contains("android:duplicateParentState=\"true\""))

        val hexRegex = Regex("#[0-9a-fA-F]{3,8}")
        val spRegex = Regex("android:textSize=\"[0-9.]+sp\"")
        listOf(
            "src/main/res/layout/item_player_drawer_filter_chip.xml",
            "src/main/res/layout/item_mobile_player_drawer_channel.xml",
            "src/main/res/layout/item_mobile_player_drawer_header.xml",
            "src/main/res/layout/view_mobile_player_chrome.xml",
        ).forEach { path ->
            val content = java.io.File(path).readText()
            assertFalse("$path 不应存在硬编码 hex", hexRegex.containsMatchIn(content))
            assertFalse("$path 不应存在硬编码 sp", spRegex.containsMatchIn(content))
        }
    }
}
