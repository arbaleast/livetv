package com.livetv.android.ui.shared

import com.livetv.android.util.PlayerOrientationPolicy
import com.livetv.android.webplayer.CctvWebChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlayerTransitionAndPipPolicy] 纯 JVM 单元测试：
 * 覆盖跨引擎切台方向透传、PiP 进入门禁、安全宽高比钳制及 MGTV -> CCTV 4K/8K 前置校验。
 */
class PlayerTransitionAndPipPolicyTest {

    @Test
    fun `orientation passthrough preserves explicit landscape or portrait lock on mobile`() {
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_LANDSCAPE,
            PlayerTransitionAndPipPolicy.resolveInitialOrientation(
                isTvDevice = false,
                preferredOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_LANDSCAPE,
            ),
        )
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_PORTRAIT,
            PlayerTransitionAndPipPolicy.resolveInitialOrientation(
                isTvDevice = false,
                preferredOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_PORTRAIT,
            ),
        )
    }

    @Test
    fun `orientation passthrough falls back to sensor landscape on unspecified or invalid value and locks landscape on TV`() {
        assertEquals(
            PlayerOrientationPolicy.ORIENTATION_SENSOR_LANDSCAPE,
            PlayerTransitionAndPipPolicy.resolveInitialOrientation(
                isTvDevice = false,
                preferredOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_UNSPECIFIED,
            ),
        )
        assertEquals(
            PlayerOrientationPolicy.ORIENTATION_SENSOR_LANDSCAPE,
            PlayerTransitionAndPipPolicy.resolveInitialOrientation(
                isTvDevice = false,
                preferredOrientation = 999,
            ),
        )
        // TV 端永远锁死横屏，不受手机端透传参数影响
        assertEquals(
            PlayerOrientationPolicy.ORIENTATION_LANDSCAPE,
            PlayerTransitionAndPipPolicy.resolveInitialOrientation(
                isTvDevice = true,
                preferredOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_PORTRAIT,
            ),
        )
    }

    @Test
    fun `cross switch orientation extraction preserves manual lock or defaults to sensor landscape`() {
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_LANDSCAPE,
            PlayerTransitionAndPipPolicy.orientationForCrossSwitch(
                currentRequestedOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_LANDSCAPE,
            ),
        )
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_PORTRAIT,
            PlayerTransitionAndPipPolicy.orientationForCrossSwitch(
                currentRequestedOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_PORTRAIT,
            ),
        )
        assertEquals(
            PlayerOrientationPolicy.ORIENTATION_SENSOR_LANDSCAPE,
            PlayerTransitionAndPipPolicy.orientationForCrossSwitch(
                currentRequestedOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_UNSPECIFIED,
            ),
        )
    }

    @Test
    fun `pip entry gate allows only mobile ready non-error non-switching state`() {
        assertTrue(
            PlayerTransitionAndPipPolicy.canEnterPip(
                isTvDevice = false,
                supportsPipFeature = true,
                isSwitchingEngine = false,
                isErrorState = false,
                isPlaybackReady = true,
                isFinishingOrDestroyed = false,
            ),
        )
        // TV 端严禁启用 PiP
        assertFalse(
            PlayerTransitionAndPipPolicy.canEnterPip(
                isTvDevice = true,
                supportsPipFeature = true,
                isSwitchingEngine = false,
                isErrorState = false,
                isPlaybackReady = true,
                isFinishingOrDestroyed = false,
            ),
        )
        // 跨引擎切台期间严禁触发 PiP（防 onUserLeaveHint 误进小窗）
        assertFalse(
            PlayerTransitionAndPipPolicy.canEnterPip(
                isTvDevice = false,
                supportsPipFeature = true,
                isSwitchingEngine = true,
                isErrorState = false,
                isPlaybackReady = true,
                isFinishingOrDestroyed = false,
            ),
        )
        // 错误态、未起播态、无系统 PiP 能力或正在销毁均禁止进 PiP
        assertFalse(
            PlayerTransitionAndPipPolicy.canEnterPip(
                isTvDevice = false,
                supportsPipFeature = true,
                isSwitchingEngine = false,
                isErrorState = true,
                isPlaybackReady = true,
                isFinishingOrDestroyed = false,
            ),
        )
        assertFalse(
            PlayerTransitionAndPipPolicy.canEnterPip(
                isTvDevice = false,
                supportsPipFeature = true,
                isSwitchingEngine = false,
                isErrorState = false,
                isPlaybackReady = false,
                isFinishingOrDestroyed = false,
            ),
        )
        assertFalse(
            PlayerTransitionAndPipPolicy.canEnterPip(
                isTvDevice = false,
                supportsPipFeature = false,
                isSwitchingEngine = false,
                isErrorState = false,
                isPlaybackReady = true,
                isFinishingOrDestroyed = false,
            ),
        )
        assertFalse(
            PlayerTransitionAndPipPolicy.canEnterPip(
                isTvDevice = false,
                supportsPipFeature = true,
                isSwitchingEngine = false,
                isErrorState = false,
                isPlaybackReady = true,
                isFinishingOrDestroyed = true,
            ),
        )
    }

    @Test
    fun `pip aspect ratio defaults to 16_9 and clamps extreme dimensions into Android valid range`() {
        assertEquals(
            PipAspectRatio(16, 9),
            PlayerTransitionAndPipPolicy.resolvePipAspectRatio(0, 0),
        )
        assertEquals(
            PipAspectRatio(16, 9),
            PlayerTransitionAndPipPolicy.resolvePipAspectRatio(-100, 720),
        )
        assertEquals(
            PipAspectRatio(1920, 1080),
            PlayerTransitionAndPipPolicy.resolvePipAspectRatio(1920, 1080),
        )
        assertEquals(
            PipAspectRatio(4, 3),
            PlayerTransitionAndPipPolicy.resolvePipAspectRatio(4, 3),
        )

        // 过宽（超过 2.39:1）必须钳制到合法上限内
        val ultraWide = PlayerTransitionAndPipPolicy.resolvePipAspectRatio(4000, 1000)
        val wideValue = ultraWide.numerator.toDouble() / ultraWide.denominator.toDouble()
        assertTrue("过宽比例必须 <= 2.39，实际 $wideValue", wideValue <= 2.39 && wideValue >= 2.30)

        // 过窄竖屏（低于 1:2.39）必须钳制到合法下限内
        val ultraTall = PlayerTransitionAndPipPolicy.resolvePipAspectRatio(1000, 4000)
        val tallValue = ultraTall.numerator.toDouble() / ultraTall.denominator.toDouble()
        assertTrue("过窄比例必须 >= 1/2.39，实际 $tallValue", tallValue >= 1.0 / 2.39 && tallValue <= 0.45)
    }

    @Test
    fun `mgtv drawer cctv precheck allows 4k vod pool and rejects 8k before stopping exoplayer`() {
        assertEquals(
            CrossEngineCctvPrecheck.SWITCH_TO_CCTV_WEB,
            PlayerTransitionAndPipPolicy.evaluateMgtvToCctvSwitch(
                channelId = "cctv:cctv1",
                isSupportedCctv = CctvWebChannel.isSupported("cctv:cctv1"),
            ),
        )
        assertEquals(
            CrossEngineCctvPrecheck.SWITCH_TO_CCTV_WEB,
            PlayerTransitionAndPipPolicy.evaluateMgtvToCctvSwitch(
                channelId = "cctv:cctv13",
                isSupportedCctv = CctvWebChannel.isSupported("cctv:cctv13"),
            ),
        )
        assertEquals(
            CrossEngineCctvPrecheck.SWITCH_TO_CCTV_WEB,
            PlayerTransitionAndPipPolicy.evaluateMgtvToCctvSwitch(
                channelId = "cctv:cctv4k",
                isSupportedCctv = CctvWebChannel.isSupported("cctv:cctv4k"),
            ),
        )
        assertEquals(
            CrossEngineCctvPrecheck.UNSUPPORTED_CCTV,
            PlayerTransitionAndPipPolicy.evaluateMgtvToCctvSwitch(
                channelId = "cctv:cctv8k",
                isSupportedCctv = CctvWebChannel.isSupported("cctv:cctv8k"),
            ),
        )
        assertEquals(
            CrossEngineCctvPrecheck.NOT_CCTV,
            PlayerTransitionAndPipPolicy.evaluateMgtvToCctvSwitch(
                channelId = "mgtv:280",
                isSupportedCctv = CctvWebChannel.isSupported("mgtv:280"),
            ),
        )
    }

    @Test
    fun `display rotation maps to exact entry orientation to avoid a 180 degree flip`() {
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_PORTRAIT,
            PlayerTransitionAndPipPolicy.orientationForEntry(
                PlayerTransitionAndPipPolicy.DISPLAY_ROTATION_0,
            ),
        )
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_LANDSCAPE,
            PlayerTransitionAndPipPolicy.orientationForEntry(
                PlayerTransitionAndPipPolicy.DISPLAY_ROTATION_90,
            ),
        )
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_REVERSE_PORTRAIT,
            PlayerTransitionAndPipPolicy.orientationForEntry(
                PlayerTransitionAndPipPolicy.DISPLAY_ROTATION_180,
            ),
        )
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_REVERSE_LANDSCAPE,
            PlayerTransitionAndPipPolicy.orientationForEntry(
                PlayerTransitionAndPipPolicy.DISPLAY_ROTATION_270,
            ),
        )
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_UNSPECIFIED,
            PlayerTransitionAndPipPolicy.orientationForEntry(-1),
        )
    }

    @Test
    fun `orientation restore is deferred only on mobile with a differing exact entry orientation`() {
        // TV 恒定横屏，绝不投递恢复任务，避免重复赋值与重入
        assertFalse(
            PlayerTransitionAndPipPolicy.shouldDeferOrientationRestore(
                isTvDevice = true,
                entryOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_PORTRAIT,
                restoreOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_LANDSCAPE,
            ),
        )
        // 无精确进场方向，无需恢复
        assertFalse(
            PlayerTransitionAndPipPolicy.shouldDeferOrientationRestore(
                isTvDevice = false,
                entryOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_UNSPECIFIED,
                restoreOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_LANDSCAPE,
            ),
        )
        // 进场方向与恢复方向一致，无需重复赋值
        assertFalse(
            PlayerTransitionAndPipPolicy.shouldDeferOrientationRestore(
                isTvDevice = false,
                entryOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_LANDSCAPE,
                restoreOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_LANDSCAPE,
            ),
        )
        // 手机竖屏进场、恢复方向为横屏，二者不同 → 稳定后投递一次恢复
        assertTrue(
            PlayerTransitionAndPipPolicy.shouldDeferOrientationRestore(
                isTvDevice = false,
                entryOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_PORTRAIT,
                restoreOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_LANDSCAPE,
            ),
        )
    }

    @Test
    fun `three arg resolve initial orientation keeps portrait entry and ignores passthrough on tv`() {
        // 手机竖屏进场精确方向优先，不被扳回横屏
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_PORTRAIT,
            PlayerTransitionAndPipPolicy.resolveInitialOrientation(
                isTvDevice = false,
                entryOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_PORTRAIT,
                preferredOrientation = null,
            ),
        )
        // 非法进场方向回退到合法透传方向
        assertEquals(
            PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_PORTRAIT,
            PlayerTransitionAndPipPolicy.resolveInitialOrientation(
                isTvDevice = false,
                entryOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_UNSPECIFIED,
                preferredOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_PORTRAIT,
            ),
        )
        // TV 端忽略一切进场/透传方向，恒锁横屏
        assertEquals(
            PlayerOrientationPolicy.ORIENTATION_LANDSCAPE,
            PlayerTransitionAndPipPolicy.resolveInitialOrientation(
                isTvDevice = true,
                entryOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_PORTRAIT,
                preferredOrientation = PlayerTransitionAndPipPolicy.ORIENTATION_SENSOR_PORTRAIT,
            ),
        )
    }
}
