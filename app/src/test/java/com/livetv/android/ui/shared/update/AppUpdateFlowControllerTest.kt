package com.livetv.android.ui.shared.update

import com.livetv.android.data.update.ApkDownloadResult
import com.livetv.android.data.update.AppUpdateCoordinator
import com.livetv.android.data.update.AppUpdateHttpClient
import com.livetv.android.data.update.AppUpdateManifest
import com.livetv.android.data.update.AppUpdateManifestParser
import com.livetv.android.data.update.AppUpdatePreferenceStore
import com.livetv.android.data.update.ManifestFetchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AppUpdateFlowControllerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val directExecutor = Executor { it.run() }
    private val validSha = "a".repeat(64)
    private val manifestJson = """
        {
          "schemaVersion": 1,
          "versionCode": 5,
          "versionName": "1.2.0",
          "minSdk": 28,
          "forceUpdate": false,
          "changelog": "修复若干问题",
          "apkUrl": "https://cdn.example.com/app.apk",
          "sizeBytes": 1024,
          "sha256": "$validSha"
        }
    """.trimIndent()

    private class CountingClient(private val result: ManifestFetchResult) : AppUpdateHttpClient {
        var calls = 0
        var downloadCalls = 0
        override fun fetchManifest(url: String): ManifestFetchResult {
            calls++
            return result
        }

        override fun downloadApk(
            url: String,
            destTmpFile: File,
            expectedSizeBytes: Long,
            expectedSha256: String,
            cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
            onProgress: (Long, Long) -> Unit,
        ): ApkDownloadResult {
            downloadCalls++
            return ApkDownloadResult.Failed("unused")
        }
    }

    private class FakePrefs(var enabled: Boolean = true) : AppUpdatePreferenceStore {
        var lastCheckMs = 0L
        var ignoredVersion = 0
        override fun getLastUpdateCheckMs(): Long = lastCheckMs
        override fun setLastUpdateCheckMs(timestampMs: Long) { lastCheckMs = timestampMs }
        override fun getIgnoredUpdateVersionCode(): Int = ignoredVersion
        override fun setIgnoredUpdateVersionCode(versionCode: Int) { ignoredVersion = versionCode }
        override fun isAutoCheckUpdateEnabled(): Boolean = enabled
    }

    private class FakeGateway : AppUpdateInstallGateway {
        var installResult = AppUpdateInstallResult.LAUNCHED_INSTALLER
        var canInstall = false
        var installCalls = 0
        var requestCalls = 0
        override fun resolvePendingApk(path: String?): File? = path?.let { File(it) }
        override fun canRequestPackageInstalls(): Boolean = canInstall
        override fun installApk(apkFile: File): Boolean {
            installCalls++
            return true
        }

        override fun installOrRequestPermission(apkFile: File): AppUpdateInstallResult {
            requestCalls++
            return installResult
        }
    }

    private fun coordinator(client: AppUpdateHttpClient, prefs: FakePrefs): AppUpdateCoordinator =
        AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "updates"),
            httpClient = client,
            preferenceStore = prefs,
            manifestUrlProvider = { "https://example.com/update.json" },
            executor = directExecutor,
        )

    @Test
    fun `policy keeps auto checks silent and manual checks explicit`() {
        val manifest = AppUpdateManifestParser.parse(manifestJson)
        assertNotNull(manifest)
        assertTrue(
            AppUpdateFlowPolicy.route(AppUpdateCoordinator.State.Available(manifest!!), false, "1.0") is
                AppUpdateUiEffect.ShowDialog,
        )
        assertEquals(
            AppUpdateUiEffect.None,
            AppUpdateFlowPolicy.route(AppUpdateCoordinator.State.UpToDate, false, "1.0"),
        )
        assertEquals(
            AppUpdateUiEffect.None,
            AppUpdateFlowPolicy.route(AppUpdateCoordinator.State.Failed("boom", false), false, "1.0"),
        )
        assertEquals(
            AppUpdateUiEffect.Toast(AppUpdateToast.Checking),
            AppUpdateFlowPolicy.route(AppUpdateCoordinator.State.Checking, true, "1.0"),
        )
        assertEquals(
            AppUpdateUiEffect.Toast(AppUpdateToast.UpToDate("1.0")),
            AppUpdateFlowPolicy.route(AppUpdateCoordinator.State.UpToDate, true, "1.0"),
        )
        assertEquals(
            AppUpdateUiEffect.Toast(AppUpdateToast.NotConfigured),
            AppUpdateFlowPolicy.route(AppUpdateCoordinator.State.NotConfigured, true, "1.0"),
        )
        assertEquals(
            AppUpdateUiEffect.Toast(AppUpdateToast.CheckFailed("boom")),
            AppUpdateFlowPolicy.route(AppUpdateCoordinator.State.Failed("boom", true), true, "1.0"),
        )
    }

    @Test
    fun `auto check with switch off makes zero requests and shows nothing`() {
        val client = CountingClient(ManifestFetchResult.Failed("network"))
        val prefs = FakePrefs(enabled = false)
        val toasts = mutableListOf<AppUpdateToast>()
        var dialogs = 0
        val controller = AppUpdateFlowController(
            coordinator = coordinator(client, prefs),
            currentVersionName = "1.0",
            installGateway = FakeGateway(),
            showDialog = { _, _, _ -> dialogs++ },
            dismissDialog = {},
            showToast = { toasts += it },
        )

        controller.checkAutoIfNeeded()

        assertEquals(0, client.calls)
        assertEquals(0, dialogs)
        assertTrue(toasts.isEmpty())
    }

    @Test
    fun `manual check still fetches when switch is off`() {
        val client = CountingClient(ManifestFetchResult.Success(manifestJson))
        val prefs = FakePrefs(enabled = false)
        val toasts = mutableListOf<AppUpdateToast>()
        var shownManifest = 0
        val controller = AppUpdateFlowController(
            coordinator = coordinator(client, prefs),
            currentVersionName = "1.0",
            installGateway = FakeGateway(),
            showDialog = { manifest, _, _ ->
                shownManifest++
                assertEquals("1.2.0", manifest.versionName)
            },
            dismissDialog = {},
            showToast = { toasts += it },
        )

        controller.checkManual()

        assertEquals(1, client.calls)
        assertEquals(1, shownManifest)
        assertTrue(toasts.any { it == AppUpdateToast.Checking })
    }

    @Test
    fun `automatic failed check stays silent and manual failure toast`() {
        val client = CountingClient(ManifestFetchResult.Failed("network"))
        val prefs = FakePrefs(enabled = true)
        val toasts = mutableListOf<AppUpdateToast>()
        var dialogs = 0
        val controller = AppUpdateFlowController(
            coordinator = coordinator(client, prefs),
            currentVersionName = "1.0",
            installGateway = FakeGateway(),
            showDialog = { _, _, _ -> dialogs++ },
            dismissDialog = {},
            showToast = { toasts += it },
        )

        controller.checkAutoIfNeeded()
        assertEquals(1, client.calls)
        assertEquals(0, dialogs)
        assertTrue("自动检查失败应静默", toasts.isEmpty())

        controller.checkManual()
        assertEquals(2, client.calls)
        assertTrue(toasts.any { it == AppUpdateToast.CheckFailed("network") })
    }

    @Test
    fun `ready to install requests permission then resumes install after returning`() {
        val client = CountingClient(ManifestFetchResult.Success(manifestJson))
        val prefs = FakePrefs()
        val gateway = FakeGateway()
        gateway.installResult = AppUpdateInstallResult.REQUESTED_PERMISSION
        val toasts = mutableListOf<AppUpdateToast>()
        var readyToInstall: ((File) -> Unit)? = null
        var dismissed = false
        val controller = AppUpdateFlowController(
            coordinator = coordinator(client, prefs),
            currentVersionName = "1.0",
            installGateway = gateway,
            showDialog = { _, onInstallReady, _ -> readyToInstall = onInstallReady },
            dismissDialog = { dismissed = true },
            showToast = { toasts += it },
        )

        controller.checkManual()
        val ready = readyToInstall
        assertNotNull("有更新时必须展示弹窗并注入就绪回调", ready)

        val apk = File(tempFolder.root, "livetv.apk")
        ready!!(apk)
        assertEquals(1, gateway.requestCalls)
        assertTrue(toasts.contains(AppUpdateToast.InstallPermissionRequired))

        gateway.canInstall = true
        gateway.installResult = AppUpdateInstallResult.LAUNCHED_INSTALLER
        controller.onHostResumed()
        assertEquals("从授权页返回后应自动续装", 2, gateway.requestCalls)
        assertNull("续装拉起后应清空待安装 APK", controller.pendingInstallApkPath())
        assertTrue(dismissed)

        controller.onHostDestroyed()
        assertTrue(dismissed)
        controller.checkManual()
        assertEquals("销毁后不再发起检查", 1, client.calls)
        assertNull(controller.pendingInstallApkPath())
    }

    @Test
    fun `reconnectIfActive opens dialog with background download state`() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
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
                onProgress(512L, expectedSizeBytes)
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                return ApkDownloadResult.Cancelled
            }
        }
        val manifest = AppUpdateManifest(
            schemaVersion = 1,
            versionCode = 5,
            versionName = "1.2.0",
            minSdk = 28,
            forceUpdate = false,
            changelog = "",
            apkUrl = "https://cdn.example.com/app.apk",
            mirrors = emptyList(),
            sizeBytes = 1024L,
            sha256 = validSha,
        )
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "reconnect"),
            httpClient = client,
            preferenceStore = FakePrefs(),
            manifestUrlProvider = { "" },
            executor = executor,
        )
        val shown = CopyOnWriteArrayList<AppUpdateManifest>()
        val rendered = CopyOnWriteArrayList<AppUpdateCoordinator.State>()
        val controller = AppUpdateFlowController(
            coordinator = coordinator,
            currentVersionName = "1.0",
            installGateway = FakeGateway(),
            showDialog = { manifestToShow, _, _ -> shown.add(manifestToShow) },
            dismissDialog = {},
            showToast = {},
            renderDialogState = { rendered.add(it) },
        )
        try {
            coordinator.startDownload(manifest) {}
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(controller.hasReconnectableUpdate())

            assertTrue(controller.reconnectIfActive())

            assertEquals(listOf(manifest), shown)
            assertTrue(rendered.last() is AppUpdateCoordinator.State.Downloading)
        } finally {
            release.countDown()
            executor.shutdownNow()
            controller.onHostDestroyed()
        }
    }

    @Test
    fun `cached package opens ready state and installs without download`() {
        val payload = ByteArray(1024) { (it % 127).toByte() }
        val sha = sha256Hex(payload)
        val json = """
            {"schemaVersion":1,"versionCode":5,"versionName":"1.2.0","minSdk":28,
             "forceUpdate":false,"changelog":"修复若干问题","apkUrl":"https://cdn.example.com/app.apk",
             "sizeBytes":${payload.size},"sha256":"$sha"}
        """.trimIndent()
        val client = CountingClient(ManifestFetchResult.Success(json))
        val updatesDir = File(tempFolder.root, "updates").apply { mkdirs() }
        val cached = File(updatesDir, "update-5.apk").apply { writeBytes(payload) }
        val gateway = FakeGateway()
        var readyToInstall: ((File) -> Unit)? = null
        val rendered = mutableListOf<AppUpdateCoordinator.State>()
        val controller = AppUpdateFlowController(
            coordinator = coordinator(client, FakePrefs()),
            currentVersionName = "1.0",
            installGateway = gateway,
            showDialog = { _, onInstallReady, _ -> readyToInstall = onInstallReady },
            dismissDialog = {},
            showToast = {},
            renderDialogState = { rendered.add(it) },
        )

        controller.checkManual()

        val available = rendered.last() as AppUpdateCoordinator.State.Available
        assertEquals(cached.absolutePath, available.cachedApkFile?.absolutePath)
        assertNotNull(readyToInstall)
        readyToInstall!!(cached)
        assertEquals(1, gateway.requestCalls)
        assertEquals(0, client.downloadCalls)
    }

    @Test
    fun `signature mismatch stays in dialog and is not reported as install failure`() {
        val client = CountingClient(ManifestFetchResult.Success(manifestJson))
        val gateway = FakeGateway().apply {
            installResult = AppUpdateInstallResult.SIGNATURE_MISMATCH
        }
        val toasts = mutableListOf<AppUpdateToast>()
        val mismatches = mutableListOf<File>()
        var readyToInstall: ((File) -> Unit)? = null
        var dismissed = false
        val controller = AppUpdateFlowController(
            coordinator = coordinator(client, FakePrefs()),
            currentVersionName = "1.0",
            installGateway = gateway,
            showDialog = { _, onInstallReady, _ -> readyToInstall = onInstallReady },
            dismissDialog = { dismissed = true },
            showToast = { toasts += it },
            showSignatureMismatch = { mismatches += it },
        )

        controller.checkManual()
        val apk = File(tempFolder.root, "livetv.apk")
        assertNotNull(readyToInstall)
        readyToInstall!!(apk)

        assertEquals(listOf(apk), mismatches)
        assertTrue(toasts.none { it == AppUpdateToast.InstallFailed })
        assertTrue(!dismissed)
        assertEquals(apk.absolutePath, controller.pendingInstallApkPath())
    }

    @Test
    fun `host destroy detaches subscription but leaves background download running`() {
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val readySeen = CountDownLatch(1)
        val payload = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
        val client = object : AppUpdateHttpClient {
            var cancelCalls = 0

            override fun fetchManifest(url: String): ManifestFetchResult = ManifestFetchResult.Failed("unused")

            override fun downloadApk(
                url: String,
                destTmpFile: File,
                expectedSizeBytes: Long,
                expectedSha256: String,
                cancelSignal: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (Long, Long) -> Unit,
            ): ApkDownloadResult {
                onProgress(2L, expectedSizeBytes)
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                destTmpFile.parentFile?.mkdirs()
                destTmpFile.writeBytes(payload)
                return ApkDownloadResult.Success
            }

            override fun cancelActiveDownload() {
                cancelCalls++
            }
        }
        val coordinator = AppUpdateCoordinator(
            currentVersionCode = 1,
            deviceSdk = 30,
            updatesDir = File(tempFolder.root, "host_destroy"),
            httpClient = client,
            preferenceStore = FakePrefs(),
            manifestUrlProvider = { "" },
            executor = executor,
        )
        val rendered = CopyOnWriteArrayList<AppUpdateCoordinator.State>()
        val controller = AppUpdateFlowController(
            coordinator = coordinator,
            currentVersionName = "1.0",
            installGateway = FakeGateway(),
            showDialog = { _, _, _ -> },
            dismissDialog = {},
            showToast = {},
            renderDialogState = { rendered.add(it) },
        )
        val manifest = AppUpdateManifest(
            schemaVersion = 1,
            versionCode = 5,
            versionName = "1.2.0",
            minSdk = 28,
            forceUpdate = false,
            changelog = "",
            apkUrl = "https://cdn.example.com/app.apk",
            mirrors = emptyList(),
            sizeBytes = 4L,
            sha256 = "c".repeat(64),
        )
        controller.attach(CoroutineScope(Dispatchers.Unconfined))
        try {
            coordinator.startDownload(manifest) { state ->
                if (state is AppUpdateCoordinator.State.ReadyToInstall) readySeen.countDown()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(rendered.any { it is AppUpdateCoordinator.State.Downloading })

            controller.onHostDestroyed()

            assertEquals(0, client.cancelCalls)
            assertTrue(coordinator.state.value is AppUpdateCoordinator.State.Downloading)
            release.countDown()
            assertTrue(readySeen.await(2, TimeUnit.SECONDS))
            assertTrue(coordinator.state.value is AppUpdateCoordinator.State.ReadyToInstall)
        } finally {
            release.countDown()
            executor.shutdownNow()
            controller.onHostDestroyed()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
