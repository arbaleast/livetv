package com.livetv.android.ui.mobile

import com.livetv.android.data.cctv.CctvEpgRepository
import com.livetv.android.domain.epg.CctvEpgProgram
import com.livetv.android.domain.epg.CctvEpgResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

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
    fun `resolveFloatingDrawerWidthPx fits landscape clamp portrait cap and asymmetric cutout`() {
        // 20:9 横屏（852px @ 1x）：32% = 273px，落在 [264, 328]
        assertEquals(
            273,
            MobilePlayerChromeHudPolicy.resolveFloatingDrawerWidthPx(
                viewportWidthPx = 852,
                safeLeftPx = 36,
                safeRightPx = 0,
                floatMarginPx = 14,
                minLandscapePx = 264,
                maxLandscapePx = 328,
                maxPortraitPx = 288,
                isLandscape = true,
            ),
        )
        // 超宽屏（1400px）：上限钳制在 328
        assertEquals(
            328,
            MobilePlayerChromeHudPolicy.resolveFloatingDrawerWidthPx(
                viewportWidthPx = 1400,
                safeLeftPx = 0,
                safeRightPx = 0,
                floatMarginPx = 14,
                minLandscapePx = 264,
                maxLandscapePx = 328,
                maxPortraitPx = 288,
                isLandscape = true,
            ),
        )
        // 窄竖屏（360px）：78% = 281px，<= maxPortraitPx(288) 且不越 availablePx(332)
        assertEquals(
            281,
            MobilePlayerChromeHudPolicy.resolveFloatingDrawerWidthPx(
                viewportWidthPx = 360,
                safeLeftPx = 0,
                safeRightPx = 0,
                floatMarginPx = 14,
                minLandscapePx = 264,
                maxLandscapePx = 328,
                maxPortraitPx = 288,
                isLandscape = false,
            ),
        )
        // 非对称大挖孔挤压可用宽：不能溢出安全区
        assertEquals(
            212,
            MobilePlayerChromeHudPolicy.resolveFloatingDrawerWidthPx(
                viewportWidthPx = 360,
                safeLeftPx = 80,
                safeRightPx = 40,
                floatMarginPx = 14,
                minLandscapePx = 264,
                maxLandscapePx = 328,
                maxPortraitPx = 288,
                isLandscape = true,
            ),
        )
        // 非法视口安全返回 0
        assertEquals(
            0,
            MobilePlayerChromeHudPolicy.resolveFloatingDrawerWidthPx(
                viewportWidthPx = 0,
                safeLeftPx = 0,
                safeRightPx = 0,
                floatMarginPx = 14,
                minLandscapePx = 264,
                maxLandscapePx = 328,
                maxPortraitPx = 288,
                isLandscape = true,
            ),
        )
    }

    @Test
    fun `resolveFloatingDrawerInsets combines stable bars cutout and separate gesture bottom idempotently`() {
        val first = MobilePlayerChromeHudPolicy.resolveFloatingDrawerInsets(
            systemBarsTop = 24,
            systemBarsRight = 0,
            systemBarsBottom = 16,
            cutoutTop = 0,
            cutoutRight = 32,
            cutoutBottom = 0,
            gestureBottom = 28,
            floatMarginPx = 14,
        )
        val second = MobilePlayerChromeHudPolicy.resolveFloatingDrawerInsets(
            systemBarsTop = 24,
            systemBarsRight = 0,
            systemBarsBottom = 16,
            cutoutTop = 0,
            cutoutRight = 32,
            cutoutBottom = 0,
            gestureBottom = 28,
            floatMarginPx = 14,
        )
        assertEquals(MobilePlayerChromeHudPolicy.FloatingDrawerMargins(topMargin = 38, endMargin = 46, bottomMargin = 42), first)
        assertEquals(first, second)
    }

    @Test
    fun `same channel click closes drawer only when not in error state`() {
        assertTrue(
            MobilePlayerChromeHudPolicy.shouldCloseDrawerWithoutSwitching(
                clickedChannelId = "cctv:cctv1",
                currentChannelId = "cctv:cctv1",
                isErrorVisible = false,
            ),
        )
        assertFalse(
            MobilePlayerChromeHudPolicy.shouldCloseDrawerWithoutSwitching(
                clickedChannelId = "cctv:cctv1",
                currentChannelId = "cctv:cctv1",
                isErrorVisible = true,
            ),
        )
        assertFalse(
            MobilePlayerChromeHudPolicy.shouldCloseDrawerWithoutSwitching(
                clickedChannelId = "cctv:cctv2",
                currentChannelId = "cctv:cctv1",
                isErrorVisible = false,
            ),
        )
        assertFalse(
            MobilePlayerChromeHudPolicy.shouldCloseDrawerWithoutSwitching(
                clickedChannelId = "cctv:cctv1",
                currentChannelId = null,
                isErrorVisible = false,
            ),
        )
    }

    @Test
    fun `resolveDrawerCurrentProgram reads memory snapshot only and returns null on skip or non playing`() {
        var invoked = 0
        assertNull(
            MobilePlayerChromeHudPolicy.resolveDrawerCurrentProgram("") {
                invoked++
                CctvEpgResolution.Empty
            },
        )
        assertNull(
            MobilePlayerChromeHudPolicy.resolveDrawerCurrentProgram(CctvEpgRepository.SKIP_EPG_ID) {
                invoked++
                CctvEpgResolution.Empty
            },
        )
        assertEquals(0, invoked)

        val program = CctvEpgProgram(
            title = "  新闻联播  ",
            startInstant = Instant.ofEpochSecond(1_000),
            endInstant = Instant.ofEpochSecond(2_000),
        )
        assertEquals(
            "新闻联播",
            MobilePlayerChromeHudPolicy.resolveDrawerCurrentProgram("cctv1") {
                invoked++
                CctvEpgResolution.Playing(program = program, next = null)
            },
        )
        assertEquals(1, invoked)

        assertNull(
            MobilePlayerChromeHudPolicy.resolveDrawerCurrentProgram("cctv1") {
                CctvEpgResolution.Playing(program = program.copy(title = "   "), next = null)
            },
        )
        assertNull(
            MobilePlayerChromeHudPolicy.resolveDrawerCurrentProgram("cctv1") {
                CctvEpgResolution.Gap
            },
        )
        assertNull(
            MobilePlayerChromeHudPolicy.resolveDrawerCurrentProgram("cctv1") {
                CctvEpgResolution.Empty
            },
        )
    }

    @Test
    fun `floating channel drawer complies with AC-1 through AC-9 static contracts`() {
        val chrome = java.io.File("src/main/res/layout/view_mobile_player_chrome.xml").readText()
        val row = java.io.File("src/main/res/layout/item_mobile_player_drawer_channel.xml").readText()
        val header = java.io.File("src/main/res/layout/item_mobile_player_drawer_header.xml").readText()
        val controller = java.io.File("src/main/java/com/livetv/android/ui/mobile/MobilePlayerChromeController.kt").readText()
        val surface = java.io.File("src/main/java/com/livetv/android/ui/mobile/FloatingDrawerSurfaceDrawable.kt").readText()
        val adapter = java.io.File("src/main/java/com/livetv/android/ui/shared/ChannelDrawerAdapter.kt").readText()
        val itemSelector = java.io.File("src/main/res/drawable/bg_cb_drawer_item.xml").readText()

        // AC-1: 触碰布局 0 硬编码 hex / 0 硬编码 sp
        val hexRegex = Regex("#[0-9a-fA-F]{3,8}")
        val spRegex = Regex("android:textSize=\"[0-9.]+sp\"")
        listOf(
            "src/main/res/layout/view_mobile_player_chrome.xml",
            "src/main/res/layout/item_mobile_player_drawer_channel.xml",
            "src/main/res/layout/item_mobile_player_drawer_header.xml",
        ).forEach { path ->
            val content = java.io.File(path).readText()
            assertFalse("$path 不应存在硬编码 hex", hexRegex.containsMatchIn(content))
            assertFalse("$path 不应存在硬编码 sp", spRegex.containsMatchIn(content))
        }

        // AC-2: 抽屉相关 Drawable / Color 选择器无旧蓝控件语义残留
        val legacyBlueTokens = listOf(
            "@color/stage_accent\"",
            "@color/palette_accent",
            "@color/palette_brand_blue",
            "@color/brand_primary",
            "holo_blue",
            "progressTint",
        )
        listOf(
            "src/main/res/layout/item_mobile_player_drawer_channel.xml",
            "src/main/res/layout/item_mobile_player_drawer_header.xml",
            "src/main/res/drawable/bg_cb_drawer_segment_track.xml",
            "src/main/res/drawable/bg_cb_drawer_segment_item.xml",
            "src/main/res/drawable/bg_cb_drawer_item.xml",
            "src/main/res/drawable/bg_cb_drawer_item_normal.xml",
            "src/main/res/drawable/bg_cb_drawer_item_playing.xml",
            "src/main/res/drawable/bg_cb_drawer_item_focused.xml",
            "src/main/res/drawable/bg_cb_drawer_item_playing_focused.xml",
            "src/main/res/drawable/bg_cb_drawer_playing_dot.xml",
            "src/main/res/color/color_cb_drawer_segment_text.xml",
            "src/main/res/color/color_cb_drawer_item_text.xml",
            "src/main/res/color/color_cb_drawer_subtitle_text.xml",
            "src/main/res/color/color_cb_drawer_epg_text.xml",
        ).forEach { path ->
            val content = java.io.File(path).readText()
            legacyBlueTokens.forEach { token ->
                assertFalse("$path 含旧蓝残留 $token", content.contains(token))
            }
        }

        // AC-3: FloatingDrawerSurfaceDrawable 使用 drawRoundRect 无 drawRect + TRANSLUCENT + clipToOutline + 48dp 触控底线
        assertTrue(surface.contains("canvas.drawRoundRect("))
        assertFalse(surface.contains("canvas.drawRect("))
        assertTrue(surface.contains("PixelFormat.TRANSLUCENT"))
        assertTrue(controller.contains("FloatingDrawerSurfaceDrawable("))
        assertTrue(controller.contains("binding.chromeDrawerPanel.clipToOutline = true"))
        assertTrue(chrome.contains("android:id=\"@+id/chrome_drawer_segments\""))
        assertTrue(chrome.contains("android:layout_height=\"@dimen/cb_drawer_item_height\""))
        assertTrue(row.contains("android:minHeight=\"@dimen/cb_drawer_item_height\""))
        assertTrue(row.contains("@dimen/cb_drawer_row_gap"))

        // AC-5: 左侧 3dp 色标复用 paletteFor 且 ViewHolder 复用 GradientDrawable，无硬编码色表
        assertTrue(row.contains("drawer_channel_accent_bar"))
        assertTrue(row.contains("@dimen/cb_drawer_accent_bar_width"))
        assertTrue(adapter.contains("paletteFor(item.channel.id, item.channel.name, item.categoryName)"))
        assertTrue(adapter.contains("accentBarDrawable.setColor(palette.startColorArgb)"))
        assertFalse(hexRegex.containsMatchIn(adapter))

        // AC-6: EPG 仅同步 resolveNow，禁 refreshAsync
        assertTrue(row.contains("drawer_channel_epg"))
        assertTrue(controller.contains("repo.resolveNow(id)"))
        assertFalse(controller.contains("refreshAsync"))

        // AC-7: 移除「播放中」文案，状态顺序正确，右侧红点不挂 duplicateParentState
        assertFalse(row.contains("@string/player_drawer_playing"))
        val playingDotBlock = row.substringAfter("android:id=\"@+id/drawer_channel_playing\"")
        assertFalse(playingDotBlock.contains("duplicateParentState"))
        val idxPlayingFocused = itemSelector.indexOf("bg_cb_drawer_item_playing_focused")
        val idxFocused = itemSelector.indexOf("bg_cb_drawer_item_focused")
        val idxPlaying = itemSelector.indexOf("bg_cb_drawer_item_playing\"")
        assertTrue(idxPlayingFocused in 0 until idxFocused && idxFocused < idxPlaying)

        // AC-8: 沉浸式稳定 systemBars + cutout + 独立 systemGestures；EPG 抽屉保持独立 padding 与不透明底板
        assertTrue(controller.contains("getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())"))
        assertTrue(controller.contains("WindowInsetsCompat.Type.systemGestures()"))
        assertTrue(controller.contains("epgDrawerBaseLeft"))
        assertTrue(chrome.contains("android:id=\"@+id/chrome_epg_drawer_panel\""))
        assertTrue(chrome.substringAfter("chrome_epg_drawer_panel").contains("@drawable/bg_cb_drawer_panel"))

        // AC-9: 固定双 Tab（央视 / 芒果）+ 同台守卫 + ChannelDrawerAdapter 参数顺序与 TV 分支零破坏
        assertTrue(controller.contains("ChannelDrawerModel.buildFixedTwoSegments"))
        assertTrue(controller.contains("ChannelDrawerModel.resolveDefaultTwoTabCategoryId"))
        assertTrue(controller.contains("ChannelDrawerModel.buildTwoTabRowsCache"))
        assertTrue(controller.contains("shouldCloseDrawerWithoutSwitching"))
        val idxProvider = adapter.indexOf("currentProgramProvider")
        val idxOnClick = adapter.indexOf("onChannelClick: (Channel) -> Unit")
        assertTrue("currentProgramProvider 必须位于 onChannelClick 之前", idxProvider in 0 until idxOnClick)
        assertTrue(adapter.contains("ItemPlayerDrawerChannelBinding.inflate"))
        assertTrue(header.contains("@dimen/stage_text_caption"))
    }
}
