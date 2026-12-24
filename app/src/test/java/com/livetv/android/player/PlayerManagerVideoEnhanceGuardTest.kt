package com.livetv.android.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 源码守卫：PlayerManager 初始化顺序与视频输入元数据清零点不能回归。
 * 这些路径涉及 ExoPlayer/Media3 回调，无法用纯 JVM 测试真实触发。
 */
class PlayerManagerVideoEnhanceGuardTest {

    private val nativeHostSource = File(
        "src/main/java/com/livetv/android/ui/player/NativePlayerHostActivity.kt",
    ).readText(Charsets.UTF_8)

    private val managerSource = File(
        "src/main/java/com/livetv/android/player/PlayerManager.kt",
    ).readText(Charsets.UTF_8)

    @Test
    fun `native host wires listener after player manager assignment`() {
        val assignment = nativeHostSource.indexOf("playerManager = PlayerManager(")
        val wiring = nativeHostSource.indexOf("playerManager.also {", assignment)

        assertTrue("应先创建并赋值 PlayerManager", assignment >= 0)
        assertTrue("赋值后应再配置 listener", wiring > assignment)
        assertFalse(
            "PlayerManager 构造结尾不能直接挂 .also，否则同步回调会读未初始化 lateinit",
            nativeHostSource.substring(assignment, wiring).contains(".also {"),
        )
        assertTrue(
            "listener 必须在赋值完成后注册",
            nativeHostSource.substring(wiring).contains("it.listener = playerUiListener"),
        )
        assertTrue(
            "setVideoEnhanceMode 必须在 listener 注册之后调用",
            nativeHostSource.substring(wiring).contains("it.setVideoEnhanceMode(videoEnhanceMode)"),
        )
    }

    @Test
    fun `video input metadata is cleared at every new playback boundary`() {
        val boundaries = listOf(
            "stop" to "videoInfo = null",
            "switchChannel" to "if (videoEnhanceMode != VideoEnhanceMode.OFF)",
            "prepare" to "if (videoEnhanceMode != VideoEnhanceMode.OFF)",
            "playVod" to "if (player == null)",
            "prepareVod" to "val mediaSource = buildMediaSource(url, null)",
        )

        boundaries.forEach { (function, endMarker) ->
            val start = managerSource.indexOf("fun $function(")
            val end = managerSource.indexOf(endMarker, start)
            assertTrue("应找到 $function 入口", start >= 0)
            assertTrue("应找到 $function 的清零边界", end > start)
            val segment = managerSource.substring(start, end)
            assertTrue("$function 应清空 HDR 标志", segment.contains("currentInputIsHdr = false"))
            assertTrue("$function 应清空输入宽度", segment.contains("currentInputWidth = 0"))
            assertTrue("$function 应清空输入高度", segment.contains("currentInputHeight = 0"))
        }
    }

    @Test
    fun `FILM mode routes to FSR1 while CNN modes keep Anime4K`() {
        assertTrue(
            "FILM 档位必须走 CasGlEffect",
            managerSource.contains("mode == VideoEnhanceMode.FILM") &&
                managerSource.contains("CasGlEffect("),
        )
        assertTrue(
            "Anime4K CNN 档位仍由 Anime4kCnnGlEffect 处理",
            managerSource.contains("Anime4kCnnGlEffect("),
        )
    }
}
