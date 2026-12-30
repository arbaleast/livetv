package com.livetv.android.ui.shared.update

import com.livetv.android.data.update.AppUpdateCoordinator
import com.livetv.android.data.update.AppUpdateManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppUpdateUiPolicyTest {

    private val manifest = AppUpdateManifest(
        schemaVersion = 1,
        versionCode = 5,
        versionName = "2026.12.30",
        minSdk = 28,
        forceUpdate = false,
        changelog = "",
        apkUrl = "https://cdn.example.com/app.apk",
        mirrors = emptyList(),
        sizeBytes = 1024L,
        sha256 = "a".repeat(64),
    )

    @Test
    fun `short log fits content below the default cap and hides expand action`() {
        assertTrue(AppUpdateUiPolicy.MOBILE_SHEET_DEFAULT_FRACTION in 0.72f..0.76f)
        assertTrue(AppUpdateUiPolicy.MOBILE_SHEET_EXPANDED_FRACTION in 0.90f..0.92f)

        val layout = AppUpdateUiPolicy.mobileSheetLayout(
            availableHeightPx = 1000,
            fixedHeightPx = 300,
            changelogContentHeightPx = 120,
            minLogViewportPx = 80,
            expanded = false,
        )

        assertEquals(420, layout.sheetHeightPx)
        assertEquals(120, layout.logViewportHeightPx)
        assertTrue(layout.sheetHeightPx < 740)
        assertFalse(layout.defaultLogOverflows)
        assertFalse(layout.showExpandAction)

        val oneLine = AppUpdateUiPolicy.mobileSheetLayout(
            availableHeightPx = 1000,
            fixedHeightPx = 300,
            changelogContentHeightPx = 20,
            minLogViewportPx = 80,
            expanded = false,
        )
        assertEquals(380, oneLine.sheetHeightPx)
        assertFalse(oneLine.defaultLogOverflows)
        assertFalse(oneLine.showExpandAction)
    }

    @Test
    fun `long log caps the default height and expands to the near full screen fraction`() {
        val defaultLayout = AppUpdateUiPolicy.mobileSheetLayout(
            availableHeightPx = 1000,
            fixedHeightPx = 300,
            changelogContentHeightPx = 2000,
            minLogViewportPx = 80,
            expanded = false,
        )
        assertEquals(740, defaultLayout.sheetHeightPx)
        assertEquals(440, defaultLayout.logViewportHeightPx)
        assertTrue(defaultLayout.defaultLogOverflows)
        assertTrue(defaultLayout.showExpandAction)

        val expandedLayout = AppUpdateUiPolicy.mobileSheetLayout(
            availableHeightPx = 1000,
            fixedHeightPx = 300,
            changelogContentHeightPx = 2000,
            minLogViewportPx = 80,
            expanded = true,
        )
        assertEquals(910, expandedLayout.sheetHeightPx)
        assertEquals(610, expandedLayout.logViewportHeightPx)
        assertEquals(740, expandedLayout.defaultSheetHeightPx)
        assertEquals(910, expandedLayout.expandedSheetHeightPx)
        assertTrue(expandedLayout.defaultLogOverflows)
        assertTrue(expandedLayout.showExpandAction)
    }

    @Test
    fun `short log in expanded state keeps the collapse action available`() {
        val layout = AppUpdateUiPolicy.mobileSheetLayout(
            availableHeightPx = 1000,
            fixedHeightPx = 300,
            changelogContentHeightPx = 80,
            minLogViewportPx = 80,
            expanded = true,
        )
        assertEquals(910, layout.sheetHeightPx)
        assertFalse(layout.defaultLogOverflows)
        assertTrue(layout.showExpandAction)
    }

    @Test
    fun `tiny viewport keeps the sheet inside available height and never cuts the action area`() {
        val fittingMinLog = AppUpdateUiPolicy.mobileSheetLayout(
            availableHeightPx = 360,
            fixedHeightPx = 260,
            changelogContentHeightPx = 1000,
            minLogViewportPx = 80,
            expanded = false,
        )
        assertEquals(340, fittingMinLog.sheetHeightPx)
        assertEquals(80, fittingMinLog.logViewportHeightPx)
        assertTrue(fittingMinLog.sheetHeightPx <= 360)
        assertTrue(fittingMinLog.sheetHeightPx >= 260)
        assertTrue(fittingMinLog.showExpandAction)

        val exhaustedViewport = AppUpdateUiPolicy.mobileSheetLayout(
            availableHeightPx = 300,
            fixedHeightPx = 240,
            changelogContentHeightPx = 1000,
            minLogViewportPx = 80,
            expanded = false,
        )
        assertEquals(300, exhaustedViewport.sheetHeightPx)
        assertTrue(exhaustedViewport.logViewportHeightPx >= 0)
        assertTrue(exhaustedViewport.sheetHeightPx <= 300)
        assertTrue(exhaustedViewport.sheetHeightPx >= 240)

        val expanded = AppUpdateUiPolicy.mobileSheetLayout(
            availableHeightPx = 300,
            fixedHeightPx = 240,
            changelogContentHeightPx = 1000,
            minLogViewportPx = 80,
            expanded = true,
        )
        assertTrue(expanded.sheetHeightPx <= 300)
        assertTrue(expanded.sheetHeightPx >= exhaustedViewport.sheetHeightPx)
        assertTrue(expanded.logViewportHeightPx >= 0)
    }

    @Test
    fun `bytes and speed are formatted with binary units`() {
        assertEquals("0 B", AppUpdateUiPolicy.formatBytes(0L))
        assertEquals("512 B", AppUpdateUiPolicy.formatBytes(512L))
        assertEquals("1.5 KB", AppUpdateUiPolicy.formatBytes(1536L))
        assertEquals("12.4 MB", AppUpdateUiPolicy.formatBytes((12.4 * 1024.0 * 1024.0).toLong()))
        assertEquals("1.0 GB", AppUpdateUiPolicy.formatBytes(1024L * 1024L * 1024L))

        assertEquals("0.0 KB/s", AppUpdateUiPolicy.formatSpeed(0L))
        assertEquals("1.0 KB/s", AppUpdateUiPolicy.formatSpeed(1024L))
        assertEquals("1.5 MB/s", AppUpdateUiPolicy.formatSpeed((1.5 * 1024.0 * 1024.0).toLong()))
        assertEquals("1.0 GB/s", AppUpdateUiPolicy.formatSpeed(1024L * 1024L * 1024L))
    }

    @Test
    fun `settings summary maps downloading cached and ready states`() {
        val downloading = AppUpdateUiPolicy.settingsSummary(
            AppUpdateCoordinator.State.Downloading(
                manifest = manifest,
                progressPercent = 42,
                downloadedBytes = 100L,
                totalBytes = 200L,
                mirrorIndex = 1,
                mirrorCount = 3,
                speedBytesPerSec = 1_048_576L,
            ),
        )
        assertEquals(AppUpdateSettingsSummary.Downloading(42, 1_048_576L), downloading)
        assertEquals(
            AppUpdateSettingsSummary.Ready,
            AppUpdateUiPolicy.settingsSummary(
                AppUpdateCoordinator.State.Available(manifest, File("/tmp/update-5.apk")),
            ),
        )
        assertEquals(
            AppUpdateSettingsSummary.Ready,
            AppUpdateUiPolicy.settingsSummary(
                AppUpdateCoordinator.State.ReadyToInstall(manifest, File("/tmp/update-5.apk")),
            ),
        )
        assertNull(AppUpdateUiPolicy.settingsSummary(AppUpdateCoordinator.State.Available(manifest)))
        assertNull(AppUpdateUiPolicy.settingsSummary(AppUpdateCoordinator.State.Idle))
    }

    @Test
    fun `export file name is normalized and keeps the release suffix`() {
        assertEquals(
            "livetv-2026.12.30-release.apk",
            AppUpdateUiPolicy.exportFileName(" 2026.12.30 "),
        )
        assertEquals(
            "livetv-2026_12_30-release.apk",
            AppUpdateUiPolicy.exportFileName("2026/12:30"),
        )
        assertEquals(
            "livetv-unknown-release.apk",
            AppUpdateUiPolicy.exportFileName(" "),
        )
    }
}
