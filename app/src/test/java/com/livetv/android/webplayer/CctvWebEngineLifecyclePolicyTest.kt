package com.livetv.android.webplayer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** CctvWebEngine 渲染进程死亡、Cookie 隔离与 PiP 防休眠的纯 JVM 策略/接线守卫。 */
class CctvWebEngineLifecyclePolicyTest {

    @Test
    fun `only main renderer crash is classified as main`() {
        assertTrue(
            CctvWebLifecyclePolicy.isMainRendererCrash(
                warmSlotMatch = false,
                previousSlotMatch = false,
                mainViewMatch = true,
            ),
        )
        assertFalse(
            CctvWebLifecyclePolicy.isMainRendererCrash(
                warmSlotMatch = true,
                previousSlotMatch = false,
                mainViewMatch = true,
            ),
        )
        assertFalse(
            CctvWebLifecyclePolicy.isMainRendererCrash(
                warmSlotMatch = false,
                previousSlotMatch = true,
                mainViewMatch = true,
            ),
        )
    }

    @Test
    fun `pip and error states never schedule or execute background suspend`() {
        assertFalse(
            CctvWebLifecyclePolicy.shouldScheduleBackgroundSuspend(
                isChangingConfigurations = false,
                isFinishingOrDestroyed = false,
                hasWebView = true,
                loadFailed = false,
                isInPipMode = true,
            ),
        )
        assertFalse(
            CctvWebLifecyclePolicy.shouldSuspendInBackground(
                isFinishingOrDestroyed = false,
                loadFailed = false,
                isInPipMode = true,
            ),
        )
        assertFalse(
            CctvWebLifecyclePolicy.shouldScheduleBackgroundSuspend(
                isChangingConfigurations = false,
                isFinishingOrDestroyed = false,
                hasWebView = true,
                loadFailed = true,
                isInPipMode = false,
            ),
        )
        assertTrue(
            CctvWebLifecyclePolicy.shouldScheduleBackgroundSuspend(
                isChangingConfigurations = false,
                isFinishingOrDestroyed = false,
                hasWebView = true,
                loadFailed = false,
                isInPipMode = false,
            ),
        )
    }

    @Test
    fun `engine wiring invalidates generation clears cookies only for main crash and guards late callbacks`() {
        val source = File("src/main/java/com/livetv/android/webplayer/CctvWebEngine.kt")
            .readText(Charsets.UTF_8)
        val mainCrash = source.substringAfter("override fun onRenderProcessGone(")
            .substringBefore("val chromeClient")
        assertTrue(mainCrash.contains("isMainCrash = CctvWebLifecyclePolicy.isMainRendererCrash("))
        assertTrue(mainCrash.contains("if (!isMainCrash) return true"))
        assertTrue(
            "主 WebView 崩溃必须先推进 generation",
            mainCrash.indexOf("switchGeneration.nextGeneration()") in 0 until
                mainCrash.indexOf("CookieManager.getInstance().removeAllCookies(null)"),
        )
        assertTrue(
            "Cookie 清理必须位于主 WebView 判定之后",
            mainCrash.indexOf("if (!isMainCrash) return true") <
                mainCrash.indexOf("CookieManager.getInstance().removeAllCookies(null)"),
        )
        assertTrue(source.contains("private fun pollState() {\n        if (loadFailed) return"))
        assertTrue(source.contains("if (loadFailed) return@evaluateJavascript"))
        assertTrue(source.contains("private fun suspendWebViewInBackground() {\n        val view = webView ?: return\n        if (!CctvWebLifecyclePolicy.shouldSuspendInBackground("))
        assertTrue(source.contains("shouldScheduleBackgroundSuspend("))
    }
}
