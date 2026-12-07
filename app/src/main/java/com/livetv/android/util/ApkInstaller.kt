package com.livetv.android.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * 应用内 APK 安装轻外壳：
 * - 封装 `REQUEST_INSTALL_PACKAGES` 权限检查与授权跳转；
 * - 兼容无「未知来源应用」设置页的电视/盒子 ROM（捕获 [ActivityNotFoundException] 后直接回退拉起安装器）；
 * - 通过 `FileProvider` 授予临时只读权限拉起系统安装器。
 */
object ApkInstaller {

    enum class InstallActionResult {
        LAUNCHED_INSTALLER,
        REQUESTED_PERMISSION,
        FAILED,
    }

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

    fun installApk(context: Context, apkFile: File): Boolean {
        if (!apkFile.isFile) return false
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun installOrRequestPermission(
        context: Context,
        apkFile: File,
        launchPermissionSettings: (Intent) -> Unit,
    ): InstallActionResult {
        if (!apkFile.isFile) return InstallActionResult.FAILED
        if (canRequestPackageInstalls(context)) {
            return if (installApk(context, apkFile)) {
                InstallActionResult.LAUNCHED_INSTALLER
            } else {
                InstallActionResult.FAILED
            }
        }
        return try {
            launchPermissionSettings(createUnknownSourcesIntent(context))
            InstallActionResult.REQUESTED_PERMISSION
        } catch (_: ActivityNotFoundException) {
            if (installApk(context, apkFile)) {
                InstallActionResult.LAUNCHED_INSTALLER
            } else {
                InstallActionResult.FAILED
            }
        } catch (_: Throwable) {
            if (installApk(context, apkFile)) {
                InstallActionResult.LAUNCHED_INSTALLER
            } else {
                InstallActionResult.FAILED
            }
        }
    }
}
