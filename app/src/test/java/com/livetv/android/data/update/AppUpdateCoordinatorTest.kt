package com.livetv.android.data.update

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppUpdateCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val directExecutor = Executor { it.run() }

    private class InMemoryUpdatePrefs : AppUpdatePreferenceStore {
        var lastCheckMs: Long = 0L
        var ignoredVersion: Int = 0
        var autoCheckEnabled: Boolean = true
        override fun getLastUpdateCheckMs(): Long = lastCheckMs
        override fun setLastUpdateCheckMs(timestampMs: Long) { lastCheckMs = timestampMs }
        override fun getIgnoredUpdateVersionCode(): Int = ignoredVersion
        override fun setIgnoredUpdateVersionCode(versionCode: Int) { ignoredVersion = versionCode }
        override fun isAutoCheckUpdateEnabled(): Boolean = autoCheckEnabled
    }

    @Test
    fun `auto check switch off short-circuits before any http call and manual still fetches`() {
        val prefs = InMemoryUpdatePrefs().apply { autoCheckEnabled = false }
        val calls = AtomicInteger(0)
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult {
                calls.incrementAndGet()
                return ManifestFetchResult.Failed("network")
            }

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult = ApkDownloadResult.Failed("unused")
        }
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "updates"),
            httpClient = client,
            preferenceStore = prefs,
            manifestUrlProvider = { "https://example.com/update.json" },
            executor = directExecutor,
        )

        val autoStates = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.checkForUpdates(manual = false) { autoStates.add(it) }
        assertTrue("关闭自动检查时不得回调 UI 状态", autoStates.isEmpty())
        assertEquals("关闭自动检查时不得发起 HTTP 请求", 0, calls.get())
        assertEquals("关闭自动检查时不得写 last_update_check_ms", 0L, prefs.lastCheckMs)

        val manualStates = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.checkForUpdates(manual = true) { manualStates.add(it) }
        assertEquals("手动检查不受开关影响", 1, calls.get())
        assertTrue(manualStates.last() is AppUpdateCoordinator.State.Failed)
        assertTrue((manualStates.last() as AppUpdateCoordinator.State.Failed).manual)
    }

    @Test
    fun `debug build skips auto check without network while manual check still fetches`() {
        val prefs = InMemoryUpdatePrefs()
        val calls = AtomicInteger(0)
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult {
                calls.incrementAndGet()
                return ManifestFetchResult.Failed("network")
            }

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult = ApkDownloadResult.Failed("unused")
        }
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 2,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "updates_debug_gate"),
            httpClient = client,
            preferenceStore = prefs,
            manifestUrlProvider = { "https://example.com/update.json" },
            executor = directExecutor,
            isDebugBuild = true,
        )

        val autoStates = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.checkForUpdates(manual = false) { autoStates.add(it) }
        assertTrue("Debug 构建自动检查不得回调 UI 状态", autoStates.isEmpty())
        assertEquals("Debug 构建自动检查不得发起 HTTP 请求", 0, calls.get())
        assertEquals("Debug 构建自动检查不得写入上次检查时间", 0L, prefs.lastCheckMs)

        val manualStates = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.checkForUpdates(manual = true) { manualStates.add(it) }
        assertEquals("Debug 构建手动检查仍应请求更新清单", 1, calls.get())
        assertTrue(manualStates.last() is AppUpdateCoordinator.State.Failed)
        assertTrue((manualStates.last() as AppUpdateCoordinator.State.Failed).manual)
    }

    @Test
    fun `auto check attempts once per coordinator session while manual retry still works`() {
        val prefs = InMemoryUpdatePrefs()
        val calls = AtomicInteger(0)
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult {
                calls.incrementAndGet()
                return ManifestFetchResult.Failed("network")
            }

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult = ApkDownloadResult.Failed("unused")
        }
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "updates"),
            httpClient = client,
            preferenceStore = prefs,
            manifestUrlProvider = { "https://example.com/update.json" },
            executor = directExecutor,
        )

        coordinator.checkForUpdates(manual = false) {}
        coordinator.checkForUpdates(manual = false) {}
        assertEquals("同一协调器实例内自动检查失败后不重复发起", 1, calls.get())

        val manualStates = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.checkForUpdates(manual = true) { manualStates.add(it) }
        assertEquals("手动检查不受会话去重影响", 2, calls.get())
        assertTrue(manualStates.last() is AppUpdateCoordinator.State.Failed)
    }

    @Test
    fun `empty url skips network, check fetches manifest, and single-flight deduplicates`() {
        val prefs = InMemoryUpdatePrefs()
        val updatesDir = File(tempFolder.root, "updates")

        var url = ""
        val coordinatorNoUrl = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = updatesDir,
            httpClient = HttpUrlConnectionAppUpdateClient(),
            preferenceStore = prefs,
            manifestUrlProvider = { url },
            executor = directExecutor,
        )
        val statesNoUrl = mutableListOf<AppUpdateCoordinator.State>()
        coordinatorNoUrl.checkForUpdates(manual = false) { statesNoUrl.add(it) }
        assertTrue(statesNoUrl.isEmpty())

        val manualNoUrlStates = mutableListOf<AppUpdateCoordinator.State>()
        coordinatorNoUrl.checkForUpdates(manual = true) { manualNoUrlStates.add(it) }
        assertEquals(listOf(AppUpdateCoordinator.State.NotConfigured), manualNoUrlStates)

        // 动态读取 URL + single-flight 验证
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val blockingClient = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult {
                calls.incrementAndGet()
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                return ManifestFetchResult.Failed("timeout")
            }

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult = ApkDownloadResult.Failed("unused")
        }

        url = "https://example.com/update.json"
        val asyncCoordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = updatesDir,
            httpClient = blockingClient,
            preferenceStore = prefs,
            manifestUrlProvider = { url },
        )
        asyncCoordinator.checkForUpdates(manual = true) {}
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        asyncCoordinator.checkForUpdates(manual = true) {}
        release.countDown()
        Thread.sleep(80)
        assertEquals(1, calls.get())
    }

    @Test
    fun `primary failure or truncated stream falls back to mirror, reports progress, verifies sha256, and reuses cached apk`() {
        val payload = apkPayload(64 * 1024) { (it % 127).toByte() }
        val sha256 = sha256Hex(payload)
        val updatesDir = File(tempFolder.root, "updates")
        val prefs = InMemoryUpdatePrefs()

        val mirrorHits = AtomicInteger(0)
        val server = BinaryMockServer { path ->
            when (path) {
                "/primary.apk" -> BinaryResponse.Truncated(
                    code = 200,
                    declaredLength = payload.size.toLong(),
                    partialBody = payload.copyOfRange(0, 4096),
                )
                "/mirror.apk" -> {
                    mirrorHits.incrementAndGet()
                    BinaryResponse.Full(code = 200, body = payload)
                }
                else -> BinaryResponse.Full(code = 404, body = ByteArray(0))
            }
        }

        server.use { srv ->
            val manifest = AppUpdateManifest(
                schemaVersion = 1,
                versionCode = 2,
                versionName = "1.1.0",
                minSdk = 28,
                forceUpdate = false,
                changelog = "修复",
                apkUrl = "${srv.baseUrl}/primary.apk",
                mirrors = listOf("${srv.baseUrl}/mirror.apk"),
                sizeBytes = payload.size.toLong(),
                sha256 = sha256,
            )

            val coordinator = AppUpdateCoordinator(
                currentVersionCode = 1,
                deviceSdk = 30,
                updatesDir = updatesDir,
                httpClient = HttpUrlConnectionAppUpdateClient(),
                preferenceStore = prefs,
                manifestUrlProvider = { "" },
                executor = directExecutor,
            )

            val states = mutableListOf<AppUpdateCoordinator.State>()
            coordinator.startDownload(manifest) { states.add(it) }

            val ready = states.last() as AppUpdateCoordinator.State.ReadyToInstall
            assertEquals(payload.size.toLong(), ready.apkFile.length())
            assertFalse(File(updatesDir, "update-2.apk.tmp").exists())
            assertTrue(states.any { it is AppUpdateCoordinator.State.Downloading && it.progressPercent == 100 })
            assertEquals(1, mirrorHits.get())

            // 再次下载同版本应零网络复用本地包
            val reuseStates = mutableListOf<AppUpdateCoordinator.State>()
            coordinator.startDownload(manifest) { reuseStates.add(it) }
            assertEquals(1, reuseStates.size)
            assertTrue(reuseStates[0] is AppUpdateCoordinator.State.ReadyToInstall)
            assertEquals(1, mirrorHits.get())
        }
    }

    @Test
    fun `sha256 mismatch cleans tmp file and reports failure`() {
        val payload = "corrupted-apk-bytes".toByteArray(StandardCharsets.UTF_8).withApkMagic()
        val wrongSha = "b".repeat(64)
        val updatesDir = File(tempFolder.root, "updates")

        BinaryMockServer { _ -> BinaryResponse.Full(200, payload) }.use { srv ->
            val manifest = AppUpdateManifest(
                schemaVersion = 1,
                versionCode = 3,
                versionName = "1.2.0",
                minSdk = 28,
                forceUpdate = false,
                changelog = "",
                apkUrl = "${srv.baseUrl}/bad.apk",
                mirrors = emptyList(),
                sizeBytes = payload.size.toLong(),
                sha256 = wrongSha,
            )
            val coordinator = AppUpdateCoordinator(
                currentVersionCode = 1,
                deviceSdk = 30,
                updatesDir = updatesDir,
                httpClient = HttpUrlConnectionAppUpdateClient(),
                preferenceStore = InMemoryUpdatePrefs(),
                manifestUrlProvider = { "" },
                executor = directExecutor,
            )
            val states = mutableListOf<AppUpdateCoordinator.State>()
            coordinator.startDownload(manifest) { states.add(it) }
        assertTrue(states.last() is AppUpdateCoordinator.State.Failed)
            assertFalse(File(updatesDir, "update-3.apk.tmp").exists())
            assertFalse(File(updatesDir, "update-3.apk").exists())
        }
    }

    @Test
    fun `primary 500 falls back to mirror and sizeBytes mismatch cleans tmp`() {
        val payload = apkPayload(16 * 1024) { 7 }
        val sha = sha256Hex(payload)
        val updatesDir = File(tempFolder.root, "fallback_500")

        BinaryMockServer { path ->
            when (path) {
                "/p500.apk" -> BinaryResponse.Full(500, "err".toByteArray())
                "/m200.apk" -> BinaryResponse.Full(200, payload)
                "/wrong_size.apk" -> BinaryResponse.Full(200, payload.copyOfRange(0, 1024))
                else -> BinaryResponse.Full(404, ByteArray(0))
            }
        }.use { srv ->
            val coordinator = AppUpdateCoordinator(
                currentVersionCode = 1,
                deviceSdk = 30,
                updatesDir = updatesDir,
                httpClient = HttpUrlConnectionAppUpdateClient(),
                preferenceStore = InMemoryUpdatePrefs(),
                manifestUrlProvider = { "" },
                executor = directExecutor,
            )

            // 主链 500 -> 镜像成功
            val okManifest = AppUpdateManifest(
                schemaVersion = 1,
                versionCode = 5,
                versionName = "1.4.0",
                minSdk = 28,
                forceUpdate = false,
                changelog = "",
                apkUrl = "${srv.baseUrl}/p500.apk",
                mirrors = listOf("${srv.baseUrl}/m200.apk"),
                sizeBytes = payload.size.toLong(),
                sha256 = sha,
            )
            val okStates = mutableListOf<AppUpdateCoordinator.State>()
            coordinator.startDownload(okManifest) { okStates.add(it) }
            assertTrue(okStates.last() is AppUpdateCoordinator.State.ReadyToInstall)

            // 大小与 sizeBytes 不符 -> 删脏 .tmp 并失败
            val badSizeManifest = okManifest.copy(
                versionCode = 6,
                apkUrl = "${srv.baseUrl}/wrong_size.apk",
                mirrors = emptyList(),
            )
            val badStates = mutableListOf<AppUpdateCoordinator.State>()
            coordinator.startDownload(badSizeManifest) { badStates.add(it) }
            assertTrue(badStates.last() is AppUpdateCoordinator.State.Failed)
            assertFalse(File(updatesDir, "update-6.apk.tmp").exists())
        }
    }

    @Test
    fun `blocks https to http protocol downgrade and respects 24h auto check cooldown`() {
        val client = HttpUrlConnectionAppUpdateClient()
        // https -> http 降级拦截（即使目标是 127.0.0.1 也必须拦截）
        assertEquals(null, client.parseAllowedUrl("http://127.0.0.1:8080/a.apk", previousProtocol = "https"))
        assertEquals(null, client.parseAllowedUrl("http://example.com/a.apk", previousProtocol = "https"))
        assertTrue(client.parseAllowedUrl("https://cdn.example.com/a.apk", previousProtocol = "https") != null)

        // 200 OK 清单检查 + 24h 冷却跳过第二次自动检查
        val sha = "c".repeat(64)
        val manifestJson = """
            {"schemaVersion":1,"versionCode":2,"versionName":"1.1.0","minSdk":28,"apkUrl":"https://cdn.example.com/a.apk","sizeBytes":100,"sha256":"$sha"}
        """.trimIndent()
        val hits = AtomicInteger(0)
        BinaryMockServer { _ ->
            hits.incrementAndGet()
            BinaryResponse.Full(200, manifestJson.toByteArray())
        }.use { srv ->
            var fakeNow = 50_000L
            val prefs = InMemoryUpdatePrefs()
            val coordinator = AppUpdateCoordinator(
                currentVersionCode = 1,
                deviceSdk = 30,
                updatesDir = File(tempFolder.root, "cooldown"),
                httpClient = client,
                preferenceStore = prefs,
                manifestUrlProvider = { "${srv.baseUrl}/update.json" },
                nowMs = { fakeNow },
                executor = directExecutor,
            )
            val states1 = mutableListOf<AppUpdateCoordinator.State>()
            coordinator.checkForUpdates(manual = false) { states1.add(it) }
            assertTrue(states1.last() is AppUpdateCoordinator.State.Available)
            assertEquals(1, hits.get())

            // 1 小时后再次自动检查应被 24h 冷却跳过
            fakeNow += 3_600_000L
            val states2 = mutableListOf<AppUpdateCoordinator.State>()
            coordinator.checkForUpdates(manual = false) { states2.add(it) }
            assertTrue(states2.isEmpty())
            assertEquals(1, hits.get())
        }
    }

    @Test
    fun `cancelDownload aborts stream and deletes tmp file`() {
        val payload = apkPayload(128 * 1024) { 1 }
        val sha = sha256Hex(payload)
        val updatesDir = File(tempFolder.root, "updates")

        val started = CountDownLatch(1)
        val server = BinaryMockServer { _ ->
            started.countDown()
            BinaryResponse.SlowTrickle(totalSize = payload.size.toLong(), chunk = apkPayload(1024) { 1 })
        }
        server.use { srv ->
            val manifest = AppUpdateManifest(
                schemaVersion = 1,
                versionCode = 4,
                versionName = "1.3.0",
                minSdk = 28,
                forceUpdate = false,
                changelog = "",
                apkUrl = "${srv.baseUrl}/slow.apk",
                mirrors = emptyList(),
                sizeBytes = payload.size.toLong(),
                sha256 = sha,
            )
            val coordinator = AppUpdateCoordinator(
                currentVersionCode = 1,
                deviceSdk = 30,
                updatesDir = updatesDir,
                httpClient = HttpUrlConnectionAppUpdateClient(),
                preferenceStore = InMemoryUpdatePrefs(),
                manifestUrlProvider = { "" },
            )
            val done = CountDownLatch(1)
            var lastState: AppUpdateCoordinator.State? = null
            coordinator.startDownload(manifest) { state ->
                lastState = state
                if (state is AppUpdateCoordinator.State.Idle || state is AppUpdateCoordinator.State.Failed) {
                    done.countDown()
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            Thread.sleep(60)
            coordinator.cancelDownload()
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertTrue(lastState is AppUpdateCoordinator.State.Idle)
            assertFalse(File(updatesDir, "update-4.apk.tmp").exists())
        }
    }

    @Test
    fun `redirects within 3 hops succeed, over 3 hops fail, and cleanupOldFiles removes obsolete packages`() {
        val client = HttpUrlConnectionAppUpdateClient(
            manifestConnectTimeoutMs = 1000,
            manifestReadTimeoutMs = 1000,
            maxRedirects = 3,
        )

        val hops = AtomicInteger(0)
        BinaryMockServer { _ ->
            val n = hops.incrementAndGet()
            if (n <= 2) {
                BinaryResponse.Redirect(302, "/step$n")
            } else {
                BinaryResponse.Full(200, """{"ok":true}""".toByteArray())
            }
        }.use { srv ->
            val ok = client.fetchManifest("${srv.baseUrl}/start")
            assertTrue(ok is ManifestFetchResult.Success)
        }

        BinaryMockServer { _ -> BinaryResponse.Redirect(302, "/loop") }.use { srv ->
            val tooMany = client.fetchManifest("${srv.baseUrl}/loop")
            assertTrue(tooMany is ManifestFetchResult.Failed)
        }

        // 旧包清理测试
        val updatesDir = File(tempFolder.root, "cleanup").apply { mkdirs() }
        val oldApk = File(updatesDir, "update-1.apk").apply { writeText("old") }
        val currentApk = File(updatesDir, "update-2.apk").apply { writeText("cur") }
        val newerApk = File(updatesDir, "update-3.apk").apply { writeText("new") }
        val orphanTmp = File(updatesDir, "update-3.apk.tmp").apply { writeText("tmp") }

        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 2,
            deviceSdk = 30,
            updatesDir = updatesDir,
            httpClient = client,
            preferenceStore = InMemoryUpdatePrefs(),
            manifestUrlProvider = { "" },
            executor = directExecutor,
        )
        coordinator.cleanupOldFiles()

        assertFalse(oldApk.exists())
        assertFalse(currentApk.exists())
        assertFalse(orphanTmp.exists())
        assertTrue(newerApk.exists())
    }

    @Test
    fun `manifest 500 and html fake 200 fall through to the next candidate`() {
        val sha = "c".repeat(64)
        val validJson = """
            {"schemaVersion":1,"versionCode":2,"versionName":"1.1.0","minSdk":28,"apkUrl":"https://cdn.example.com/a.apk","sizeBytes":100,"sha256":"$sha"}
        """.trimIndent()
        val attempts = AtomicInteger(0)
        val requestedUrls = mutableListOf<String>()
        val scriptedClient = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult {
                requestedUrls.add(url)
                return when (attempts.incrementAndGet()) {
                    1 -> ManifestFetchResult.Failed("http 500")
                    2 -> ManifestFetchResult.Success("<!DOCTYPE html><html>error</html>")
                    else -> ManifestFetchResult.Success(validJson)
                }
            }

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult = ApkDownloadResult.Failed("unused")
        }

        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "manifest_fallback"),
            httpClient = scriptedClient,
            preferenceStore = InMemoryUpdatePrefs(),
            manifestUrlProvider = { ReleaseMirrorPolicy.PRIMARY_MANIFEST_URL },
            executor = directExecutor,
        )

        val states = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.checkForUpdates(manual = true) { states.add(it) }

        assertEquals(3, attempts.get())
        assertEquals(
            ReleaseMirrorPolicy.buildManifestCandidateUrls(ReleaseMirrorPolicy.PRIMARY_MANIFEST_URL)
                .take(3),
            requestedUrls,
        )
        assertTrue(states.last() is AppUpdateCoordinator.State.Available)
    }

    @Test
    fun `html and non-zip apk sources are skipped before a verified mirror succeeds`() {
        val payload = apkPayload(16 * 1024) { 9 }
        val sha = sha256Hex(payload)
        val attempts = AtomicInteger(0)

        BinaryMockServer { path ->
            when (path) {
                "/html.apk" -> BinaryResponse.Full(
                    code = 200,
                    body = "<!DOCTYPE html><html>404</html>".toByteArray(StandardCharsets.UTF_8),
                    contentType = "text/html; charset=utf-8",
                )
                "/nonzip.apk" -> BinaryResponse.Full(
                    code = 200,
                    body = ByteArray(payload.size) { 3 },
                    contentType = "application/octet-stream",
                )
                "/good.apk" -> {
                    attempts.incrementAndGet()
                    BinaryResponse.Full(code = 200, body = payload, contentType = "application/vnd.android.package-archive")
                }
                else -> BinaryResponse.Full(code = 404, body = ByteArray(0))
            }
        }.use { srv ->
            val manifest = AppUpdateManifest(
                schemaVersion = 1,
                versionCode = 7,
                versionName = "1.5.0",
                minSdk = 28,
                forceUpdate = false,
                changelog = "",
                apkUrl = "${srv.baseUrl}/html.apk",
                mirrors = listOf("${srv.baseUrl}/nonzip.apk", "${srv.baseUrl}/good.apk"),
                sizeBytes = payload.size.toLong(),
                sha256 = sha,
            )
            val coordinator = AppUpdateCoordinator(
                currentVersionCode = 1,
                deviceSdk = 30,
                updatesDir = File(tempFolder.root, "apk_fallback"),
                httpClient = HttpUrlConnectionAppUpdateClient(),
                preferenceStore = InMemoryUpdatePrefs(),
                manifestUrlProvider = { "" },
                executor = directExecutor,
            )

            val states = mutableListOf<AppUpdateCoordinator.State>()
            coordinator.startDownload(manifest) { states.add(it) }

            assertTrue(states.last() is AppUpdateCoordinator.State.ReadyToInstall)
            assertEquals(1, attempts.get())
            val ready = states.last() as AppUpdateCoordinator.State.ReadyToInstall
            assertEquals(sha, sha256Hex(ready.apkFile.readBytes()))
        }
    }

    @Test
    fun `cancelled download stops immediately without trying the next mirror`() {
        val requestedUrls = mutableListOf<String>()
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult = ManifestFetchResult.Failed("unused")

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult {
                requestedUrls.add(url)
                cancelSignal.set(true)
                return ApkDownloadResult.Cancelled
            }
        }
        val canonical = "https://github.com/arbaleast/livetv/releases/download/v1/livetv.apk"
        val manifest = AppUpdateManifest(
            schemaVersion = 1,
            versionCode = 8,
            versionName = "1.6.0",
            minSdk = 28,
            forceUpdate = false,
            changelog = "",
            apkUrl = canonical,
            mirrors = listOf("https://mirror.example.com/livetv.apk"),
            sizeBytes = 100L,
            sha256 = "d".repeat(64),
        )
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "cancel_no_switch"),
            httpClient = client,
            preferenceStore = InMemoryUpdatePrefs(),
            manifestUrlProvider = { "" },
            executor = directExecutor,
        )

        val states = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.startDownload(manifest) { states.add(it) }

        assertEquals(1, requestedUrls.size)
        assertEquals("https://mirror.example.com/livetv.apk", requestedUrls.first())
        assertTrue(states.last() is AppUpdateCoordinator.State.Idle)
    }

    @Test
    fun `state flow retains the current download state for late subscribers`() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val idleSeen = CountDownLatch(1)
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult = ManifestFetchResult.Failed("unused")

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult {
                onProgress(1024L, expectedSizeBytes)
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                return ApkDownloadResult.Cancelled
            }
        }
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "stateflow"),
            httpClient = client,
            preferenceStore = InMemoryUpdatePrefs(),
            manifestUrlProvider = { "" },
            executor = executor,
        )
        val manifest = AppUpdateManifest(
            schemaVersion = 1,
            versionCode = 9,
            versionName = "1.9.0",
            minSdk = 28,
            forceUpdate = false,
            changelog = "",
            apkUrl = "https://github.com/arbaleast/livetv/releases/download/v1/livetv.apk",
            mirrors = emptyList(),
            sizeBytes = 4096L,
            sha256 = "e".repeat(64),
        )
        val earlyStates = CopyOnWriteArrayList<AppUpdateCoordinator.State>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val earlyJob = scope.launch {
            coordinator.state.collect { earlyStates.add(it) }
        }
        try {
            coordinator.startDownload(manifest) { state ->
                if (state is AppUpdateCoordinator.State.Idle) idleSeen.countDown()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(coordinator.state.value is AppUpdateCoordinator.State.Downloading)
            assertTrue(earlyStates.any { it is AppUpdateCoordinator.State.Downloading })

            val lateStates = mutableListOf<AppUpdateCoordinator.State>()
            val lateJob = scope.launch {
                coordinator.state.collect { lateStates.add(it) }
            }
            assertEquals(1, lateStates.size)
            val replayed = lateStates.single()
            assertTrue(replayed is AppUpdateCoordinator.State.Downloading)
            assertEquals(1024L, (replayed as AppUpdateCoordinator.State.Downloading).downloadedBytes)
            lateJob.cancel()

            release.countDown()
            assertTrue(idleSeen.await(2, TimeUnit.SECONDS))
            assertTrue(coordinator.state.value is AppUpdateCoordinator.State.Idle)
        } finally {
            release.countDown()
            earlyJob.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun `available state probes a verified cached apk and rejects a corrupt package`() {
        val payload = apkPayload(4096) { 5 }
        val sha = sha256Hex(payload)
        val manifestJson = """
            {"schemaVersion":1,"versionCode":9,"versionName":"1.9.0","minSdk":28,
             "apkUrl":"https://cdn.example.com/a.apk","sizeBytes":${payload.size},"sha256":"$sha"}
        """.trimIndent()
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult =
                ManifestFetchResult.Success(manifestJson)

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult = ApkDownloadResult.Failed("unused")
        }
        val updatesDir = File(tempFolder.root, "cache_probe").apply { mkdirs() }
        val cached = File(updatesDir, "update-9.apk").apply { writeBytes(payload) }
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = updatesDir,
            httpClient = client,
            preferenceStore = InMemoryUpdatePrefs(),
            manifestUrlProvider = { "https://example.com/update.json" },
            executor = directExecutor,
        )

        val hitStates = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.checkForUpdates(manual = true) { hitStates.add(it) }
        val hit = hitStates.last() as AppUpdateCoordinator.State.Available
        assertEquals(cached.absolutePath, hit.cachedApkFile?.absolutePath)

        cached.writeBytes(ByteArray(16) { 1 })
        val missStates = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.checkForUpdates(manual = true) { missStates.add(it) }
        val miss = missStates.last() as AppUpdateCoordinator.State.Available
        assertNull(miss.cachedApkFile)
    }

    @Test
    fun `downloading state carries smoothed speed from progress samples`() {
        var clockMs = 0L
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult = ManifestFetchResult.Failed("unused")

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult {
                onProgress(100_000L, expectedSizeBytes)
                clockMs = 500L
                onProgress(600_000L, expectedSizeBytes)
                clockMs = 1_000L
                onProgress(1_000_000L, expectedSizeBytes)
                return ApkDownloadResult.Cancelled
            }
        }
        val manifest = AppUpdateManifest(
            schemaVersion = 1,
            versionCode = 10,
            versionName = "1.10.0",
            minSdk = 28,
            forceUpdate = false,
            changelog = "",
            apkUrl = "https://github.com/arbaleast/livetv/releases/download/v1/livetv.apk",
            mirrors = emptyList(),
            sizeBytes = 1_000_000L,
            sha256 = "f".repeat(64),
        )
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "speed"),
            httpClient = client,
            preferenceStore = InMemoryUpdatePrefs(),
            manifestUrlProvider = { "" },
            executor = directExecutor,
            elapsedRealtimeMs = { clockMs },
        )

        val states = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.startDownload(manifest) { states.add(it) }
        val downloading = states.filterIsInstance<AppUpdateCoordinator.State.Downloading>()
        assertEquals(
            1_000_000L,
            downloading.first { it.downloadedBytes == 600_000L }.speedBytesPerSec,
        )
        assertEquals(
            900_000L,
            downloading.first { it.downloadedBytes == 1_000_000L }.speedBytesPerSec,
        )
    }

    @Test
    fun `cancelDownload invokes the active connection interrupt hook`() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val idleSeen = CountDownLatch(1)
        val cancelCalls = AtomicInteger(0)
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult = ManifestFetchResult.Failed("unused")

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult {
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                return if (cancelSignal.get()) {
                    ApkDownloadResult.Cancelled
                } else {
                    ApkDownloadResult.Failed("timeout")
                }
            }

            override fun cancelActiveDownload() {
                cancelCalls.incrementAndGet()
                release.countDown()
            }
        }
        val updatesDir = File(tempFolder.root, "cancel_hook")
        val manifest = AppUpdateManifest(
            schemaVersion = 1,
            versionCode = 11,
            versionName = "1.11.0",
            minSdk = 28,
            forceUpdate = false,
            changelog = "",
            apkUrl = "https://github.com/arbaleast/livetv/releases/download/v1/livetv.apk",
            mirrors = emptyList(),
            sizeBytes = 4096L,
            sha256 = "a".repeat(64),
        )
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = updatesDir,
            httpClient = client,
            preferenceStore = InMemoryUpdatePrefs(),
            manifestUrlProvider = { "" },
            executor = executor,
        )
        try {
            coordinator.startDownload(manifest) { state ->
                if (state is AppUpdateCoordinator.State.Idle) idleSeen.countDown()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            coordinator.cancelDownload()
            assertEquals(1, cancelCalls.get())
            assertTrue(idleSeen.await(2, TimeUnit.SECONDS))
            assertFalse(File(updatesDir, "update-11.apk.tmp").exists())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `failed states carry structured failure kinds`() {
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult = ManifestFetchResult.Failed("unused")

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult = ApkDownloadResult.Failed("sha256 mismatch")
        }
        val manifest = AppUpdateManifest(
            schemaVersion = 1,
            versionCode = 12,
            versionName = "1.12.0",
            minSdk = 28,
            forceUpdate = false,
            changelog = "",
            apkUrl = "https://github.com/arbaleast/livetv/releases/download/v1/livetv.apk",
            mirrors = emptyList(),
            sizeBytes = 4096L,
            sha256 = "b".repeat(64),
        )
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "failure_kind"),
            httpClient = client,
            preferenceStore = InMemoryUpdatePrefs(),
            manifestUrlProvider = { "" },
            executor = directExecutor,
        )

        val states = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.startDownload(manifest) { states.add(it) }
        val failed = states.last() as AppUpdateCoordinator.State.Failed
        assertEquals(AppUpdateCoordinator.FailureKind.PACKAGE_INTEGRITY, failed.kind)
        assertTrue(failed.manual)
        assertEquals(
            AppUpdateCoordinator.FailureKind.STORAGE,
            AppUpdateCoordinator.FailureKind.classify("cannot create updates dir"),
        )
        assertEquals(
            AppUpdateCoordinator.FailureKind.NETWORK_OR_MIRROR,
            AppUpdateCoordinator.FailureKind.classify("http 503"),
        )
        assertEquals(
            AppUpdateCoordinator.FailureKind.UNKNOWN,
            AppUpdateCoordinator.FailureKind.classify("unexpected"),
        )
    }

    @Test
    fun `clearCache deletes cached apk resets state to idle and forces redownload`() {
        val payload = apkPayload(16 * 1024) { 5 }
        val downloads = AtomicInteger(0)
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult =
                ManifestFetchResult.Failed("unused")

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult {
                downloads.incrementAndGet()
                destTmpFile.parentFile?.mkdirs()
                destTmpFile.writeBytes(payload)
                return ApkDownloadResult.Success
            }
        }
        val updatesDir = File(tempFolder.root, "clear_cache_ready")
        val manifest = AppUpdateManifest(
            schemaVersion = 1,
            versionCode = 21,
            versionName = "1.21.0",
            minSdk = 28,
            forceUpdate = false,
            changelog = "",
            apkUrl = "https://github.com/arbaleast/livetv/releases/download/v1/livetv.apk",
            mirrors = emptyList(),
            sizeBytes = payload.size.toLong(),
            sha256 = sha256Hex(payload),
        )
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = updatesDir,
            httpClient = client,
            preferenceStore = InMemoryUpdatePrefs(),
            manifestUrlProvider = { "" },
            executor = directExecutor,
        )

        val states = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.startDownload(manifest) { states.add(it) }
        assertTrue(states.last() is AppUpdateCoordinator.State.ReadyToInstall)
        val apk = File(updatesDir, "update-21.apk")
        assertTrue(apk.isFile)

        coordinator.clearCache()

        assertFalse("clearCache 必须删除已下载 APK", apk.exists())
        assertEquals(AppUpdateCoordinator.State.Idle, coordinator.state.value)
        assertEquals(1, downloads.get())

        val redownloadStates = mutableListOf<AppUpdateCoordinator.State>()
        coordinator.startDownload(manifest) { redownloadStates.add(it) }
        assertEquals("缓存删除后不得复用已删 APK，必须重新下载", 2, downloads.get())
        assertTrue(redownloadStates.last() is AppUpdateCoordinator.State.ReadyToInstall)
        assertTrue(apk.isFile)
    }

    @Test
    fun `clearCache during in-flight download blocks stale rename and state publish`() {
        val payload = apkPayload(16 * 1024) { 6 }
        val updatesDir = File(tempFolder.root, "clear_cache_race")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = object : AppUpdateHttpClient {
            override fun fetchManifest(url: String): ManifestFetchResult =
                ManifestFetchResult.Failed("unused")

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult {
                destTmpFile.parentFile?.mkdirs()
                destTmpFile.writeBytes(payload)
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                return ApkDownloadResult.Success
            }
        }
        val manifest = AppUpdateManifest(
            schemaVersion = 1,
            versionCode = 22,
            versionName = "1.22.0",
            minSdk = 28,
            forceUpdate = false,
            changelog = "",
            apkUrl = "https://github.com/arbaleast/livetv/releases/download/v1/livetv.apk",
            mirrors = emptyList(),
            sizeBytes = payload.size.toLong(),
            sha256 = sha256Hex(payload),
        )
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "clear-cache-race").apply { isDaemon = true }
        }
        try {
            val coordinator = AppUpdateCoordinator(
                currentVersionCode = 1,
                deviceSdk = 30,
                updatesDir = updatesDir,
                httpClient = client,
                preferenceStore = InMemoryUpdatePrefs(),
                manifestUrlProvider = { "" },
                executor = executor,
            )
            val states = CopyOnWriteArrayList<AppUpdateCoordinator.State>()
            coordinator.startDownload(manifest) { states.add(it) }
            assertTrue(started.await(2, TimeUnit.SECONDS))

            coordinator.clearCache()
            release.countDown()
            val taskDrained = CountDownLatch(1)
            executor.execute { taskDrained.countDown() }
            assertTrue(taskDrained.await(5, TimeUnit.SECONDS))

            assertFalse(File(updatesDir, "update-22.apk").exists())
            assertFalse(File(updatesDir, "update-22.apk.tmp").exists())
            assertEquals(AppUpdateCoordinator.State.Idle, coordinator.state.value)
            assertFalse(states.any { it is AppUpdateCoordinator.State.ReadyToInstall })
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun apkPayload(size: Int, fill: (Int) -> Byte): ByteArray =
        ByteArray(size) { index ->
            when (index) {
                0 -> 0x50.toByte()
                1 -> 0x4B.toByte()
                2 -> 0x03.toByte()
                3 -> 0x04.toByte()
                else -> fill(index)
            }
        }

    private fun ByteArray.withApkMagic(): ByteArray {
        val copy = copyOf()
        if (copy.size >= 4) {
            copy[0] = 0x50.toByte()
            copy[1] = 0x4B.toByte()
            copy[2] = 0x03.toByte()
            copy[3] = 0x04.toByte()
        }
        return copy
    }

    private sealed interface BinaryResponse {
        data class Full(
            val code: Int,
            val body: ByteArray,
            val contentType: String? = null,
        ) : BinaryResponse
        data class Truncated(val code: Int, val declaredLength: Long, val partialBody: ByteArray) : BinaryResponse
        data class Redirect(val code: Int, val location: String) : BinaryResponse
        data class SlowTrickle(val totalSize: Long, val chunk: ByteArray) : BinaryResponse
    }

    private class BinaryMockServer(
        private val responder: (path: String) -> BinaryResponse,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val baseUrl: String get() = "http://127.0.0.1:${serverSocket.localPort}"

        private val acceptor = Thread {
            while (!serverSocket.isClosed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: IOException) {
                    break
                }
                Thread { serve(socket) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }

        init {
            acceptor.start()
        }

        private fun serve(socket: Socket) {
            try {
                socket.use { s ->
                    val reader = s.getInputStream().bufferedReader(StandardCharsets.ISO_8859_1)
                    val reqLine = reader.readLine() ?: return
                    val path = reqLine.split(' ').getOrNull(1).orEmpty()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = s.getOutputStream()
                    when (val resp = responder(path)) {
                        is BinaryResponse.Full -> {
                            val contentTypeHeader = resp.contentType?.let { "Content-Type: $it\r\n" }.orEmpty()
                            val head = "HTTP/1.1 ${resp.code} OK\r\n$contentTypeHeader" +
                                "Content-Length: ${resp.body.size}\r\nConnection: close\r\n\r\n"
                            out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                            out.write(resp.body)
                            out.flush()
                        }
                        is BinaryResponse.Truncated -> {
                            val head = "HTTP/1.1 ${resp.code} OK\r\nContent-Length: ${resp.declaredLength}\r\nConnection: close\r\n\r\n"
                            out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                            out.write(resp.partialBody)
                            out.flush()
                        }
                        is BinaryResponse.Redirect -> {
                            val head = "HTTP/1.1 ${resp.code} Found\r\nLocation: ${resp.location}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                            out.flush()
                        }
                        is BinaryResponse.SlowTrickle -> {
                            val head = "HTTP/1.1 200 OK\r\nContent-Length: ${resp.totalSize}\r\nConnection: close\r\n\r\n"
                            out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                            var sent = 0L
                            while (sent < resp.totalSize) {
                                out.write(resp.chunk)
                                out.flush()
                                sent += resp.chunk.size
                                Thread.sleep(50)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
        }
    }
}
