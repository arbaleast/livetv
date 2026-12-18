package com.livetv.android.domain.perf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Release 隔离守卫：静态扫描 main 与 release 源集，禁止 debug 专属浮窗/故障注入类、
 * 禁止反射绕过源集隔离，并确认 debug 与 release 源集各有一份桥接工厂。
 */
class PerfReleaseIsolationGuardTest {

    private fun kotlinSources(relativeDir: String): List<File> {
        val root = File(relativeDir)
        if (!root.exists()) return emptyList()
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private fun allText(files: List<File>): String = files.joinToString("\n") { it.readText() }

    @Test
    fun `main sources never reference debug only classes`() {
        val markers = listOf(
            "PerfDebugHud",
            "FaultInjector",
            "DebugHud",
            "import com.livetv.android.debug",
        )
        val text = allText(kotlinSources("src/main/java"))
        markers.forEach { assertFalse("main 含 debug 专属引用：$it", text.contains(it)) }
    }

    @Test
    fun `release sources contain no hud window or fault injection`() {
        val markers = listOf(
            "PerfDebugHud",
            "FaultInjector",
            "WindowManager",
            "addView(",
            "LayoutInflater",
        )
        val text = allText(kotlinSources("src/release/java"))
        markers.forEach { assertFalse("release 含调试残留：$it", text.contains(it)) }
    }

    @Test
    fun `no reflection based isolation bypass in main or release`() {
        val markers = listOf(
            "Class.forName",
            "java.lang.reflect",
            "getDeclaredField",
            "getDeclaredMethod",
        )
        val text = allText(kotlinSources("src/main/java") + kotlinSources("src/release/java"))
        markers.forEach { assertFalse("发现反射绕过：$it", text.contains(it)) }
    }

    @Test
    fun `bridge factory exists in both debug and release source sets`() {
        val debugFactories = kotlinSources("src/debug/java").filter { it.name == "PerfDebugBridgeFactory.kt" }
        val releaseFactories = kotlinSources("src/release/java").filter { it.name == "PerfDebugBridgeFactory.kt" }
        assertTrue("debug 源集缺桥接工厂", debugFactories.isNotEmpty())
        assertTrue("release 源集缺桥接工厂", releaseFactories.isNotEmpty())
    }

    @Test
    fun `release bridge factory is a no op`() {
        val text = allText(kotlinSources("src/release/java").filter { it.name == "PerfDebugBridgeFactory.kt" })
        assertTrue(text.contains("NoOpPerfDebugBridge"))
        assertTrue(text.contains("= Unit"))
        assertFalse(text.contains("View"))
        assertFalse(text.contains("Hud"))
    }
}
