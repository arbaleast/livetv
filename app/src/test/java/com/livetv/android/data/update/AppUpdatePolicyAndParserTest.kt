package com.livetv.android.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdatePolicyAndParserTest {

    private val validSha = "a".repeat(64)

    @Test
    fun `parse valid json with changelog array and string`() {
        val arrayJson = """
            {
              "schemaVersion": 1,
              "versionCode": 5,
              "versionName": "1.2.0",
              "minSdk": 28,
              "forceUpdate": true,
              "changelog": ["1. 修复问题", "2. 提升体验"],
              "apkUrl": "https://cdn.example.com/app.apk",
              "mirrors": ["https://mirror.example.com/app.apk", "http://evil.example.com/app.apk"],
              "sizeBytes": 1024,
              "sha256": "${validSha.uppercase()}"
            }
        """.trimIndent()

        val manifest1 = AppUpdateManifestParser.parse(arrayJson)
        assertNotNull(manifest1)
        manifest1!!
        assertEquals(5, manifest1.versionCode)
        assertEquals("1.2.0", manifest1.versionName)
        assertTrue(manifest1.forceUpdate)
        assertEquals("1. 修复问题\n2. 提升体验", manifest1.changelog)
        assertEquals(listOf("https://mirror.example.com/app.apk"), manifest1.mirrors)
        assertEquals(validSha, manifest1.sha256)

        val stringJson = """
            {
              "schemaVersion": 1,
              "versionCode": 2,
              "versionName": "1.0.1",
              "minSdk": 28,
              "forceUpdate": false,
              "changelog": "单行更新日志",
              "apkUrl": "https://cdn.example.com/app.apk",
              "sizeBytes": 512,
              "sha256": "$validSha"
            }
        """.trimIndent()
        val manifest2 = AppUpdateManifestParser.parse(stringJson)
        assertNotNull(manifest2)
        assertEquals("单行更新日志", manifest2!!.changelog)
    }

    @Test
    fun `reject invalid schemaVersion, bad sha256, non-positive size, missing fields, and cleartext non-local http`() {
        assertNull(AppUpdateManifestParser.parse("{bad"))
        assertNull(
            AppUpdateManifestParser.parse(
                """{"schemaVersion":2,"versionCode":2,"versionName":"1.1","apkUrl":"https://a.com/a.apk","sizeBytes":10,"sha256":"$validSha"}""",
            ),
        )
        assertNull(
            AppUpdateManifestParser.parse(
                """{"schemaVersion":1,"versionCode":2,"versionName":"1.1","apkUrl":"https://a.com/a.apk","sizeBytes":10,"sha256":"short"}""",
            ),
        )
        assertNull(
            AppUpdateManifestParser.parse(
                """{"schemaVersion":1,"versionCode":2,"versionName":"1.1","apkUrl":"https://a.com/a.apk","sizeBytes":0,"sha256":"$validSha"}""",
            ),
        )
        assertNull(
            AppUpdateManifestParser.parse(
                """{"schemaVersion":1,"versionCode":2,"versionName":"1.1","apkUrl":"http://remote.example.com/a.apk","sizeBytes":10,"sha256":"$validSha"}""",
            ),
        )
        // localhost HTTP 测试地址应允许
        assertNotNull(
            AppUpdateManifestParser.parse(
                """{"schemaVersion":1,"versionCode":2,"versionName":"1.1","apkUrl":"http://127.0.0.1:8080/a.apk","sizeBytes":10,"sha256":"$validSha"}""",
            ),
        )
        // 缺少必填字段（versionCode / versionName / apkUrl / sha256）应拦截
        assertNull(AppUpdateManifestParser.parse("""{"schemaVersion":1,"versionName":"1.1","apkUrl":"https://a.com/a.apk","sizeBytes":10,"sha256":"$validSha"}"""))
        assertNull(AppUpdateManifestParser.parse("""{"schemaVersion":1,"versionCode":2,"apkUrl":"https://a.com/a.apk","sizeBytes":10,"sha256":"$validSha"}"""))
        assertNull(AppUpdateManifestParser.parse("""{"schemaVersion":1,"versionCode":2,"versionName":"1.1","sizeBytes":10,"sha256":"$validSha"}"""))
        assertNull(AppUpdateManifestParser.parse("""{"schemaVersion":1,"versionCode":2,"versionName":"1.1","apkUrl":"https://a.com/a.apk","sizeBytes":10}"""))
    }

    @Test
    fun `policy evaluates cooldown, versionCode, minSdk, ignoredVersion, and forceUpdate`() {
        val now = 100_000_000L
        assertFalse("自动检查开关关闭时无条件短路", AppUpdatePolicy.shouldAutoCheck(false, 0L, now))
        assertFalse(
            "自动检查开关关闭时即使超过 24h 也不自动检查",
            AppUpdatePolicy.shouldAutoCheck(false, now - AppUpdatePolicy.AUTO_CHECK_COOLDOWN_MS * 2, now),
        )
        assertTrue(AppUpdatePolicy.shouldAutoCheck(true, 0L, now))
        assertFalse(AppUpdatePolicy.shouldAutoCheck(true, now - 10_000L, now))
        assertTrue(AppUpdatePolicy.shouldAutoCheck(true, now - AppUpdatePolicy.AUTO_CHECK_COOLDOWN_MS, now))

        val base = AppUpdateManifest(
            schemaVersion = 1,
            versionCode = 3,
            versionName = "1.2.0",
            minSdk = 28,
            forceUpdate = false,
            changelog = "",
            apkUrl = "https://cdn.example.com/app.apk",
            mirrors = emptyList(),
            sizeBytes = 100L,
            sha256 = validSha,
        )

        assertEquals(
            AppUpdatePolicy.Decision.UpToDate,
            AppUpdatePolicy.evaluate(base.copy(versionCode = 2), currentVersionCode = 2, deviceSdk = 30, ignoredVersionCode = 0, manual = true),
        )
        assertEquals(
            AppUpdatePolicy.Decision.UpToDate,
            AppUpdatePolicy.evaluate(base.copy(versionCode = 1), currentVersionCode = 2, deviceSdk = 30, ignoredVersionCode = 0, manual = true),
        )
        assertEquals(
            AppUpdatePolicy.Decision.SdkTooLow,
            AppUpdatePolicy.evaluate(base.copy(minSdk = 33), currentVersionCode = 2, deviceSdk = 30, ignoredVersionCode = 0, manual = true),
        )
        assertEquals(
            AppUpdatePolicy.Decision.Ignored,
            AppUpdatePolicy.evaluate(base, currentVersionCode = 2, deviceSdk = 30, ignoredVersionCode = 3, manual = false),
        )
        assertTrue(
            AppUpdatePolicy.evaluate(base, currentVersionCode = 2, deviceSdk = 30, ignoredVersionCode = 3, manual = true)
                is AppUpdatePolicy.Decision.Available,
        )
        assertTrue(
            AppUpdatePolicy.evaluate(base.copy(forceUpdate = true), currentVersionCode = 2, deviceSdk = 30, ignoredVersionCode = 3, manual = false)
                is AppUpdatePolicy.Decision.Available,
        )
    }

    @Test
    fun `debug build skips automatic update check while manual and release automatic checks remain allowed`() {
        assertFalse(
            "Debug 构建自动检查应跳过",
            AppUpdatePolicy.shouldStartCheck(manual = false, isDebugBuild = true),
        )
        assertTrue(
            "Debug 构建手动检查应放行",
            AppUpdatePolicy.shouldStartCheck(manual = true, isDebugBuild = true),
        )
        assertTrue(
            "Release 构建自动检查应放行",
            AppUpdatePolicy.shouldStartCheck(manual = false, isDebugBuild = false),
        )
        assertTrue(
            "Release 构建手动检查应放行",
            AppUpdatePolicy.shouldStartCheck(manual = true, isDebugBuild = false),
        )
    }
}
