package com.livetv.android.util

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

/**
 * 待安装 APK 的包名与版本元数据校验策略（纯 Kotlin，可纯 JVM 单测）。
 *
 * 元数据缺失、包名不一致、版本号非法、降级或与更新清单目标版本不一致均按 fail-closed 拒绝。
 * 更新包由 [com.livetv.android.data.update.AppUpdateCoordinator] 统一命名为 `update-<versionCode>.apk`，
 * 文件名中的版本号即下载时更新的 manifest 目标版本。
 */
internal object ApkInstallMetadataPolicy {

    enum class Verdict {
        OK,
        PACKAGE_NAME_MISMATCH,
        INVALID_VERSION_CODE,
        VERSION_DOWNGRADE,
        VERSION_MISMATCH,
    }

    private val UPDATE_APK_NAME = Regex("^update-(\\d+)\\.apk$")

    fun manifestVersionFromApkName(fileName: String): Long? =
        UPDATE_APK_NAME.matchEntire(fileName)
            ?.groupValues
            ?.get(1)
            ?.toLongOrNull()
            ?.takeIf { it > 0L }

    fun verify(
        expectedPackageName: String?,
        installedVersionCode: Long?,
        candidatePackageName: String?,
        candidateVersionCode: Long?,
        expectedVersionCode: Long?,
    ): Verdict {
        if (expectedPackageName.isNullOrBlank() ||
            candidatePackageName.isNullOrBlank() ||
            candidatePackageName != expectedPackageName
        ) {
            return Verdict.PACKAGE_NAME_MISMATCH
        }
        if (candidateVersionCode == null || candidateVersionCode <= 0L) {
            return Verdict.INVALID_VERSION_CODE
        }
        if (installedVersionCode == null || installedVersionCode < 0L) {
            return Verdict.INVALID_VERSION_CODE
        }
        if (candidateVersionCode < installedVersionCode) {
            return Verdict.VERSION_DOWNGRADE
        }
        if (expectedVersionCode == null ||
            expectedVersionCode <= 0L ||
            candidateVersionCode != expectedVersionCode
        ) {
            return Verdict.VERSION_MISMATCH
        }
        return Verdict.OK
    }
}

/**
 * 应用内 APK 安装轻外壳：
 * - 封装 `REQUEST_INSTALL_PACKAGES` 权限检查与授权跳转；
 * - 拉起系统安装器前比对当前应用与待装 APK 的签名证书；
 * - 兼容无「未知来源应用」设置页的电视/盒子 ROM（捕获 [ActivityNotFoundException] 后直接回退拉起安装器）；
 * - 通过 `FileProvider` 授予临时只读权限拉起系统安装器，并提供分享与 SAF 导出辅助。
 */
object ApkInstaller {

    enum class InstallActionResult {
        LAUNCHED_INSTALLER,
        REQUESTED_PERMISSION,
        SIGNATURE_MISMATCH,
        FAILED,
    }

    enum class ExportResult {
        SUCCESS,
        INVALID_SOURCE,
        WRITE_FAILED,
    }

    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    fun canRequestPackageInstalls(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /**
     * 从重建恢复的路径中安全解析待安装 APK：必须真实存在且严格位于 `cacheDir/updates/` 内。
     */
    fun resolvePendingApkInUpdatesDir(context: Context, path: String?): File? {
        if (path.isNullOrBlank()) return null
        return runCatching {
            val updatesRoot = File(context.cacheDir, "updates").canonicalPath + File.separator
            val candidate = File(path)
            if (candidate.isFile && candidate.canonicalPath.startsWith(updatesRoot)) {
                candidate
            } else {
                null
            }
        }.getOrNull()
    }

    fun createUnknownSourcesIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        )

    /**
     * 校验待安装 APK 与当前已安装应用的签名证书是否兼容。
     * 任一侧读取失败、签名缺失或摘要无法解析时按 fail-closed 返回 false。
     */
    fun isSignatureCompatible(context: Context, apkFile: File): Boolean {
        if (!apkFile.isFile) return false
        val (installed, candidate) = readPackageInfos(context, apkFile) ?: return false
        return signatureCompatible(installed, candidate)
    }

    fun installApk(context: Context, apkFile: File): Boolean {
        if (!apkFile.isFile) return false
        if (validateInstallCandidate(context, apkFile) != CandidateValidation.OK) return false
        return launchInstaller(context, apkFile)
    }

    fun installOrRequestPermission(
        context: Context,
        apkFile: File,
        launchPermissionSettings: (Intent) -> Unit,
    ): InstallActionResult {
        if (!apkFile.isFile) return InstallActionResult.FAILED
        when (validateInstallCandidate(context, apkFile)) {
            CandidateValidation.METADATA_INVALID -> return InstallActionResult.FAILED
            CandidateValidation.SIGNATURE_MISMATCH -> return InstallActionResult.SIGNATURE_MISMATCH
            CandidateValidation.OK -> Unit
        }
        if (canRequestPackageInstalls(context)) {
            return if (launchInstaller(context, apkFile)) {
                InstallActionResult.LAUNCHED_INSTALLER
            } else {
                InstallActionResult.FAILED
            }
        }
        return try {
            launchPermissionSettings(createUnknownSourcesIntent(context))
            InstallActionResult.REQUESTED_PERMISSION
        } catch (_: ActivityNotFoundException) {
            if (launchInstaller(context, apkFile)) {
                InstallActionResult.LAUNCHED_INSTALLER
            } else {
                InstallActionResult.FAILED
            }
        } catch (_: Throwable) {
            if (launchInstaller(context, apkFile)) {
                InstallActionResult.LAUNCHED_INSTALLER
            } else {
                InstallActionResult.FAILED
            }
        }
    }

