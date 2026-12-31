package com.livetv.android.data.update

import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.LogTag
import com.livetv.android.domain.logging.NoOpLogSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用内更新协调器（纯 Kotlin）：
 * - 实时通过 [manifestUrlProvider] 读取地址（不静态缓存 Debug URL）；
 * - 支持自动检查开关、会话级去重、24h 自动检查冷却、`inFlight` 单飞去重、已下载同版本零流量复用、多镜像回退与协作取消；
 * - Debug 构建仅保留手动检查，自动检查在发起网络请求前短路；
 * - 后台自动清理 `<= currentVersionCode` 的旧 `.apk` 与孤立 `.tmp` 文件。
 */
class AppUpdateCoordinator(
    private val currentVersionCode: Int,
    private val deviceSdk: Int,
    private val updatesDir: File,
    private val httpClient: AppUpdateHttpClient,
    private val preferenceStore: AppUpdatePreferenceStore,
    private val manifestUrlProvider: () -> String,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val executor: Executor = DEFAULT_EXECUTOR,
    private val callbackExecutor: Executor = Executor { it.run() },
    private val logSink: LogSink = NoOpLogSink,
    private val isDebugBuild: Boolean = false,
    private val elapsedRealtimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {

    enum class FailureKind {
        NETWORK_OR_MIRROR,
        PACKAGE_INTEGRITY,
        STORAGE,
        UNKNOWN;

        companion object {
            fun classify(reason: String): FailureKind {
                val text = reason.lowercase(Locale.US)
                return when {
                    text.contains("no space") ||
                        text.contains("enospc") ||
                        text.contains("not enough space") ||
                        text.contains("disk full") ||
                        text.contains("storage") ||
                        text.contains("cannot create updates dir") ||
                        text.contains("rename failed") ||
                        text.contains("空间不足") -> STORAGE

                    text.contains("sha256") ||
                        text.contains("incomplete") ||
                        text.contains("content-length") ||
                        text.contains("exceed expected size") ||
                        text.contains("invalid apk magic") ||
                        text.contains("invalid expected size") -> PACKAGE_INTEGRITY

                    text.contains("http ") ||
                        text.contains("timeout") ||
                        text.contains("timed out") ||
                        text.contains("connect") ||
                        text.contains("network") ||
                        text.contains("socket") ||
                        text.contains("dns") ||
                        text.contains("unknown host") ||
                        text.contains("unreachable") ||
                        text.contains("refused") ||
                        text.contains("reset") ||
                        text.contains("html") ||
                        text.contains("redirect") ||
                        text.contains("cancel") ||
                        text.contains("tls") ||
                        text.contains("ssl") ||
                        text.contains("disallowed url") ||
                        text.contains("manifest") ||
                        text.contains("download failed") ||
                        text.contains("更新检查失败") ||
                        text.contains("清单") -> NETWORK_OR_MIRROR

                    else -> UNKNOWN
                }
            }
        }
    }

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data class Available(
            val manifest: AppUpdateManifest,
            val cachedApkFile: File? = null,
        ) : State

        data class Downloading(
            val manifest: AppUpdateManifest,
            val progressPercent: Int,
            val downloadedBytes: Long,
            val totalBytes: Long,
            val mirrorIndex: Int,
            val mirrorCount: Int,
            val speedBytesPerSec: Long = 0L,
        ) : State

        data class ReadyToInstall(val manifest: AppUpdateManifest, val apkFile: File) : State
        data object UpToDate : State
        data object NotConfigured : State
        data class Failed(
            val reason: String,
            val manual: Boolean,
            val kind: FailureKind = FailureKind.UNKNOWN,
        ) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val checkInFlight = AtomicBoolean(false)
    private val downloadInFlight = AtomicBoolean(false)
    /** 进程内（协调器单例）自动检查是否已尝试；手动检查不占用该标记。 */
    private val autoCheckAttemptedInSession = AtomicBoolean(false)

    @Volatile
    private var activeCancelSignal: AtomicBoolean? = null

    @Volatile
    private var activeTmpFileName: String? = null

    /** 串行化缓存清理与下载写回，避免 clearCache 后旧任务重新落盘或发布过期状态。 */
    private val stateWriteLock = Any()

    /** 缓存代次：clearCache 递增；下载任务只有代次未变时才允许重命名与发布状态。 */
    @Volatile
    private var cacheEpoch: Long = 0L

    fun effectiveManifestUrl(): String = manifestUrlProvider().trim()

    fun checkForUpdates(
        manual: Boolean,
        onState: (State) -> Unit,
    ) {
        if (!AppUpdatePolicy.shouldStartCheck(manual = manual, isDebugBuild = isDebugBuild)) {
            return
        }
        val url = effectiveManifestUrl()
        if (url.isEmpty()) {
            if (manual) {
                postState(onState, State.NotConfigured)
            }
            return
        }

        if (!manual) {
            if (!preferenceStore.isAutoCheckUpdateEnabled()) {
                return
            }
            if (autoCheckAttemptedInSession.get()) {
                return
            }
            val lastCheck = preferenceStore.getLastUpdateCheckMs()
            if (!AppUpdatePolicy.shouldAutoCheck(
                    autoCheckEnabled = true,
                    lastCheckMs = lastCheck,
                    nowMs = nowMs(),
                )
            ) {
                return
            }
        }

        if (!checkInFlight.compareAndSet(false, true)) {
            return
        }
        val candidateUrls = ReleaseMirrorPolicy.buildManifestCandidateUrls(url)
        if (candidateUrls.isEmpty()) {
            checkInFlight.set(false)
            if (manual) postState(onState, State.NotConfigured)
            return
        }

        if (manual) {
            postState(onState, State.Checking)
        }
        if (!manual) {
            autoCheckAttemptedInSession.set(true)
        }

        executor.execute {
            try {
                cleanupOldFiles()
                var lastFailure = "更新检查失败"
                for ((index, candidateUrl) in candidateUrls.withIndex()) {
                    when (val fetch = httpClient.fetchManifest(candidateUrl)) {
                        is ManifestFetchResult.Success -> {
                            val manifest = AppUpdateManifestParser.parse(fetch.body)
                            if (manifest == null) {
                                lastFailure = "更新清单格式无效"
                                logSink.w(LogTag.HTTP) { "manifest candidate ${index + 1}/${candidateUrls.size} invalid" }
                                continue
                            }
                            preferenceStore.setLastUpdateCheckMs(nowMs())
                            val decision = AppUpdatePolicy.evaluate(
                                manifest = manifest,
                                currentVersionCode = currentVersionCode,
                                deviceSdk = deviceSdk,
                                ignoredVersionCode = preferenceStore.getIgnoredUpdateVersionCode(),
                                manual = manual,
                            )
                            when (decision) {
                                is AppUpdatePolicy.Decision.Available -> {
                                    postState(
                                        onState,
                                        State.Available(
                                            manifest = decision.manifest,
                                            cachedApkFile = probeCachedApk(decision.manifest),
                                        ),
                                    )
                                }
                                AppUpdatePolicy.Decision.UpToDate,
                                AppUpdatePolicy.Decision.SdkTooLow,
                                -> {
                                    if (manual) postState(onState, State.UpToDate)
                                }
                                AppUpdatePolicy.Decision.Ignored -> Unit
                            }
                            return@execute
                        }

                        is ManifestFetchResult.Failed -> {
                            lastFailure = fetch.reason
                            logSink.d(LogTag.HTTP) {
                                "manifest candidate ${index + 1}/${candidateUrls.size} failed: ${fetch.reason}"
                            }
                        }
                    }
                }
                postState(
                    onState,
                    State.Failed(
                        reason = lastFailure,
                        manual = manual,
                        kind = FailureKind.classify(lastFailure),
                    ),
                )
            } finally {
                checkInFlight.set(false)
            }
        }
    }

    fun startDownload(
        manifest: AppUpdateManifest,
        onState: (State) -> Unit,
    ) {
        if (!downloadInFlight.compareAndSet(false, true)) {
            return
        }

        val cancelSignal = AtomicBoolean(false)
        activeCancelSignal = cancelSignal
        val downloadEpoch = cacheEpoch

        executor.execute {
            val targetApk = apkFileFor(manifest.versionCode)
            val tmpApk = File(updatesDir, "update-${manifest.versionCode}.apk.tmp")
            val speedEstimator = AppUpdateSpeedEstimator()
            activeTmpFileName = tmpApk.name

            try {
                if (cancelSignal.get() || downloadEpoch != cacheEpoch) {
                    postDownloadState(downloadEpoch, onState, State.Idle)
                    return@execute
                }
                // 已下载同版本且大小+SHA256 完整匹配时直接复用，零流量重复下载
                if (isApkValid(targetApk, manifest.sizeBytes, manifest.sha256)) {
                    logSink.i(LogTag.HTTP) { "reusing verified cached apk v=${manifest.versionCode}" }
                    postDownloadState(downloadEpoch, onState, State.ReadyToInstall(manifest, targetApk))
                    return@execute
                }
                if (targetApk.exists()) {
                    runCatching { targetApk.delete() }
                }

                val urls = ReleaseMirrorPolicy.buildApkCandidateUrls(manifest.candidateUrls)
                var lastFailure = "download failed"
                for ((index, url) in urls.withIndex()) {
                    if (cancelSignal.get() || downloadEpoch != cacheEpoch) {
                        runCatching { tmpApk.delete() }
                        postDownloadState(downloadEpoch, onState, State.Idle)
                        return@execute
                    }
                    speedEstimator.reset()
                    if (!postDownloadState(
                        downloadEpoch,
                        onState,
                        State.Downloading(
                            manifest = manifest,
                            progressPercent = 0,
                            downloadedBytes = 0L,
                            totalBytes = manifest.sizeBytes,
                            mirrorIndex = index,
                            mirrorCount = urls.size,
                            speedBytesPerSec = 0L,
                        ),
                    )) return@execute
                    val dlResult = httpClient.downloadApk(
                        url = url,
                        destTmpFile = tmpApk,
                        expectedSizeBytes = manifest.sizeBytes,
                        expectedSha256 = manifest.sha256,
                        cancelSignal = cancelSignal,
                    ) { downloaded, total ->
                        val percent = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        postDownloadState(
                            downloadEpoch,
                            onState,
                            State.Downloading(
                                manifest = manifest,
                                progressPercent = percent,
                                downloadedBytes = downloaded,
                                totalBytes = total,
                                mirrorIndex = index,
                                mirrorCount = urls.size,
                                speedBytesPerSec = speedEstimator.onProgress(
                                    downloadedBytes = downloaded,
                                    elapsedMs = elapsedRealtimeMs(),
                                ),
                            ),
                        )
                    }

                    when (dlResult) {
                        ApkDownloadResult.Success -> {
                            val renamed = synchronized(stateWriteLock) {
                                if (cancelSignal.get() || downloadEpoch != cacheEpoch) {
                                    false
                                } else {
                                    tmpApk.renameTo(targetApk)
                                }
                            }
                            if (renamed) {
                                logSink.i(LogTag.HTTP) { "apk ready v=${manifest.versionCode} mirror=${index + 1}/${urls.size}" }
                                postDownloadState(
                                    downloadEpoch,
                                    onState,
                                    State.ReadyToInstall(manifest, targetApk),
                                )
                                return@execute
                            } else if (cancelSignal.get() || downloadEpoch != cacheEpoch) {
                                runCatching { tmpApk.delete() }
                                postDownloadState(downloadEpoch, onState, State.Idle)
                                return@execute
                            } else {
                                runCatching { tmpApk.delete() }
                                lastFailure = "rename failed"
                            }
                        }

                        ApkDownloadResult.Cancelled -> {
                            runCatching { tmpApk.delete() }
                            postDownloadState(downloadEpoch, onState, State.Idle)
                            return@execute
                        }

                        is ApkDownloadResult.Failed -> {
                            runCatching { tmpApk.delete() }
                            if (downloadEpoch != cacheEpoch) return@execute
                            lastFailure = dlResult.reason
                            logSink.w(LogTag.HTTP) { "mirror ${index + 1}/${urls.size} failed: $lastFailure" }
                        }
                    }
                }

                if (downloadEpoch != cacheEpoch) return@execute
                postDownloadState(
                    downloadEpoch,
                    onState,
                    State.Failed(
                        reason = lastFailure,
                        manual = true,
                        kind = FailureKind.classify(lastFailure),
                    ),
                )
            } finally {
                activeTmpFileName = null
                activeCancelSignal = null
                downloadInFlight.set(false)
            }
        }
    }

    fun cancelDownload() {
        activeCancelSignal?.set(true)
        httpClient.cancelActiveDownload()
    }

    fun ignoreVersion(versionCode: Int) {
        preferenceStore.setIgnoredUpdateVersionCode(versionCode)
    }

    fun findPendingApk(versionCode: Int): File? {
        val file = apkFileFor(versionCode)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    private fun probeCachedApk(manifest: AppUpdateManifest): File? {
        val pending = findPendingApk(manifest.versionCode) ?: return null
        return pending.takeIf { isApkValid(it, manifest.sizeBytes, manifest.sha256) }
    }

    fun cleanupOldFiles() {
        if (!updatesDir.isDirectory) return
        val children = updatesDir.listFiles() ?: return
        val busyTmp = activeTmpFileName
        for (file in children) {
            val name = file.name
            if (name.endsWith(".tmp")) {
                if (name != busyTmp) {
                    runCatching { file.delete() }
                }
                continue
            }
            val version = parseApkVersionCode(name)
            if (version != null && version <= currentVersionCode) {
                runCatching { file.delete() }
            }
        }
    }

    fun clearCache() {
        cancelDownload()
        synchronized(stateWriteLock) {
            cacheEpoch++
            if (updatesDir.isDirectory) {
                updatesDir.listFiles()?.forEach { runCatching { it.delete() } }
            }
            _state.value = State.Idle
        }
        preferenceStore.setLastUpdateCheckMs(0L)
        preferenceStore.setIgnoredUpdateVersionCode(0)
    }

    private fun apkFileFor(versionCode: Int): File =
        File(updatesDir, "update-$versionCode.apk")

    private fun parseApkVersionCode(fileName: String): Int? {
        if (!fileName.startsWith("update-") || !fileName.endsWith(".apk")) return null
        return fileName.removePrefix("update-").removeSuffix(".apk").toIntOrNull()
    }

    private fun isApkValid(file: File, expectedSize: Long, expectedSha256: String): Boolean {
        if (!file.isFile || file.length() != expectedSize) return false
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            FileInputStream(file).use { fis ->
                while (true) {
                    val read = fis.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            hex.equals(expectedSha256, ignoreCase = true)
        }.getOrDefault(false)
    }

    private fun postState(onState: (State) -> Unit, state: State) {
        _state.value = state
        callbackExecutor.execute { onState(state) }
    }

    /**
     * 下载任务专用状态发布：缓存代次已变化时拒绝写回 StateFlow 与宿主回调，
     * 防止 clearCache 之后迟到的 ReadyToInstall 重新指向已删除的 APK。
     */
    private fun postDownloadState(
        epoch: Long,
        onState: (State) -> Unit,
        state: State,
    ): Boolean {
        synchronized(stateWriteLock) {
            if (epoch != cacheEpoch) return false
            _state.value = state
        }
        callbackExecutor.execute {
            if (epoch == cacheEpoch) onState(state)
        }
        return true
    }

    companion object {
        private val DEFAULT_EXECUTOR: Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "app-update-io").apply { isDaemon = true }
        }
    }
}
