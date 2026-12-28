package com.livetv.android.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReleaseMirrorPolicyTest {

    @Test
    fun `default primary manifest chain has five ordered deduped candidates`() {
        val urls = ReleaseMirrorPolicy.buildManifestCandidateUrls(ReleaseMirrorPolicy.PRIMARY_MANIFEST_URL)
        assertEquals(
            listOf(
                ReleaseMirrorPolicy.PRIMARY_MANIFEST_URL,
                "https://gh-proxy.com/" + ReleaseMirrorPolicy.CANONICAL_LATEST_MANIFEST_URL,
                "https://ghfast.top/" + ReleaseMirrorPolicy.CANONICAL_LATEST_MANIFEST_URL,
                "https://ghproxy.net/" + ReleaseMirrorPolicy.CANONICAL_LATEST_MANIFEST_URL,
                ReleaseMirrorPolicy.CANONICAL_LATEST_MANIFEST_URL,
            ),
            urls,
        )
        assertEquals(urls.size, urls.distinct().size)
    }

    @Test
    fun `blank input is empty and trimmed custom override stays alone`() {
        assertTrue(ReleaseMirrorPolicy.buildManifestCandidateUrls("   ").isEmpty())
        assertEquals(
            listOf("http://127.0.0.1:8080/update.json"),
            ReleaseMirrorPolicy.buildManifestCandidateUrls(" http://127.0.0.1:8080/update.json "),
        )
    }

    @Test
    fun `custom local override never mixes public mirrors into manifest chain`() {
        val localHost = "http://localhost:8080/update.json"
        val custom = "https://mirror.example.com/update.json"
        for (override in listOf(localHost, custom)) {
            val urls = ReleaseMirrorPolicy.buildManifestCandidateUrls(override)
            assertEquals(listOf(override), urls)
            assertFalse(urls.any { it.contains("github.com", ignoreCase = true) })
            assertFalse(urls.any { it.contains("gh-proxy", ignoreCase = true) })
            assertFalse(urls.any { it.contains("workers" + ".dev", ignoreCase = true) })
        }
    }

    @Test
    fun `apk candidates preserve native order and dedup`() {
        val canonical = "https://github.com/arbaleast/livetv/releases/download/v1.2.0/livetv.apk"
        val mirror = "https://mirror.example.com/livetv.apk"
        val urls = ReleaseMirrorPolicy.buildApkCandidateUrls(listOf(mirror, canonical, mirror))
        assertEquals(
            listOf(
                mirror,
                "https://gh-proxy.com/$canonical",
                "https://ghfast.top/$canonical",
                "https://ghproxy.net/$canonical",
                canonical,
            ),
            urls,
        )
        assertEquals(urls.size, urls.distinct().size)
    }

    @Test
    fun `duplicate proxy prefixes are collapsed instead of double layered`() {
        val canonical = "https://github.com/arbaleast/livetv/releases/download/v1.2.0/livetv.apk"
        val layered = "https://gh-proxy.com/https://gh-proxy.com/$canonical"
        val urls = ReleaseMirrorPolicy.buildApkCandidateUrls(listOf(layered))
        assertEquals("https://gh-proxy.com/$canonical", urls.first())
        assertTrue(urls.contains(canonical))
        assertFalse(
            urls.any { it.contains("https://gh-proxy.com/https://gh-proxy.com/", ignoreCase = true) },
        )

        val mixed = "https://ghfast.top/https://ghproxy.net/$canonical"
        val mixedUrls = ReleaseMirrorPolicy.buildApkCandidateUrls(listOf(mixed))
        assertTrue(mixedUrls.none { it.contains("https://ghfast.top/https://ghproxy.net/", ignoreCase = true) })
        assertTrue(mixedUrls.any { it == "https://ghfast.top/$canonical" })
        assertTrue(mixedUrls.any { it == "https://ghproxy.net/$canonical" })
        assertEquals(canonical, mixedUrls.last())
    }

    @Test
    fun `canonical release asset detection is case insensitive`() {
        val upper = "https://GITHUB.COM/arbaleast/livetv/releases/LATEST/download/livetv.apk"
        val urls = ReleaseMirrorPolicy.buildApkCandidateUrls(listOf(upper))
        assertEquals(upper, urls.last())
        assertTrue(urls.any { it.startsWith("https://gh-proxy.com/", ignoreCase = true) })
        assertTrue(urls.any { it.startsWith("https://ghfast.top/", ignoreCase = true) })
        assertTrue(urls.any { it.startsWith("https://ghproxy.net/", ignoreCase = true) })
    }

    @Test
    fun `bare github apk is last and accelerator sources come first`() {
        val canonical = "https://github.com/arbaleast/livetv/releases/download/v2/livetv.apk"
        val proxy = "https://ghfast.top/$canonical"
        val urls = ReleaseMirrorPolicy.buildApkCandidateUrls(listOf(canonical, proxy))
        assertEquals("https://gh-proxy.com/$canonical", urls.first())
        assertTrue(urls.indexOf(proxy) > 0)
        assertEquals(canonical, urls.last())
        assertEquals(urls.size, urls.distinct().size)
    }

    @Test
    fun `self hosted apk stays first while github fallback remains last`() {
        val selfHosted = "https://release.arbaleast.top/livetv-v2-release.apk"
        val canonical = "https://github.com/arbaleast/livetv/releases/download/v2/livetv.apk"
        val urls = ReleaseMirrorPolicy.buildApkCandidateUrls(listOf(selfHosted, canonical))
        assertEquals(selfHosted, urls.first())
        assertEquals(canonical, urls.last())
    }

    @Test
    fun `local only apk input never produces public proxy candidates`() {
        val local = "http://127.0.0.1:8080/livetv.apk"
        val localHost = "http://localhost:8080/livetv.apk"
        val urls = ReleaseMirrorPolicy.buildApkCandidateUrls(listOf(local, localHost, local))
        assertEquals(listOf(local, localHost), urls)
        assertFalse(urls.any { it.contains("gh-proxy", ignoreCase = true) })
        assertFalse(urls.any { it.contains("ghfast", ignoreCase = true) })
        assertFalse(urls.any { it.contains("ghproxy", ignoreCase = true) })
        assertFalse(urls.any { it.contains("github.com", ignoreCase = true) })
    }

    @Test
    fun `default candidate chains never contain workers dev host`() {
        val manifest = ReleaseMirrorPolicy.buildManifestCandidateUrls(ReleaseMirrorPolicy.PRIMARY_MANIFEST_URL)
        val apk = ReleaseMirrorPolicy.buildApkCandidateUrls(
            listOf("https://github.com/arbaleast/livetv/releases/download/v1/livetv.apk"),
        )
        assertFalse((manifest + apk).any { it.contains("workers" + ".dev", ignoreCase = true) })
    }

    @Test
    fun `release workflow manifest template parses into the client contract`() {
        val workflow = listOf(
            File("../.github/workflows/release.yml"),
            File(".github/workflows/release.yml"),
            File("../../.github/workflows/release.yml"),
        ).firstOrNull { it.isFile }
            ?: throw AssertionError("缺少 release.yml")
        val workflowText = workflow.readText(Charsets.UTF_8)
        val buildGradle = File("build.gradle.kts")
            .also { assertTrue("缺少 build.gradle.kts", it.isFile) }
            .readText(Charsets.UTF_8)

        val minSdkMatch = Regex("minSdk\\s*=\\s*(\\d+)").find(buildGradle)
        assertTrue("build.gradle.kts 缺少 minSdk", minSdkMatch != null)
        val minSdk = minSdkMatch!!.groupValues[1].toInt()
        assertTrue("minSdk 非法", minSdk > 0)
        assertTrue(
            "release.yml 必须从 build.gradle.kts 读取 minSdk",
            workflowText.contains("src.match(/minSdk\\s*=\\s*(\\d+)/)"),
        )

        val tag = "v1.2.3"
        val apkUrl = "https://github.com/arbaleast/livetv/releases/download/$tag/livetv-$tag-release.apk"
        val mirrors = ReleaseMirrorPolicy.DEFAULT_PUBLIC_MIRROR_PREFIXES.map { it + apkUrl }
        val sha256 = "a".repeat(64)
        val manifestTemplate = Regex("""const\s+manifest\s*=\s*\{([\s\S]*?)\r?\n\s*\};""")
            .find(workflowText)
            ?.groupValues
            ?.get(1)
            ?: throw AssertionError("release.yml 缺少 manifest 模板")
        val templateFields = manifestTemplate.lineSequence()
            .map { it.trim().removeSuffix(",") }
            .filter { it.isNotEmpty() }
            .associate { line ->
                val separator = line.indexOf(':')
                assertTrue("manifest 模板字段格式错误: $line", separator > 0)
                line.substring(0, separator).trim() to line.substring(separator + 1).trim()
            }
        assertEquals(
            "release.yml manifest 模板字段与客户端契约不一致",
            mapOf(
                "schemaVersion" to "1",
                "versionCode" to "versionCode",
                "versionName" to "versionName",
                "minSdk" to "Number(process.argv[3])",
                "forceUpdate" to "false",
                "changelog" to "changelog",
                "apkUrl" to "apkUrl",
                "mirrors" to "mirrors",
                "sizeBytes" to "Number(process.argv[4])",
                "sha256" to "process.argv[5].toLowerCase()",
            ),
            templateFields,
        )
        assertTrue(
            "release.yml 缺少 changelog 空数组初始化",
            Regex("""const\s+changelog\s*=\s*\[\s*\]\s*;""").containsMatchIn(workflowText),
        )
        assertTrue(
            "release.yml 缺少 changelog 逐行注入",
            workflowText.contains("changelog.push(line)") &&
                workflowText.contains("changelog: changelog"),
        )

        val manifestValues = mapOf(
            "schemaVersion" to "1",
            "versionCode" to "12",
            "versionName" to "\"1.2.3\"",
            "minSdk" to minSdk.toString(),
            "forceUpdate" to "false",
            "apkUrl" to "\"$apkUrl\"",
            "mirrors" to mirrors.joinToString(prefix = "[", postfix = "]") { "\"$it\"" },
            "sizeBytes" to "12345678",
            "sha256" to "\"$sha256\"",
        )
        fun renderJson(changelogJson: String): String {
            val values = manifestValues + ("changelog" to changelogJson)
            return templateFields.keys.joinToString(prefix = "{", postfix = "}") { key ->
                val value = values[key] ?: throw AssertionError("manifest 模板出现未映射字段: $key")
                "\"$key\": $value"
            }
        }

        assertTrue("release.yml 缺少 schemaVersion 模板", workflowText.contains("schemaVersion: 1"))
        assertTrue("release.yml 缺少 sizeBytes 模板", workflowText.contains("sizeBytes: Number(process.argv[4])"))
        assertTrue("release.yml 缺少 sha256 模板", workflowText.contains("sha256: process.argv[5].toLowerCase()"))
        assertTrue("release.yml 缺少 apkUrl 模板", workflowText.contains("releases/download/"))
        assertTrue("release.yml 缺少三个公共镜像前缀", mirrors.all { workflowText.contains(it.substringBefore(apkUrl)) })

        fun assertManifestContract(manifest: AppUpdateManifest?, expectedChangelog: String) {
            assertTrue("release 清单模板必须能被客户端解析", manifest != null)
            assertEquals(1, manifest!!.schemaVersion)
            assertEquals(12, manifest.versionCode)
            assertEquals("1.2.3", manifest.versionName)
            assertEquals(minSdk, manifest.minSdk)
            assertFalse(manifest.forceUpdate)
            assertEquals(expectedChangelog, manifest.changelog)
            assertEquals(apkUrl, manifest.apkUrl)
            assertEquals(mirrors, manifest.mirrors)
            assertEquals(12345678L, manifest.sizeBytes)
            assertEquals(sha256, manifest.sha256)
            assertEquals(listOf(apkUrl) + mirrors, manifest.candidateUrls)
        }

        assertManifestContract(AppUpdateManifestParser.parse(renderJson("[]")), "")

        val notes = listOf("修复播放稳定性问题", "优化启动速度")
        val notesJson = notes.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }
        assertManifestContract(
            AppUpdateManifestParser.parse(renderJson(notesJson)),
            notes.joinToString("\n"),
        )
    }
}
