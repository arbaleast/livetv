package com.livetv.android.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 波次 4 安全与发布构建静态守卫：备份封口、数据提取规则与 JNI ProGuard 保留。 */
class SecurityHardeningGuardTest {

    private fun source(path: String): String {
        val file = File(path)
        assertTrue("缺少 $path", file.isFile)
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun `manifest disables automatic backup and binds data extraction rules`() {
        val manifest = source("src/main/AndroidManifest.xml")
        assertTrue(
            "application 必须显式关闭 allowBackup",
            manifest.contains("android:allowBackup=\"false\""),
        )
        assertTrue(
            "application 必须绑定 dataExtractionRules",
            manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""),
        )
        assertTrue(
            "Android 12 以下必须同时关闭 fullBackupContent 自动备份",
            manifest.contains("android:fullBackupContent=\"false\""),
        )
        assertFalse("main Manifest 不得残留 allowBackup=true", manifest.contains("android:allowBackup=\"true\""))

        val debugManifest = source("src/debug/AndroidManifest.xml")
        assertFalse("debug Manifest 不得覆盖 allowBackup", debugManifest.contains("allowBackup"))
        assertFalse("debug Manifest 不得覆盖 dataExtractionRules", debugManifest.contains("dataExtractionRules"))
    }

    @Test
    fun `data extraction rules exclude all app data from cloud backup and device transfer`() {
        val rules = source("src/main/res/xml/data_extraction_rules.xml")
        assertTrue(rules.contains("<data-extraction-rules>"))
        val cloud = rules.substringAfter("<cloud-backup>").substringBefore("</cloud-backup>")
        val transfer = rules.substringAfter("<device-transfer>").substringBefore("</device-transfer>")
        assertTrue("缺少 cloud-backup 排除块", cloud.isNotBlank())
        assertTrue("缺少 device-transfer 排除块", transfer.isNotBlank())
        for ((name, block) in listOf("cloud-backup" to cloud, "device-transfer" to transfer)) {
            for (domain in listOf("root", "file", "database", "sharedpref", "external")) {
                assertTrue(
                    "$name 缺少 $domain 域的全量排除",
                    block.contains("<exclude domain=\"$domain\" path=\".\" />"),
                )
            }
            assertTrue("$name 必须排除 sharepref（覆盖三个敏感 prefs 与 WebView 数据）", block.contains("domain=\"sharedpref\""))
        }
    }

    @Test
    fun `proguard keeps CctvNativeDecryptor and existing sherpa rules`() {
        val rules = source("proguard-rules.pro")
        assertTrue(
            "必须显式保留 native JNI 桥接类",
            rules.contains("-keep class com.livetv.android.media.CctvNativeDecryptor { *; }"),
        )
        assertTrue(
            "既有 sherpa-onnx 保留规则不得误删",
            rules.contains("-keep class com.k2fsa.sherpa.onnx.** { *; }"),
        )
        assertTrue(rules.contains("-dontwarn com.k2fsa.sherpa.onnx.**"))
    }
}
