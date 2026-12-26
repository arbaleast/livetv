package com.livetv.android.ui.shared.playerloading

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 左下角日志宽度避开动图列并随容器收缩的纯 JVM 策略测试。 */
class PlayerLoadingDebugLogLayoutTest {

    @Test
    fun `width stops at the centered animation column`() {
        assertEquals(
            252,
            PlayerLoadingDebugLogLayout.maxWidthPx(
                overlayWidthPx = 1_080,
                whaleWidthPx = 520,
                safeLeftPx = 0,
                startMarginPx = 16,
                gapPx = 12,
                maxWidthPx = 600,
            ),
        )
    }

    @Test
    fun `width respects safe area and clamps to configured maximum`() {
        assertEquals(
            152,
            PlayerLoadingDebugLogLayout.maxWidthPx(
                overlayWidthPx = 1_080,
                whaleWidthPx = 520,
                safeLeftPx = 100,
                startMarginPx = 16,
                gapPx = 12,
                maxWidthPx = 600,
            ),
        )
        assertEquals(
            600,
            PlayerLoadingDebugLogLayout.maxWidthPx(
                overlayWidthPx = 2_000,
                whaleWidthPx = 100,
                safeLeftPx = 0,
                startMarginPx = 16,
                gapPx = 12,
                maxWidthPx = 600,
            ),
        )
    }

    @Test
    fun `narrow screens can shrink the log width to zero`() {
        assertEquals(
            22,
            PlayerLoadingDebugLogLayout.maxWidthPx(
                overlayWidthPx = 300,
                whaleWidthPx = 200,
                safeLeftPx = 0,
                startMarginPx = 16,
                gapPx = 12,
                maxWidthPx = 600,
            ),
        )
        assertEquals(
            0,
            PlayerLoadingDebugLogLayout.maxWidthPx(
                overlayWidthPx = 200,
                whaleWidthPx = 180,
                safeLeftPx = 0,
                startMarginPx = 16,
                gapPx = 12,
                maxWidthPx = 600,
            ),
        )
        assertEquals(
            0,
            PlayerLoadingDebugLogLayout.maxWidthPx(
                overlayWidthPx = 0,
                whaleWidthPx = 0,
                safeLeftPx = 0,
                startMarginPx = 0,
                gapPx = 0,
                maxWidthPx = 600,
            ),
        )
    }

    @Test
    fun `overlay uses the shared layout policy instead of a fixed minimum`() {
        val overlay = File(
            "src/main/java/com/livetv/android/ui/shared/playerloading/UniversalPlayerLoadingOverlay.kt",
        ).readText(Charsets.UTF_8)
        assertTrue(overlay.contains("PlayerLoadingDebugLogLayout.maxWidthPx("))
        assertFalse(overlay.contains("coerceIn(dp(96), dp(220))"))
    }
}
