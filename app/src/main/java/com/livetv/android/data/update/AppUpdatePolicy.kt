package com.livetv.android.data.update

/**
 * 更新偏好存储接口（纯 Kotlin，由应用层适配 `SharedPreferences` 注入）。
 */
interface AppUpdatePreferenceStore {
    fun getLastUpdateCheckMs(): Long
    fun setLastUpdateCheckMs(timestampMs: Long)
    fun getIgnoredUpdateVersionCode(): Int
    fun setIgnoredUpdateVersionCode(versionCode: Int)
    fun isAutoCheckUpdateEnabled(): Boolean
}

/**
 * 应用内更新纯策略判定（冷却窗口、版本门槛、忽略版本与强更覆盖）。
 */
object AppUpdatePolicy {

    const val AUTO_CHECK_COOLDOWN_MS: Long = 24L * 60L * 60L * 1000L

    sealed interface Decision {
        data class Available(val manifest: AppUpdateManifest) : Decision
        data object UpToDate : Decision
        data object Ignored : Decision
        data object SdkTooLow : Decision
    }

    /**
     * 更新检查总闸门：Debug 构建自动检查短路，手动检查与 Release 自动检查放行。
     */
    fun shouldStartCheck(
        manual: Boolean,
        isDebugBuild: Boolean,
    ): Boolean = manual || !isDebugBuild

    /**
     * 自动检查闸门：开关关闭时无条件短路；开启时沿用上次检查时间的冷却窗口。
     */
    fun shouldAutoCheck(
        autoCheckEnabled: Boolean,
        lastCheckMs: Long,
        nowMs: Long,
    ): Boolean {
        if (!autoCheckEnabled) return false
        if (lastCheckMs <= 0L) return true
        if (nowMs < lastCheckMs) return true
        return (nowMs - lastCheckMs) >= AUTO_CHECK_COOLDOWN_MS
    }

    fun evaluate(
        manifest: AppUpdateManifest,
        currentVersionCode: Int,
        deviceSdk: Int,
        ignoredVersionCode: Int,
        manual: Boolean,
    ): Decision {
        if (manifest.versionCode <= currentVersionCode) {
            return Decision.UpToDate
        }
        if (deviceSdk < manifest.minSdk) {
            return Decision.SdkTooLow
        }
        if (!manual && !manifest.forceUpdate && manifest.versionCode == ignoredVersionCode) {
            return Decision.Ignored
        }
        return Decision.Available(manifest)
    }
}
