package com.livetv.android.data.cctv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * CCTV 数据层的**源码守卫**（对齐 `MgtvEndpointsTest` 的守卫写法）。
 *
 * 目的：保证频道目录数据只来自 `assets/cctv_channels.json`，且任何源码都不携带真实凭据；
 * 同时允许「鉴权协议类」包含公开端点常量与官方前端下发的固定盐（二者均非用户凭据）。
 *
 * 按职责拆成两组：
 * - **名录类**（`CctvChannelCatalog` / `CctvCatalogCoordinator`）：只允许静态元数据，
 *   严禁播放地址、签名、凭据、频道名表；
 * - **鉴权协议类**（`CctvDn*`）：允许公开端点/字段名/固定盐，但严禁真实凭据头、真实签名值、
 *   IP 地址与硬编码频道名表。
 */
class CctvCatalogSourceGuardTest {

    private val dir = File("src/main/java/com/livetv/android/data/cctv")

    /** 官方前端内联脚本里下发的固定指纹盐，属公开常量，非用户凭据。 */
    private val allowedPublicSalt = "4f779c20f6974ccba20e28d63529d0ef"

    /** 名录类文件：只承载静态频道元数据。 */
    private val catalogFiles = listOf("CctvChannelCatalog.kt", "CctvCatalogCoordinator.kt")

    private val forbiddenInCatalog = listOf(
        "http://",
        "https://",
        ".m3u8",
        ".flv",
        "auth-key",
        "Cookie:",
        "streamUrl = \"http",
    )

    private val ipLike = Regex("(?<![0-9.])\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}(?![0-9.])")
    private val channelNameTable = Regex("\"CCTV-?\\d")
    private val hex32 = Regex("(?<![0-9A-Za-z])[0-9a-f]{32}(?![0-9A-Za-z])")

    @Test
    fun `cctv catalog source files contain no playback url signature or credential`() {
        assertTrue("CCTV 数据层目录应存在: ${dir.absolutePath}", dir.exists())
        catalogFiles.forEach { name ->
            val file = File(dir, name)
            assertTrue("名录源文件应存在: ${file.absolutePath}", file.isFile)
            val source = file.readText(Charsets.UTF_8)
            forbiddenInCatalog.forEach { token ->
                assertFalse(
                    "$name 不应出现播放地址/签名/凭据 token：$token",
                    source.contains(token),
                )
            }
            assertFalse("$name 不应硬编码 IP 地址", ipLike.containsMatchIn(source))
            assertFalse(
                "$name 不应硬编码频道名称表（频道数据只能来自 assets JSON）",
                channelNameTable.containsMatchIn(source),
            )
        }
    }

    @Test
    fun `cctv auth protocol files carry only public constants and no real credentials`() {
        assertTrue("CCTV 数据层目录应存在: ${dir.absolutePath}", dir.exists())
        val authFiles = dir.listFiles()?.filter {
            it.isFile && it.name.endsWith(".kt") && it.name.startsWith("CctvDn")
        }.orEmpty()
        assertTrue("应至少存在 CCTV 鉴权协议源文件", authFiles.isNotEmpty())

        authFiles.forEach { file ->
            val source = file.readText(Charsets.UTF_8)
            assertFalse("${file.name} 不应出现真实凭据头 Cookie:", source.contains("Cookie:"))
            assertFalse("${file.name} 不应硬编码 IP 地址", ipLike.containsMatchIn(source))
            assertFalse(
                "${file.name} 不应硬编码频道名称表（频道数据只能来自 assets JSON）",
                channelNameTable.containsMatchIn(source),
            )
            // 除官方公开固定盐外，不应出现任何 32 位十六进制字面量（疑似真实签名值）。
            val unexpectedHex = hex32.findAll(source).map { it.value }
                .filter { !it.equals(allowedPublicSalt, ignoreCase = true) }
                .toList()
            assertTrue(
                "${file.name} 不应硬编码疑似 sign（32 位十六进制字面量）：$unexpectedHex",
                unexpectedHex.isEmpty(),
            )
        }
    }

    @Test
    fun `cctv channel json only carries static metadata`() {
        val file = File("src/main/assets/cctv_channels.json")
        assertTrue("静态候选频道表应存在: ${file.absolutePath}", file.exists())

        val json = file.readText(Charsets.UTF_8)
        listOf("http://", "https://", ".m3u8", ".ts", ".flv", "auth-key", "Cookie:", "streamUrl")
            .forEach { token ->
                assertFalse("cctv_channels.json 不应包含：$token", json.contains(token))
            }
    }
}
