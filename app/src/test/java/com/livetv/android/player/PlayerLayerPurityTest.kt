package com.livetv.android.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 纯策略层的**架构约束**测试。
 *
 * 任务书要求：`RetryPolicy` / `ChannelNavigator` / `PlaybackState` / `PlaybackReducer` /
 * `PlaybackError` / `PlaybackErrorMapper` 以及阶段二新增的 `PlayerAction` / `PlayerEvent` /
 * `NativePlayerUiState` / `VideoInfoSnapshot` 不得引用 `android.*`、`android.os.Handler`、
 * `androidx.media3.*`。这里用源码扫描把该约束固化成可回归的测试。
 */
class PlayerLayerPurityTest {

    /** 必须保持纯 Kotlin（不依赖 Android / Media3）的源文件。 */
    private val pureFiles = listOf(
        "AdAudioDetector.kt",
        "AdMuteStateMachine.kt",
        "PlaybackState.kt",
        "PlaybackEvent.kt",
        "PlaybackReducer.kt",
        "PlaybackError.kt",
        "PlaybackErrorMapper.kt",
        "RetryPolicy.kt",
        "ChannelNavigator.kt",
        // 阶段二：单一观察 / 控制口的纯 Kotlin 载体
        "PlayerAction.kt",
        "PlayerEvent.kt",
        "NativePlayerUiState.kt",
        "VideoInfoSnapshot.kt",
    )

    private fun sourceOf(fileName: String): String {
        val file = File("src/main/java/com/livetv/android/player/$fileName")
        assertTrue("源文件应存在: ${file.absolutePath}", file.exists())
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun `pure strategy layer does not import android or media3`() {
        pureFiles.forEach { fileName ->
            val source = sourceOf(fileName)
            val forbidden = listOf(
                "import android.",
                "import androidx.media3.",
                "android.net.Uri",
                "android.os.Handler",
            )
            forbidden.forEach { token ->
                assertFalse(
                    "$fileName 不应引用 $token",
                    source.contains(token),
                )
            }
        }
    }

    @Test
    fun `pure strategy layer does not reference Handler or Looper`() {
        pureFiles.forEach { fileName ->
            val source = sourceOf(fileName)
            assertFalse("$fileName 不应引用 Handler", source.contains("Handler("))
            assertFalse("$fileName 不应引用 Looper", source.contains("Looper"))
        }
    }

    @Test
    fun `player package contains exactly the expected pure files plus the bridge`() {
        val playerDir = File("src/main/java/com/livetv/android/player")
        assertTrue("player 包目录应存在", playerDir.exists())

        val actual = playerDir.listFiles()?.map { it.name }?.sorted().orEmpty()
        val expected = (pureFiles + "PlayerManager.kt").sorted()

        assertEquals(expected, actual)
    }

    @Test
    fun `domain stream layer stays free of android and json dependencies`() {
        // 4K 点播抽取逻辑落在 domain/stream，必须保持纯 Kotlin：
        // 零 android.* / androidx.* / org.json，资产与网络解析由 data 层注入。
        val domainStreamDir = File("src/main/java/com/livetv/android/domain/stream")
        assertTrue("domain/stream 目录应存在", domainStreamDir.isDirectory)
        val files = domainStreamDir.listFiles()?.filter { it.isFile && it.name.endsWith(".kt") }.orEmpty()
        assertTrue("domain/stream 应至少有一个源文件", files.isNotEmpty())
        val forbidden = listOf("import android.", "import androidx.", "import org.json")
        files.forEach { file ->
            val source = file.readText(Charsets.UTF_8)
            forbidden.forEach { token ->
                assertFalse("${file.name} 不应引用 $token", source.contains(token))
            }
        }
    }

    @Test
    fun `domain vod layer stays free of android and json dependencies`() {
        // VOD 方案 B 的领域模型 / 策略 / 状态机必须是纯 Kotlin，
        // 保证 P1/P2 用例可在 JVM 直接回归，且不被 Android 生命周期绑架。
        val domainVodDir = File("src/main/java/com/livetv/android/domain/vod")
        assertTrue("domain/vod 目录应存在", domainVodDir.isDirectory)
        val files = domainVodDir.listFiles()?.filter { it.isFile && it.name.endsWith(".kt") }.orEmpty()
        assertTrue("domain/vod 应至少有一个源文件", files.isNotEmpty())
        val forbidden = listOf("import android.", "import androidx.", "import org.json")
        files.forEach { file ->
            val source = file.readText(Charsets.UTF_8)
            forbidden.forEach { token ->
                assertFalse("${file.name} 不应引用 $token", source.contains(token))
            }
        }
    }

    @Test
    fun `domain vod ui reducer layer stays free of android dependencies`() {
        // P5-1 纯 UI 归约层放在 domain/vod/ui 独立纯包子目录，必须与领域层一样零 Android 依赖。
        // 采用递归目录断言，防止后续新增纯层文件绕过检查。
        val domainVodUiDir = File("src/main/java/com/livetv/android/domain/vod/ui")
        assertTrue("domain/vod/ui 目录应存在", domainVodUiDir.isDirectory)
        val files = domainVodUiDir.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList()
        assertTrue("domain/vod/ui 应至少有一个源文件", files.isNotEmpty())
        val forbidden = listOf("import android.", "import androidx.", "import org.json", "androidx.media3")
        files.forEach { file ->
            val source = file.readText(Charsets.UTF_8)
            forbidden.forEach { token ->
                assertFalse("${file.name} 不应引用 $token", source.contains(token))
            }
        }
    }

    @Test
    fun `live modules do not depend on vod packages`() {
        // 直播核心链路（domain/stream、data/cctv、data/mgtv 与 player 纯策略层）不得引入 VOD 包，
        // 保证方案 B 与直播目录/流解析零耦合，直播模块零回归。
        // PlayerManager 是唯一的宿主桥接层，允许同时容纳两条链路，故排除在断言之外。
        val vodImports = listOf("import com.livetv.android.domain.vod", "import com.livetv.android.data.vod")
        val liveDirs = listOf(
            "src/main/java/com/livetv/android/domain/stream",
            "src/main/java/com/livetv/android/data/cctv",
            "src/main/java/com/livetv/android/data/mgtv",
        )
        liveDirs.forEach { dirName ->
            val dir = File(dirName)
            if (!dir.isDirectory) return@forEach
            dir.listFiles()?.filter { it.isFile && it.name.endsWith(".kt") }.orEmpty().forEach { file ->
                val source = file.readText(Charsets.UTF_8)
                vodImports.forEach { token ->
                    assertFalse("直播模块 ${file.name} 不应引入 VOD 包 $token", source.contains(token))
                }
            }
        }
        // player 包只检查纯策略文件（不含桥接层 PlayerManager）。
        pureFiles.forEach { fileName ->
            val source = sourceOf(fileName)
            vodImports.forEach { token ->
                assertFalse("$fileName 不应引入 VOD 包 $token", source.contains(token))
            }
        }
    }
}
