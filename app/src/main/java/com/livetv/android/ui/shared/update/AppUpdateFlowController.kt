package com.livetv.android.ui.shared.update

import com.livetv.android.data.update.AppUpdateCoordinator
import com.livetv.android.data.update.AppUpdateManifest
import java.io.File

/** 安装动作结果：屏蔽系统 Intent 与权限页细节。 */
enum class AppUpdateInstallResult { LAUNCHED_INSTALLER, REQUESTED_PERMISSION, FAILED }

/** 宿主提供的安装能力网关（校验目录、权限判定、拉起安装器与授权页）。 */
interface AppUpdateInstallGateway {
    /** 将持久化的路径还原为授权目录内的待安装 APK；非法或不存在返回 null。 */
    fun resolvePendingApk(path: String?): File?

    /** 当前是否已获得「安装未知应用」权限。 */
    fun canRequestPackageInstalls(): Boolean

    /** 直接用已授予的权限拉起系统安装器。 */
    fun installApk(apkFile: File): Boolean

    /**
     * 尝试拉起系统安装器；缺少「安装未知应用」权限时拉起授权页并返回
     * [AppUpdateInstallResult.REQUESTED_PERMISSION]。
     */
    fun installOrRequestPermission(apkFile: File): AppUpdateInstallResult
}

/** 统一 Toast 语义；由宿主映射到各自字符串资源。 */
sealed interface AppUpdateToast {
    data object Checking : AppUpdateToast
    data class UpToDate(val versionName: String) : AppUpdateToast
    data object NotConfigured : AppUpdateToast
    data class CheckFailed(val reason: String) : AppUpdateToast
    data object InstallPermissionRequired : AppUpdateToast
    data object InstallFailed : AppUpdateToast
}

/** 状态分流结果。 */
sealed interface AppUpdateUiEffect {
    data object None : AppUpdateUiEffect
    data class Toast(val toast: AppUpdateToast) : AppUpdateUiEffect
    data class ShowDialog(val manifest: AppUpdateManifest) : AppUpdateUiEffect
}

/**
 * 自动/手动检查结果到 UI 动作的纯 Kotlin 分流策略：
 * - 自动检查仅在 [AppUpdateCoordinator.State.Available] 时弹窗，其余状态一律静默；
 * - 手动检查对 Checking / UpToDate / NotConfigured / Failed 给出明确提示。
 */
object AppUpdateFlowPolicy {
    fun route(
        state: AppUpdateCoordinator.State,
        manual: Boolean,
        currentVersionName: String,
    ): AppUpdateUiEffect = when {
        state is AppUpdateCoordinator.State.Available -> AppUpdateUiEffect.ShowDialog(state.manifest)
        !manual -> AppUpdateUiEffect.None
        state is AppUpdateCoordinator.State.Checking ->
            AppUpdateUiEffect.Toast(AppUpdateToast.Checking)
        state is AppUpdateCoordinator.State.UpToDate ->
            AppUpdateUiEffect.Toast(AppUpdateToast.UpToDate(currentVersionName))
        state is AppUpdateCoordinator.State.NotConfigured ->
            AppUpdateUiEffect.Toast(AppUpdateToast.NotConfigured)
        state is AppUpdateCoordinator.State.Failed ->
            AppUpdateUiEffect.Toast(AppUpdateToast.CheckFailed(state.reason))
        else -> AppUpdateUiEffect.None
    }
}

/**
 * 跨宿主（手机首页、手机设置页、TV 首页）共用的应用更新 UI 编排器：
 * 统一状态分流、弹窗回调、安装授权回流与待安装 APK 状态，不持有任何具体弹窗类。
 */
class AppUpdateFlowController(
    private val coordinator: AppUpdateCoordinator,
    private val currentVersionName: String,
    private val installGateway: AppUpdateInstallGateway,
    /** 宿主弹窗注入：展示 manifest，回调就绪安装与消隐。弹窗内部状态由宿主渲染。 */
    private val showDialog: (
        manifest: AppUpdateManifest,
        onInstallReady: (File) -> Unit,
        onDismiss: () -> Unit,
    ) -> Unit,
    /** 宿主销毁时关闭弹窗。 */
    private val dismissDialog: () -> Unit,
    private val showToast: (AppUpdateToast) -> Unit,
    /** 宿主是否仍可安全回调 UI（Activity 未 finishing/destroyed，Fragment 已附着等）。 */
    private val isHostAlive: () -> Boolean = { true },
) {

    private var pendingInstallApk: File? = null
    private var awaitingPermissionResult = false
    private var destroyed = false

    /** 从保存的状态恢复待安装 APK 路径。 */
    fun restorePendingInstall(path: String?) {
        if (destroyed) return
        pendingInstallApk = installGateway.resolvePendingApk(path)
    }

    /** 供宿主写入实例状态。 */
    fun pendingInstallApkPath(): String? = pendingInstallApk?.absolutePath

    /** 自动检查：开关、会话去重与 24h 冷却均由 [AppUpdateCoordinator] 把关。 */
    fun checkAutoIfNeeded() {
        if (!isAlive()) return
        coordinator.checkForUpdates(manual = false) { state ->
            onCheckState(state, manual = false)
        }
    }

    /** 手动检查：不受自动检查开关、会话去重与冷却限制。 */
    fun checkManual() {
        if (!isAlive()) return
        coordinator.checkForUpdates(manual = true) { state ->
            onCheckState(state, manual = true)
        }
    }

    /**
     * 宿主 onResume 时调用：若此前跳转过系统授权页且有待安装 APK，返回后自动续装。
     */
    fun onHostResumed() {
        if (!isAlive()) return
        if (!awaitingPermissionResult) return
        awaitingPermissionResult = false
        val pending = pendingInstallApk ?: return
        val valid = installGateway.resolvePendingApk(pending.absolutePath)
        if (valid == null) {
            pendingInstallApk = null
            return
        }
        if (!installGateway.canRequestPackageInstalls()) {
            showToast(AppUpdateToast.InstallPermissionRequired)
            return
        }
        if (!installGateway.installApk(valid)) {
            showToast(AppUpdateToast.InstallFailed)
        }
        pendingInstallApk = null
    }

    /** 宿主销毁时清理回调与弹窗，避免泄漏宿主引用。 */
    fun onHostDestroyed() {
        destroyed = true
        awaitingPermissionResult = false
        pendingInstallApk = null
        runCatching { dismissDialog() }
    }

    private fun onCheckState(state: AppUpdateCoordinator.State, manual: Boolean) {
        if (!isAlive()) return
        when (val effect = AppUpdateFlowPolicy.route(state, manual, currentVersionName)) {
            AppUpdateUiEffect.None -> Unit
            is AppUpdateUiEffect.Toast -> showToast(effect.toast)
            is AppUpdateUiEffect.ShowDialog -> showDialog(
                effect.manifest,
                { apk -> onReadyToInstall(apk) },
                {},
            )
        }
    }

    private fun onReadyToInstall(apkFile: File) {
        if (!isAlive()) return
        pendingInstallApk = apkFile
        when (installGateway.installOrRequestPermission(apkFile)) {
            AppUpdateInstallResult.LAUNCHED_INSTALLER -> pendingInstallApk = null
            AppUpdateInstallResult.REQUESTED_PERMISSION -> {
                awaitingPermissionResult = true
                showToast(AppUpdateToast.InstallPermissionRequired)
            }
            AppUpdateInstallResult.FAILED -> {
                pendingInstallApk = null
                showToast(AppUpdateToast.InstallFailed)
            }
        }
    }

    private fun isAlive(): Boolean = !destroyed && isHostAlive()
}