    private enum class CandidateValidation {
        OK,
        METADATA_INVALID,
        SIGNATURE_MISMATCH,
    }

    /** 单次读取当前安装包与待装 APK 的 PackageInfo，同时用于元数据与签名校验。 */
    private fun validateInstallCandidate(context: Context, apkFile: File): CandidateValidation {
        if (!apkFile.isFile) return CandidateValidation.METADATA_INVALID
        val (installed, candidate) = readPackageInfos(context, apkFile)
            ?: return CandidateValidation.METADATA_INVALID
        val verdict = ApkInstallMetadataPolicy.verify(
            expectedPackageName = context.packageName,
            installedVersionCode = installed.longVersionCode,
            candidatePackageName = candidate.packageName,
            candidateVersionCode = candidate.longVersionCode,
            expectedVersionCode = ApkInstallMetadataPolicy.manifestVersionFromApkName(apkFile.name),
        )
        if (verdict != ApkInstallMetadataPolicy.Verdict.OK) {
            return CandidateValidation.METADATA_INVALID
        }
        return if (signatureCompatible(installed, candidate)) {
            CandidateValidation.OK
        } else {
            CandidateValidation.SIGNATURE_MISMATCH
        }
    }

    private fun readPackageInfos(context: Context, apkFile: File): Pair<PackageInfo, PackageInfo>? {
        val installed = runCatching { installedPackageInfo(context) }.getOrNull() ?: return null
        val candidate = runCatching { archivePackageInfo(context, apkFile) }.getOrNull() ?: return null
        return installed to candidate
    }

    private fun signatureCompatible(installed: PackageInfo, candidate: PackageInfo): Boolean {
        val installedCerts = installed.toSigningCertificates() ?: return false
        val candidateCerts = candidate.toSigningCertificates() ?: return false
        return ApkSignaturePolicy.isCompatible(installedCerts, candidateCerts)
    }

    fun createShareIntent(
        context: Context,
        apkFile: File,
        displayName: String = apkFile.name,
    ): Intent? {
        if (!apkFile.isFile) return null
        val resolvedName = displayName.trim().ifEmpty { apkFile.name }
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            Intent(Intent.ACTION_SEND).apply {
                type = APK_MIME_TYPE
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TITLE, resolvedName)
                clipData = ClipData.newRawUri(resolvedName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.getOrNull()
    }

    fun createExportDocumentIntent(
        apkFile: File,
        displayName: String = apkFile.name,
    ): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = APK_MIME_TYPE
            putExtra(Intent.EXTRA_TITLE, displayName.trim().ifEmpty { apkFile.name })
        }

    /**
     * 将 `cacheDir/updates/` 内已校验的 APK 流式写入 SAF 返回的目标 Uri。
     * 调用方需在 IO 线程执行；源路径非法返回 [ExportResult.INVALID_SOURCE]，写入失败返回 [ExportResult.WRITE_FAILED]。
     */
    fun exportApkToUri(
        context: Context,
        apkFile: File,
        targetUri: Uri,
    ): ExportResult {
        val source = resolvePendingApkInUpdatesDir(context, apkFile.absolutePath)
            ?: return ExportResult.INVALID_SOURCE
        val output = runCatching { context.contentResolver.openOutputStream(targetUri) }.getOrNull()
            ?: return ExportResult.WRITE_FAILED
        return runCatching {
            output.use { out ->
                source.inputStream().use { input ->
                    input.copyTo(out)
                }
            }
        }.fold(
            onSuccess = { ExportResult.SUCCESS },
            onFailure = { ExportResult.WRITE_FAILED },
        )
    }

    private fun launchInstaller(context: Context, apkFile: File): Boolean {
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun installedPackageInfo(context: Context): PackageInfo? {
        val packageManager = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }

    @Suppress("DEPRECATION")
    private fun archivePackageInfo(context: Context, apkFile: File): PackageInfo? {
        val packageManager = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } else {
            packageManager.getPackageArchiveInfo(
                apkFile.absolutePath,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
        }
    }

    private fun PackageInfo.toSigningCertificates(): ApkSignaturePolicy.SigningCertificates? {
        val info = signingInfo ?: return null
        val currentSigners = info.apkContentsSigners ?: return null
        val currentDigests = currentSigners.toSha256Digests() ?: return null
        if (currentDigests.isEmpty()) return null
        val multipleSigners = info.hasMultipleSigners()
        val rawHistory = if (multipleSigners) null else info.signingCertificateHistory
        val historyDigests = if (rawHistory == null) {
            emptySet()
        } else {
            rawHistory.toSha256Digests() ?: return null
        }
        return ApkSignaturePolicy.SigningCertificates(
            currentSigners = currentDigests,
            signingCertificateHistory = historyDigests,
            hasMultipleSigners = multipleSigners,
        )
    }

    private fun Array<out Signature>.toSha256Digests(): Set<String>? {
        val digests = HashSet<String>(size)
        for (signature in this) {
            val digest = runCatching {
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
            }.getOrNull() ?: return null
            digests.add(digest.joinToString("") { "%02x".format(it) })
        }
        return digests
    }
}
