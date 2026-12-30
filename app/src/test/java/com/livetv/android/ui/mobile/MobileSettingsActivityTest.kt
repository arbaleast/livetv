package com.livetv.android.ui.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 手机端全屏设置页守卫：Manifest 注册、通用行模板、既有偏好键复用与入口替换。
 */
class MobileSettingsActivityTest {

    private fun res(path: String): String =
        File("src/main/res/$path").also { assertTrue("缺少 $path", it.isFile) }.readText(Charsets.UTF_8)

    private fun source(relativePath: String): String =
        File("src/main/java/com/livetv/android/ui/mobile/$relativePath")
            .also { assertTrue("缺少 $relativePath", it.isFile) }
            .readText(Charsets.UTF_8)

    @Test
    fun `manifest registers full screen settings activity with resize and mobile theme`() {
        val manifest = File("src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        val block = manifest
            .substringAfter("android:name=\".ui.mobile.MobileSettingsActivity\"")
            .substringBefore("/>")
        assertTrue(block.contains("android:exported=\"false\""))
        assertTrue(block.contains("android:theme=\"@style/Theme.LiveTv.Mobile\""))
        assertTrue(block.contains("android:windowSoftInputMode=\"adjustResize\""))
        assertFalse("设置页不得锁死方向", block.contains("android:screenOrientation"))
    }

    @Test
    fun `reusable row templates use 36dp badge and clickable containers`() {
        val valueRow = res("layout/item_settings_value_row.xml")
        val switchRow = res("layout/item_settings_switch_row.xml")
        for (row in listOf(valueRow, switchRow)) {
            assertTrue(row.contains("android:layout_width=\"36dp\""))
            assertTrue(row.contains("android:layout_height=\"36dp\""))
            assertTrue(row.contains("@drawable/bg_settings_icon_badge"))
            assertTrue(row.contains("android:background=\"?attr/selectableItemBackground\""))
            assertTrue(row.contains("android:clickable=\"true\""))
            assertTrue(row.contains("android:minHeight=\"72dp\""))
        }
        assertTrue(valueRow.contains("@+id/settingsValueSubtitle"))
        assertTrue(valueRow.contains("@+id/settingsValueChevron"))
        assertTrue(switchRow.contains("@+id/settingsSwitchDescription"))
        assertTrue(switchRow.contains("androidx.appcompat.widget.SwitchCompat"))
    }

    @Test
    fun `settings page uses scroll view insets and capped centered column`() {
        val layout = res("layout/activity_mobile_settings.xml")
        assertTrue(layout.contains("androidx.core.widget.NestedScrollView"))
        assertTrue(layout.contains("android:fillViewport=\"true\""))
        assertTrue(layout.contains("@+id/btnSettingsBack"))
        val activity = source("MobileSettingsActivity.kt")
        assertTrue(activity.contains("WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()"))
        assertTrue(activity.contains("WindowInsetsCompat.Type.ime()"))
        assertTrue(activity.contains("R.dimen.mobile_settings_max_width"))
        assertTrue(activity.contains("clipToOutline = true"))
        assertTrue(activity.contains("R.drawable.bg_settings_card"))
        assertTrue(activity.contains("MobileAppDialogs.showForm"))
        val dialogs = source("MobileAppDialogs.kt")
        assertTrue(dialogs.contains("ScrollView(context)"))
        assertTrue(dialogs.contains("WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE"))
        assertFalse("禁止展示未实现假开关", activity.contains("敬请期待"))
        assertFalse("禁止引入 Compose", activity.contains("androidx.compose"))
    }

    @Test
    fun `settings page reuses existing preference keys and playback entry points`() {
        val activity = source("MobileSettingsActivity.kt")
        assertTrue(activity.contains("PlayerUiPreferences.getVideoEnhanceMode(this)"))
        assertTrue(activity.contains("PlayerUiPreferences.setVideoEnhanceMode(this, mode)"))
        assertTrue(activity.contains("PlayerUiPreferences.getVodVideoEnhanceMode(this)"))
        assertTrue(activity.contains("PlayerUiPreferences.setVodVideoEnhanceMode(this, mode)"))
        assertTrue(activity.contains("PlayerUiPreferences.isAdAutoMuteEnabled(this)"))
        assertTrue(activity.contains("PlayerUiPreferences.setAdAutoMuteEnabled(this, enabled)"))
        assertTrue(activity.contains("PlayerUiPreferences.getLoadingCharacterStyle(this)"))
        assertTrue(activity.contains("PlayerUiPreferences.setLoadingCharacterStyle(this, styles[which])"))
        assertTrue(activity.contains("VodHostWiring.metadataConfigStore(this)"))
        assertTrue(activity.contains("VodMetadataConfigStore.sanitizeBaseUrl(rawProxy)"))
        assertTrue(activity.contains("VodPlaybackDiagnosticsDialog.show(this)"))
        assertTrue(activity.contains("arrayOf(VideoEnhanceMode.OFF, VideoEnhanceMode.STANDARD, VideoEnhanceMode.STRONG)"))
    }

    @Test
    fun `mobile entry launches settings activity and tv dialog stays intact`() {
        val main = source("MobileMainActivity.kt")
        assertTrue(main.contains("settingsLauncher.launch(MobileSettingsActivity.createIntent(this))"))
        assertTrue(main.contains("MobileSettingsActivity.EXTRA_TMDB_CONFIG_CHANGED"))
        assertTrue(main.contains("refreshVodEntryState()"))
        assertFalse("手机主页不得再直接打开旧设置弹窗", main.contains("VodMetadataSettingsDialog.show"))
        val tv = File("src/main/java/com/livetv/android/ui/MainBrowseFragment.kt").readText(Charsets.UTF_8)
        assertTrue("电视端设置弹窗必须保留", tv.contains("TvAction.VOD_SETTINGS -> VodMetadataSettingsDialog.show"))
        val dialog = File("src/main/java/com/livetv/android/ui/vod/VodMetadataSettingsDialog.kt").readText(Charsets.UTF_8)
        assertTrue(dialog.contains("PlayerUiPreferences.setLoadingCharacterStyle(context, style)"))
    }

    @Test
    fun `vod media cache row formats usage and launches cache management`() {
        assertEquals("0 MB", VodCacheSettingsUi.formatSpace(0L))
        assertEquals("0 MB", VodCacheSettingsUi.formatSpace(12L * 1024L))
        assertEquals("12.4 MB", VodCacheSettingsUi.formatSpace((12.4 * 1024.0 * 1024.0).toLong()))

        val activity = source("MobileSettingsActivity.kt")
        val strings = res("values/strings.xml")
        assertTrue(strings.contains("<string name=\"mobile_cache_mgmt_title\">缓存管理</string>"))
        assertTrue(activity.contains("titleRes = R.string.mobile_cache_mgmt_title"))
        assertTrue(activity.contains("subtitle = { VodCacheSettingsUi.formatSpace(vodCacheBytes) }"))
        assertTrue(activity.contains("MobileCacheManagementActivity.createIntent(this)"))
        assertTrue(activity.contains("refreshVodCacheSpace()"))
        assertTrue(activity.contains("AppCacheManager(this).queryOverviewSnapshot().totalBytes"))
        assertTrue(activity.contains("cacheIoExecutor.execute"))
        assertTrue(activity.contains("binding.mobileSettingsRoot.post"))
    }

    @Test
    fun `app update group exposes manual check and auto check switch bound to real preferences`() {
        val activity = source("MobileSettingsActivity.kt")
        val strings = res("values/strings.xml")
        assertTrue(strings.contains("<string name=\"mobile_settings_group_app_update\">应用更新</string>"))
        assertTrue(strings.contains("<string name=\"mobile_settings_check_update_title\">检查更新</string>"))
        assertTrue(strings.contains("<string name=\"mobile_settings_auto_check_update_title\">自动检查更新</string>"))

        assertTrue(activity.contains("addGroup(R.string.mobile_settings_group_app_update)"))
        assertTrue(activity.contains("R.string.mobile_settings_check_update_version"))
        assertTrue(activity.contains("BuildConfig.VERSION_NAME"))
        assertTrue(activity.contains("if (!updateFlow.reconnectIfActive())"))
        assertTrue(activity.contains("updateFlow.checkManual()"))
        assertTrue(activity.contains("AppUpdateUiPolicy.settingsSummary"))
        assertTrue(activity.contains("updateRowSummary()"))
        assertTrue(activity.contains("repeatOnLifecycle(Lifecycle.State.STARTED)"))
        assertTrue(activity.contains("updateFlow.attach(lifecycleScope)"))
        assertTrue(activity.contains("PlayerUiPreferences.isAutoCheckUpdateEnabled(this)"))
        assertTrue(activity.contains("PlayerUiPreferences.setAutoCheckUpdateEnabled(this, enabled)"))
        assertTrue(
            "设置页需在 onResume/onDestroy 转发更新编排器的宿主生命周期",
            activity.contains("updateFlow.onHostResumed()") && activity.contains("updateFlow.onHostDestroyed()"),
        )
        assertTrue(activity.contains("AppUpdateFlowController"))
        assertTrue(activity.contains("MobileUpdateDialog"))
        assertTrue(activity.contains("ActivityResultContracts.CreateDocument(ApkInstaller.APK_MIME_TYPE)"))
        assertTrue(activity.contains("ApkInstaller.exportApkToUri"))
    }

    @Test
    fun `settings page wires backup controller and switch row in-place refresh`() {
        val activity = source("MobileSettingsActivity.kt")
        assertTrue(activity.contains("MobileSettingsBackupController(this)"))
        assertTrue(activity.contains("backupController.launchExport()"))
        assertTrue(activity.contains("backupController.launchImport()"))
        assertTrue(activity.contains("backupController.release()"))
        assertTrue(activity.contains("summaryRefreshers += { switch.isChecked = isChecked() }"))
        val controller = source("MobileSettingsBackupController.kt")
        assertTrue(controller.contains("ActivityResultContracts.CreateDocument(\"application/json\")"))
        assertTrue(controller.contains("ActivityResultContracts.OpenDocument()"))
        assertTrue(controller.contains("ActivityNotFoundException"))
        assertTrue(controller.contains("MobileAppDialogs.showConfirm"))
    }
}
