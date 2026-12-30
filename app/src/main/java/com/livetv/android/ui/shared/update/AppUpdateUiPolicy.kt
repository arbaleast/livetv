package com.livetv.android.ui.shared.update

import com.livetv.android.data.update.AppUpdateCoordinator
import java.util.Locale
import kotlin.math.roundToInt

/** 手机设置页「检查更新」行可直接展示的更新摘要。 */
sealed interface AppUpdateSettingsSummary {
    data class Downloading(
        val percent: Int,
        val speedBytesPerSec: Long,
    ) : AppUpdateSettingsSummary

    data object Ready : AppUpdateSettingsSummary
}

/** 手机更新 BottomSheet 在默认/展开态下的高度与日志溢出判定。 */
data class MobileSheetLayout(
    val sheetHeightPx: Int,
    val logViewportHeightPx: Int,
    val defaultSheetHeightPx: Int,
    val expandedSheetHeightPx: Int,
    val defaultLogOverflows: Boolean,
    val showExpandAction: Boolean,
)

/**
 * 应用更新界面的纯 Kotlin 展示策略：BottomSheet 高度占比、字节与速率文案、
 * 设置页摘要映射与导出文件名。
 */
object AppUpdateUiPolicy {

    const val MOBILE_SHEET_DEFAULT_FRACTION = 0.74f
    const val MOBILE_SHEET_EXPANDED_FRACTION = 0.91f
    const val MOBILE_SHEET_MIN_LOG_VIEWPORT_DP = 80

    private const val KIB = 1024.0
    private const val MIB = 1024.0 * 1024.0
    private const val GIB = 1024.0 * 1024.0 * 1024.0

    fun mobileSheetLayout(
        availableHeightPx: Int,
        fixedHeightPx: Int,
        changelogContentHeightPx: Int,
        minLogViewportPx: Int,
        expanded: Boolean,
    ): MobileSheetLayout {
        val available = availableHeightPx.coerceAtLeast(0)
        val fixed = fixedHeightPx.coerceAtLeast(0)
        val content = changelogContentHeightPx.coerceAtLeast(0)
        val minLogViewport = minLogViewportPx.coerceAtLeast(0)

        val maxDefaultSheet = (available * MOBILE_SHEET_DEFAULT_FRACTION)
            .roundToInt()
            .coerceIn(0, available)
        val minContentSheet = (fixed + minLogViewport).coerceIn(0, available)
        val defaultUpper = maxOf(maxDefaultSheet, minContentSheet).coerceIn(0, available)
        val defaultLower = minOf(minContentSheet, defaultUpper)
        val naturalSheet = fixed + content
        val defaultSheet = naturalSheet.coerceIn(defaultLower, defaultUpper)
        val defaultLogViewport = (defaultSheet - fixed).coerceAtLeast(0)
        val defaultOverflow = content > defaultLogViewport

        val expandedTarget = (available * MOBILE_SHEET_EXPANDED_FRACTION)
            .roundToInt()
            .coerceIn(0, available)
        val expandedSheet = maxOf(expandedTarget, defaultSheet).coerceIn(0, available)
        val expandedLogViewport = (expandedSheet - fixed).coerceAtLeast(0)

        return MobileSheetLayout(
            sheetHeightPx = if (expanded) expandedSheet else defaultSheet,
            logViewportHeightPx = if (expanded) expandedLogViewport else defaultLogViewport,
            defaultSheetHeightPx = defaultSheet,
            expandedSheetHeightPx = expandedSheet,
            defaultLogOverflows = defaultOverflow,
            showExpandAction = expanded || defaultOverflow,
        )
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < KIB -> "$safe B"
            safe < MIB -> String.format(Locale.US, "%.1f KB", safe / KIB)
            safe < GIB -> String.format(Locale.US, "%.1f MB", safe / MIB)
            else -> String.format(Locale.US, "%.1f GB", safe / GIB)
        }
    }

    fun formatSpeed(bytesPerSecond: Long): String {
        val safe = bytesPerSecond.coerceAtLeast(0L)
        return when {
            safe < MIB -> String.format(Locale.US, "%.1f KB/s", safe / KIB)
            safe < GIB -> String.format(Locale.US, "%.1f MB/s", safe / MIB)
            else -> String.format(Locale.US, "%.1f GB/s", safe / GIB)
        }
    }

    fun settingsSummary(state: AppUpdateCoordinator.State): AppUpdateSettingsSummary? = when (state) {
        is AppUpdateCoordinator.State.Downloading ->
            AppUpdateSettingsSummary.Downloading(state.progressPercent, state.speedBytesPerSec)
        is AppUpdateCoordinator.State.ReadyToInstall -> AppUpdateSettingsSummary.Ready
        is AppUpdateCoordinator.State.Available ->
            state.cachedApkFile?.let { AppUpdateSettingsSummary.Ready }
        else -> null
    }

    fun exportFileName(versionName: String): String {
        val safe = versionName.trim()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.')
            .ifEmpty { "unknown" }
        return "livetv-$safe-release.apk"
    }
}
