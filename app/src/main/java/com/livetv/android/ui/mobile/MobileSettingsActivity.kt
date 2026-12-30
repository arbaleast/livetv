package com.livetv.android.ui.mobile

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.util.UnstableApi
import com.livetv.android.R
import com.livetv.android.BuildConfig
import com.livetv.android.LiveTvApplication
import com.livetv.android.databinding.ActivityMobileSettingsBinding
import com.livetv.android.data.update.AppUpdateManifest
import com.livetv.android.data.vod.DoubanOfflineMapFailureReason
import com.livetv.android.data.vod.DoubanOfflineMapUpdateResult
import com.livetv.android.data.vod.DoubanTransportMode
import com.livetv.android.data.vod.OfflineMapMetadata
import com.livetv.android.data.vod.VodMetadataConfigStore
import com.livetv.android.media.VodCacheClearResult
import com.livetv.android.media.VodMediaCache
import com.livetv.android.ui.player.VideoEnhanceUiText
import com.livetv.android.ui.shared.DefaultHomePage
import com.livetv.android.ui.shared.PlayerUiPreferences
import com.livetv.android.ui.shared.playerloading.LoadingCharacterStyle
import com.livetv.android.ui.shared.update.AppUpdateFlowController
import com.livetv.android.ui.shared.update.AppUpdateInstallGateway
import com.livetv.android.ui.shared.update.AppUpdateInstallResult
import com.livetv.android.ui.shared.update.AppUpdateSettingsSummary
import com.livetv.android.ui.shared.update.AppUpdateToast
import com.livetv.android.ui.shared.update.AppUpdateUiPolicy
import com.livetv.android.ui.vod.VodHostWiring
import com.livetv.android.ui.vod.VodPlaybackDiagnosticsDialog
import com.livetv.android.util.VideoEnhanceMode
import com.livetv.android.util.ApkInstaller
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 手机端全屏设置页：顶栏返回 + 分组卡片 + 两套通用行模板。
 *
 * 所有选项复用既有偏好键与播放页读取入口；新分组只需调用 [addGroup] 并追加通用行，
 * 无需改动卡片圆角、分隔线或滚动容器。
 */
@androidx.annotation.OptIn(UnstableApi::class)
class MobileSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMobileSettingsBinding
    private lateinit var backupController: MobileSettingsBackupController
    private val summaryRefreshers = mutableListOf<() -> Unit>()
    private val cacheIoExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "livetv-settings-cache-io").apply { isDaemon = true }
    }
    @Volatile
    private var vodCacheBytes: Long = 0L
    private var updateDialog: MobileUpdateDialog? = null
    private var updateRowSubtitle: TextView? = null
    private var pendingExportApk: File? = null

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        updateFlow.onHostResumed()
    }

    private val exportApkLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument(ApkInstaller.APK_MIME_TYPE),
    ) { uri ->
        val apk = pendingExportApk
        pendingExportApk = null
        if (uri != null && apk != null) {
            exportUpdateApkToUri(apk, uri)
        }
    }

    private val updateFlow: AppUpdateFlowController by lazy {
        AppUpdateFlowController(
            coordinator = (application as LiveTvApplication).appUpdateCoordinator,
            currentVersionName = BuildConfig.VERSION_NAME,
            installGateway = object : AppUpdateInstallGateway {
                override fun resolvePendingApk(path: String?): File? =
                    ApkInstaller.resolvePendingApkInUpdatesDir(this@MobileSettingsActivity, path)

                override fun canRequestPackageInstalls(): Boolean =
                    ApkInstaller.canRequestPackageInstalls(this@MobileSettingsActivity)

                override fun installApk(apkFile: File): Boolean =
                    ApkInstaller.installApk(this@MobileSettingsActivity, apkFile)

                override fun installOrRequestPermission(apkFile: File): AppUpdateInstallResult =
                    when (ApkInstaller.installOrRequestPermission(
                        context = this@MobileSettingsActivity,
                        apkFile = apkFile,
                        launchPermissionSettings = { intent -> installPermissionLauncher.launch(intent) },
                    )) {
                        ApkInstaller.InstallActionResult.LAUNCHED_INSTALLER ->
                            AppUpdateInstallResult.LAUNCHED_INSTALLER
                        ApkInstaller.InstallActionResult.REQUESTED_PERMISSION ->
                            AppUpdateInstallResult.REQUESTED_PERMISSION
                        ApkInstaller.InstallActionResult.SIGNATURE_MISMATCH ->
                            AppUpdateInstallResult.SIGNATURE_MISMATCH
                        ApkInstaller.InstallActionResult.FAILED ->
                            AppUpdateInstallResult.FAILED
                    }
            },
            showDialog = { manifest, onInstallReady, _ ->
                showMobileUpdateDialog(manifest, onInstallReady)
            },
            dismissDialog = {
                updateDialog?.dismiss()
                updateDialog = null
            },
            showToast = { event -> showUpdateToast(event) },
            isHostAlive = { !isFinishing && !isDestroyed },
            renderDialogState = { state -> updateDialog?.renderState(state) },
            showSignatureMismatch = { apk -> updateDialog?.renderSignatureMismatch(apk) },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMobileSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        pendingExportApk = ApkInstaller.resolvePendingApkInUpdatesDir(
            this,
            savedInstanceState?.getString(KEY_PENDING_EXPORT_APK_PATH),
        )
        backupController = MobileSettingsBackupController(this) { tmdbChanged ->
            summaryRefreshers.forEach { it() }
            if (tmdbChanged) notifyTmdbConfigChanged()
        }
        applyEdgeToEdgeInsets()
        binding.btnSettingsBack.setOnClickListener { finish() }
        updateFlow.attach(lifecycleScope)
        buildSettings()
        observeUpdateSummary()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PENDING_EXPORT_APK_PATH, pendingExportApk?.absolutePath)
    }

    override fun onResume() {
        super.onResume()
        summaryRefreshers.forEach { it() }
        refreshVodCacheSpace()
        updateFlow.onHostResumed()
    }

    override fun onDestroy() {
        backupController.release()
        cacheIoExecutor.shutdownNow()
        updateFlow.onHostDestroyed()
        super.onDestroy()
    }

    private fun applyEdgeToEdgeInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val horizontalMargin = resources.getDimensionPixelSize(R.dimen.mobile_home_grid_content_edge)
        val topBreathing = resources.getDimensionPixelSize(R.dimen.mobile_home_top_header_breathing)
        val bottomBreathing = resources.getDimensionPixelSize(R.dimen.mobile_settings_bottom_padding)
        val maxColumnWidth = resources.getDimensionPixelSize(R.dimen.mobile_settings_max_width)
        ViewCompat.setOnApplyWindowInsetsListener(binding.mobileSettingsRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.mobileSettingsContent.setPadding(
                horizontalMargin + bars.left,
                topBreathing + bars.top,
                horizontalMargin + bars.right,
                bottomBreathing + maxOf(bars.bottom, ime.bottom),
            )
            val availableWidth = resources.displayMetrics.widthPixels - bars.left - bars.right -
                2 * horizontalMargin
            binding.mobileSettingsColumn.updateLayoutParams<ViewGroup.LayoutParams> {
                width = min(availableWidth, maxColumnWidth)
            }
            insets
        }
        ViewCompat.requestApplyInsets(binding.mobileSettingsRoot)
    }

    private fun buildSettings() {
        val metadataStore = VodHostWiring.metadataConfigStore(this)
        addCard { card ->
            addValueRow(
                card = card,
                iconRes = R.drawable.ic_vod_entry,
                titleRes = R.string.mobile_settings_tmdb_title,
                subtitle = { tmdbSummaryText(metadataStore) },
                onClick = { showTmdbEditor(metadataStore) },
            )
            addValueRow(
                card = card,
                iconRes = R.drawable.ic_vod_entry,
                titleRes = R.string.mobile_settings_douban_title,
                subtitle = { doubanSourceSummaryText(metadataStore) },
                onClick = { showDoubanSourceEditor(metadataStore) },
            )
        }

        addGroup(R.string.mobile_settings_group_playback) { card ->
            addValueRow(
                card = card,
                iconRes = R.drawable.ic_player_enhance,
                titleRes = R.string.mobile_settings_live_enhance_title,
                subtitle = {
                    enhanceSummary(
                        PlayerUiPreferences.getVideoEnhanceMode(this),
                        R.string.mobile_settings_live_enhance_desc,
                    )
                },
                onClick = {
                    showEnhanceChooser(
                        R.string.mobile_settings_live_enhance_title,
                        PlayerUiPreferences.getVideoEnhanceMode(this),
                    ) { mode -> PlayerUiPreferences.setVideoEnhanceMode(this, mode) }
                },
            )
            addValueRow(
                card = card,
                iconRes = R.drawable.ic_home_play_ring,
                titleRes = R.string.mobile_settings_vod_enhance_title,
                subtitle = {
                    enhanceSummary(
                        PlayerUiPreferences.getVodVideoEnhanceMode(this),
                        R.string.mobile_settings_vod_enhance_desc,
                    )
                },
                onClick = {
                    showEnhanceChooser(
                        R.string.mobile_settings_vod_enhance_title,
                        PlayerUiPreferences.getVodVideoEnhanceMode(this),
                    ) { mode -> PlayerUiPreferences.setVodVideoEnhanceMode(this, mode) }
                },
            )
            addSwitchRow(
                card = card,
                iconRes = R.drawable.ic_player_volume_off,
                titleRes = R.string.mobile_settings_ad_mute_title,
                description = getString(R.string.mobile_settings_ad_mute_desc),
                isChecked = { PlayerUiPreferences.isAdAutoMuteEnabled(this) },
                onCheckedChange = { enabled -> PlayerUiPreferences.setAdAutoMuteEnabled(this, enabled) },
            )
        }

        addGroup(R.string.mobile_settings_group_appearance) { card ->
            addValueRow(
                card = card,
                iconRes = R.drawable.ic_home_settings,
                titleRes = R.string.mobile_settings_default_home_title,
                subtitle = { defaultHomePageSummary(metadataStore) },
                onClick = { showDefaultHomePageChooser() },
                enabled = { metadataStore.isConfigured() },
            )
            addValueRow(
                card = card,
                iconRes = R.drawable.ic_home_settings,
                titleRes = R.string.mobile_settings_loading_style_title,
                subtitle = { loadingStyleSummary() },
                onClick = { showLoadingStyleChooser() },
            )
        }

        addGroup(R.string.mobile_settings_group_tools) { card ->
            addValueRow(
                card = card,
                iconRes = R.drawable.ic_player_info,
                titleRes = R.string.vod_settings_diagnostics,
                subtitle = { getString(R.string.mobile_settings_diagnostics_desc) },
                onClick = { VodPlaybackDiagnosticsDialog.show(this) },
            )
            addValueRow(
                card = card,
                iconRes = R.drawable.ic_player_refresh,
                titleRes = R.string.mobile_cache_mgmt_title,
                subtitle = { VodCacheSettingsUi.formatSpace(vodCacheBytes) },
                onClick = { startActivity(MobileCacheManagementActivity.createIntent(this)) },
            )
            addValueRow(
                card = card,
                iconRes = R.drawable.ic_home_settings,
                titleRes = R.string.mobile_settings_backup_export_title,
                subtitle = { getString(R.string.mobile_settings_backup_export_desc) },
                onClick = { backupController.launchExport() },
            )
            addValueRow(
                card = card,
                iconRes = R.drawable.ic_home_settings,
                titleRes = R.string.mobile_settings_backup_import_title,
                subtitle = { getString(R.string.mobile_settings_backup_import_desc) },
                onClick = { backupController.launchImport() },
            )
        }

        addGroup(R.string.mobile_settings_group_app_update) { card ->
            updateRowSubtitle = addValueRow(
                card = card,
                iconRes = R.drawable.ic_player_refresh,
                titleRes = R.string.mobile_settings_check_update_title,
                subtitle = { updateRowSummary() },
                onClick = {
                    if (!updateFlow.reconnectIfActive()) {
                        updateFlow.checkManual()
                    }
                },
            )
            addSwitchRow(
                card = card,
                iconRes = R.drawable.ic_home_settings,
                titleRes = R.string.mobile_settings_auto_check_update_title,
                description = getString(R.string.mobile_settings_auto_check_update_desc),
                isChecked = { PlayerUiPreferences.isAutoCheckUpdateEnabled(this) },
                onCheckedChange = { enabled ->
                    PlayerUiPreferences.setAutoCheckUpdateEnabled(this, enabled)
                },
            )
        }
    }

    private fun observeUpdateSummary() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                (application as LiveTvApplication).appUpdateCoordinator.state.collect {
                    updateRowSubtitle?.text = updateRowSummary()
                }
            }
        }
    }

    private fun updateRowSummary(): String {
        val state = (application as LiveTvApplication).appUpdateCoordinator.state.value
        return when (val summary = AppUpdateUiPolicy.settingsSummary(state)) {
            is AppUpdateSettingsSummary.Downloading -> getString(
                R.string.update_settings_downloading_summary,
                summary.percent,
                AppUpdateUiPolicy.formatSpeed(summary.speedBytesPerSec),
            )
            AppUpdateSettingsSummary.Ready -> getString(R.string.update_settings_ready_summary)
            null -> getString(R.string.mobile_settings_check_update_version, BuildConfig.VERSION_NAME)
        }
    }

    private fun showUpdateToast(event: AppUpdateToast) {
        when (event) {
            AppUpdateToast.Checking -> toast(getString(R.string.update_checking))
            is AppUpdateToast.UpToDate ->
                toast(getString(R.string.update_up_to_date, event.versionName))
            AppUpdateToast.NotConfigured -> toast(getString(R.string.update_url_not_configured))
            is AppUpdateToast.CheckFailed ->
                toast(getString(R.string.update_check_failed, event.reason), long = true)
            AppUpdateToast.InstallPermissionRequired ->
                toast(getString(R.string.update_install_permission_hint), long = true)
            AppUpdateToast.InstallFailed ->
                toast(getString(R.string.update_install_failed_hint), long = true)
        }
    }

    private fun toast(message: String, long: Boolean = false) {
        Toast.makeText(this, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

    private fun showMobileUpdateDialog(manifest: AppUpdateManifest, onInstallReady: (File) -> Unit) {
        updateDialog?.dismiss()
        lateinit var dlg: MobileUpdateDialog
        val app = application as LiveTvApplication
        dlg = MobileUpdateDialog(
            context = this,
            manifest = manifest,
            currentVersionName = BuildConfig.VERSION_NAME,
            onStartDownload = {
                app.appUpdateCoordinator.startDownload(manifest) { state ->
                    if (!isFinishing && !isDestroyed) dlg.renderState(state)
                }
            },
            onCancelDownload = { app.appUpdateCoordinator.cancelDownload() },
            onIgnoreVersion = { versionCode -> app.appUpdateCoordinator.ignoreVersion(versionCode) },
            onReadyToInstall = onInstallReady,
            onExitApp = { finishAffinity() },
            onShareApk = { apk -> shareUpdateApk(apk, manifest) },
            onExportApk = { apk -> requestExportUpdateApk(apk, manifest) },
            onBackgroundDownload = {
                toast(getString(R.string.update_background_download_hint))
            },
        )
        updateDialog = dlg
        dlg.show()
    }

    private fun shareUpdateApk(apkFile: File, manifest: AppUpdateManifest) {
        val displayName = AppUpdateUiPolicy.exportFileName(manifest.versionName)
        val intent = ApkInstaller.createShareIntent(this, apkFile, displayName)
        if (intent == null) {
            toast(getString(R.string.update_share_unavailable), long = true)
            return
        }
        startActivity(Intent.createChooser(intent, getString(R.string.update_action_share_package)))
    }

    private fun requestExportUpdateApk(apkFile: File, manifest: AppUpdateManifest) {
        pendingExportApk = apkFile
        exportApkLauncher.launch(AppUpdateUiPolicy.exportFileName(manifest.versionName))
    }

    private fun exportUpdateApkToUri(apkFile: File, targetUri: Uri) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                ApkInstaller.exportApkToUri(this@MobileSettingsActivity, apkFile, targetUri)
            }
            if (isFinishing || isDestroyed) return@launch
            val success = result == ApkInstaller.ExportResult.SUCCESS
            toast(
                getString(if (success) R.string.update_export_success else R.string.update_export_failed),
                long = !success,
            )
        }
    }

    private fun addGroup(titleRes: Int, configure: (LinearLayout) -> Unit) {
        binding.mobileSettingsGroups.addView(
            TextView(this).apply {
                text = getString(titleRes)
                setTextColor(ContextCompat.getColor(this@MobileSettingsActivity, R.color.mobile_text_secondary))
                textSize = 12f
                setPadding(dp(4), dp(20), dp(4), dp(8))
            },
        )
        addCard(configure)
    }

    private fun addCard(configure: (LinearLayout) -> Unit) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@MobileSettingsActivity, R.drawable.bg_settings_card)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        configure(card)
        binding.mobileSettingsGroups.addView(card)
    }

    private fun addValueRow(
        card: LinearLayout,
        iconRes: Int,
        titleRes: Int,
        subtitle: () -> String,
        onClick: () -> Unit,
        enabled: () -> Boolean = { true },
    ): TextView {
        addDivider(card)
        val row = layoutInflater.inflate(R.layout.item_settings_value_row, card, false)
        row.findViewById<ImageView>(R.id.settingsValueIcon).setImageResource(iconRes)
        row.findViewById<TextView>(R.id.settingsValueTitle).setText(titleRes)
        val subtitleView = row.findViewById<TextView>(R.id.settingsValueSubtitle)
        val refresh: () -> Unit = {
            val isEnabled = enabled()
            row.isEnabled = isEnabled
            row.isClickable = isEnabled
            row.alpha = if (isEnabled) 1f else 0.45f
            subtitleView.text = subtitle()
        }
        refresh()
        summaryRefreshers += refresh
        row.setOnClickListener {
            if (enabled()) {
                onClick()
                refresh()
            }
        }
        card.addView(row)
        return subtitleView
    }

    /** 固定文案副标题的轻量重载，动态刷新与禁用态语义与主方法一致。 */
    private fun addValueRow(
        card: LinearLayout,
        iconRes: Int,
        titleRes: Int,
        subtitle: String,
        onClick: () -> Unit,
        enabled: () -> Boolean = { true },
    ): TextView = addValueRow(card, iconRes, titleRes, { subtitle }, onClick, enabled)

    private fun addSwitchRow(
        card: LinearLayout,
        iconRes: Int,
        titleRes: Int,
        description: String,
        isChecked: () -> Boolean,
        onCheckedChange: (Boolean) -> Unit,
    ) {
        addDivider(card)
        val row = layoutInflater.inflate(R.layout.item_settings_switch_row, card, false)
        row.findViewById<ImageView>(R.id.settingsSwitchIcon).setImageResource(iconRes)
        row.findViewById<TextView>(R.id.settingsSwitchTitle).setText(titleRes)
        row.findViewById<TextView>(R.id.settingsSwitchDescription).text = description
        val switch = row.findViewById<SwitchCompat>(R.id.settingsSwitch)
        switch.isChecked = isChecked()
        summaryRefreshers += { switch.isChecked = isChecked() }
        row.setOnClickListener {
            val next = !switch.isChecked
            switch.isChecked = next
            onCheckedChange(next)
        }
        card.addView(row)
    }

    private fun addDivider(card: LinearLayout) {
        if (card.childCount == 0) return
        card.addView(
            View(this).apply {
                setBackgroundColor(ContextCompat.getColor(this@MobileSettingsActivity, R.color.mobile_home_divider))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1),
                ).apply { marginStart = dp(66) }
            },
        )
    }

    private fun tmdbSummaryText(store: VodMetadataConfigStore): String {
        val proxy = store.getCustomApiBaseUrl() ?: getString(R.string.mobile_settings_tmdb_default)
        val token = if (store.getTmdbReadAccessToken().isNullOrBlank()) {
            getString(R.string.mobile_settings_tmdb_token_unconfigured)
        } else {
            getString(R.string.mobile_settings_tmdb_token_configured)
        }
        return getString(R.string.mobile_settings_tmdb_summary, proxy, token)
    }

    private fun doubanSourceSummaryText(store: VodMetadataConfigStore): String =
        when (store.getDoubanTransportMode()) {
            DoubanTransportMode.OFF ->
                getString(R.string.vod_settings_douban_summary_off)
            DoubanTransportMode.DIRECT ->
                getString(R.string.vod_settings_douban_summary_direct)
            DoubanTransportMode.PROXY -> {
                val base = store.getDoubanProxyBaseUrl()
                if (base.isEmpty()) {
                    getString(R.string.vod_settings_douban_summary_proxy_unset)
                } else {
                    val host = runCatching { java.net.URI(base).host }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: base
                    getString(R.string.vod_settings_douban_summary_proxy, host)
                }
            }
        }

    private fun offlineMapStatusText(meta: OfflineMapMetadata?): String {
        if (meta == null) return getString(R.string.vod_settings_offline_map_none)
        val date = runCatching {
            Instant.ofEpochSecond(meta.builtAtSec)
                .atZone(ZoneOffset.UTC)
                .toLocalDate()
                .toString()
        }.getOrDefault("-")
        return getString(R.string.vod_settings_offline_map_installed, meta.recordCount, date)
    }

    private fun offlineUpdateResultText(result: DoubanOfflineMapUpdateResult): String =
        when (result) {
            is DoubanOfflineMapUpdateResult.Success ->
                getString(R.string.vod_settings_offline_map_update_done, result.metadata.recordCount)
            is DoubanOfflineMapUpdateResult.AlreadyUpToDate ->
                getString(R.string.vod_settings_offline_map_up_to_date, result.metadata.recordCount)
            is DoubanOfflineMapUpdateResult.Failure ->
                getString(
                    R.string.vod_settings_offline_map_update_failed,
                    offlineFailureLabel(result.reason),
                )
        }

    private fun offlineFailureLabel(reason: DoubanOfflineMapFailureReason): String =
        getString(
            when (reason) {
                DoubanOfflineMapFailureReason.INVALID_URL ->
                    R.string.vod_settings_offline_map_failure_invalid_url
                DoubanOfflineMapFailureReason.INVALID_MANIFEST ->
                    R.string.vod_settings_offline_map_failure_invalid_manifest
                DoubanOfflineMapFailureReason.DOWNLOAD_FAILED ->
                    R.string.vod_settings_offline_map_failure_download
                DoubanOfflineMapFailureReason.TOO_LARGE ->
                    R.string.vod_settings_offline_map_failure_too_large
                DoubanOfflineMapFailureReason.SIZE_MISMATCH ->
                    R.string.vod_settings_offline_map_failure_size
                DoubanOfflineMapFailureReason.CHECKSUM_MISMATCH ->
                    R.string.vod_settings_offline_map_failure_checksum
                DoubanOfflineMapFailureReason.INVALID_MAP ->
                    R.string.vod_settings_offline_map_failure_invalid_map
                DoubanOfflineMapFailureReason.IO_ERROR ->
                    R.string.vod_settings_offline_map_failure_io
            },
        )

    private fun enhanceSummary(mode: VideoEnhanceMode, descRes: Int): String =
        getString(VideoEnhanceUiText.modeLabelRes(mode)) + " · " + getString(descRes)

    private fun loadingStyleSummary(): String =
        getString(
            when (PlayerUiPreferences.getLoadingCharacterStyle(this)) {
                LoadingCharacterStyle.MAID -> R.string.loading_style_maid
                LoadingCharacterStyle.HOODIE -> R.string.loading_style_hoodie
            },
        )

    private fun defaultHomePageSummary(store: VodMetadataConfigStore): String =
        if (!store.isConfigured()) {
            getString(R.string.mobile_settings_default_home_subtitle_unconfigured)
        } else {
            getString(
                when (PlayerUiPreferences.getDefaultHomePage(this)) {
                    DefaultHomePage.LIVE -> R.string.mobile_home_tab_live
                    DefaultHomePage.VOD -> R.string.mobile_home_tab_vod
                },
            )
        }

    private fun showDefaultHomePageChooser() {
        val pages = arrayOf(DefaultHomePage.LIVE, DefaultHomePage.VOD)
        val labels = listOf(getString(R.string.mobile_home_tab_live), getString(R.string.mobile_home_tab_vod))
        MobileAppDialogs.showSingleChoiceSheet(
            context = this,
            title = getString(R.string.mobile_settings_default_home_title),
            items = labels,
            selectedIndex = pages.indexOf(PlayerUiPreferences.getDefaultHomePage(this)),
        ) { which ->
            PlayerUiPreferences.setDefaultHomePage(this, pages[which])
            summaryRefreshers.forEach { it() }
        }
    }

    private fun showEnhanceChooser(
        titleRes: Int,
        current: VideoEnhanceMode,
        onSelected: (VideoEnhanceMode) -> Unit,
    ) {
        val modes = arrayOf(VideoEnhanceMode.OFF, VideoEnhanceMode.STANDARD, VideoEnhanceMode.STRONG)
        val labels = modes.map { getString(VideoEnhanceUiText.modeLabelRes(it)) }
        MobileAppDialogs.showSingleChoiceSheet(
            context = this,
            title = getString(titleRes),
            items = labels,
            selectedIndex = modes.indexOf(current),
        ) { which ->
            onSelected(modes[which])
            summaryRefreshers.forEach { it() }
        }
    }

    private fun showLoadingStyleChooser() {
        val styles = arrayOf(LoadingCharacterStyle.MAID, LoadingCharacterStyle.HOODIE)
        val labels = listOf(getString(R.string.loading_style_maid), getString(R.string.loading_style_hoodie))
        MobileAppDialogs.showSingleChoiceSheet(
            context = this,
            title = getString(R.string.mobile_settings_loading_dialog_title),
            items = labels,
            selectedIndex = styles.indexOf(PlayerUiPreferences.getLoadingCharacterStyle(this)),
        ) { which ->
            PlayerUiPreferences.setLoadingCharacterStyle(this, styles[which])
            summaryRefreshers.forEach { it() }
        }
    }

    private fun showTmdbEditor(store: VodMetadataConfigStore) {
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val tokenInput = MobileAppDialogs.createRoundedInput(
            context = this,
            hint = getString(R.string.vod_settings_token_hint),
            initialText = store.getTmdbReadAccessToken().orEmpty(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        ).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        val proxyInput = MobileAppDialogs.createRoundedInput(
            context = this,
            hint = getString(R.string.vod_settings_proxy_hint),
            initialText = store.getCustomApiBaseUrl().orEmpty(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        )
        form.addView(formLabel(R.string.vod_settings_token_label))
        form.addView(tokenInput)
        form.addView(formLabel(R.string.vod_settings_proxy_label))
        form.addView(proxyInput)

        MobileAppDialogs.showForm(
            context = this,
            title = getString(R.string.mobile_settings_tmdb_edit_title),
            contentView = form,
            positiveLabel = getString(R.string.vod_settings_save),
            negativeLabel = getString(R.string.vod_settings_cancel),
        ) {
            val rawToken = tokenInput.text?.toString()?.trim().orEmpty()
            val rawProxy = proxyInput.text?.toString()?.trim().orEmpty()
            if (rawProxy.isNotEmpty() && VodMetadataConfigStore.sanitizeBaseUrl(rawProxy) == null) {
                val error = getString(R.string.vod_settings_invalid_proxy)
                proxyInput.error = error
                Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
                return@showForm false
            }
            store.setTmdbReadAccessToken(rawToken.ifEmpty { null })
            store.setCustomApiBaseUrl(rawProxy.ifEmpty { null })
            store.setCustomImageBaseUrl(null)
            Toast.makeText(this, R.string.vod_settings_saved, Toast.LENGTH_SHORT).show()
            notifyTmdbConfigChanged()
            true
        }
    }

    private fun showDoubanSourceEditor(store: VodMetadataConfigStore) {
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var selectedMode = store.getDoubanTransportMode()
        val captionColor = ContextCompat.getColor(this, R.color.mobile_text_secondary)
        val captionSize = resources.getDimension(R.dimen.stage_text_caption)
        val optionTextColor =
            ContextCompat.getColorStateList(this, R.color.vod_diag_button_text)
        val optionMinHeight =
            resources.getDimensionPixelSize(R.dimen.vod_diag_button_min_height)

        fun optionButton(labelRes: Int, startMarginDp: Int = 0): Button = Button(this).apply {
            setText(labelRes)
            isAllCaps = false
            background = ContextCompat.getDrawable(
                this@MobileSettingsActivity,
                R.drawable.bg_loading_style_option,
            )
            setTextColor(optionTextColor)
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.stage_text_body),
            )
            minHeight = optionMinHeight
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(startMarginDp) }
        }

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(4))
        }
        val modeButtons = mutableListOf<Pair<DoubanTransportMode, Button>>()
        listOf(
            DoubanTransportMode.OFF to R.string.vod_settings_douban_mode_off,
            DoubanTransportMode.DIRECT to R.string.vod_settings_douban_mode_direct,
            DoubanTransportMode.PROXY to R.string.vod_settings_douban_mode_proxy,
        ).forEachIndexed { index, (mode, labelRes) ->
            val button = optionButton(labelRes, if (index == 0) 0 else 6)
            modeButtons += mode to button
            modeRow.addView(button)
        }

        val directContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val directHint = TextView(this).apply {
            text = getString(R.string.vod_settings_douban_direct_hint)
            setTextColor(captionColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionSize)
            setPadding(0, dp(6), 0, 0)
        }
        val cookieInput = MobileAppDialogs.createRoundedInput(
            context = this,
            hint = getString(R.string.vod_settings_douban_cookie_hint),
            initialText = store.getDoubanDirectCookie(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        ).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        val cookieNotice = TextView(this).apply {
            text = getString(R.string.vod_settings_douban_cookie_notice)
            setTextColor(captionColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionSize)
            setPadding(0, dp(4), 0, 0)
        }
        directContainer.addView(directHint)
        directContainer.addView(formLabel(R.string.vod_settings_douban_cookie_label))
        directContainer.addView(cookieInput)
        directContainer.addView(cookieNotice)

        val proxyContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val baseInput = MobileAppDialogs.createRoundedInput(
            context = this,
            hint = getString(R.string.vod_settings_douban_hint),
            initialText = store.getDoubanProxyBaseUrl(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        )
        val tokenInput = MobileAppDialogs.createRoundedInput(
            context = this,
            hint = getString(R.string.vod_settings_douban_token_hint),
            initialText = store.getDoubanProxyToken(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        ).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        val proxyStatus = TextView(this).apply {
            text = getString(R.string.vod_settings_douban_unconfigured)
            setTextColor(captionColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionSize)
            setPadding(0, dp(6), 0, 0)
        }
        val proxyButtonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val testButton = Button(this).apply {
            setText(R.string.vod_settings_douban_test)
            isAllCaps = false
            background = ContextCompat.getDrawable(
                this@MobileSettingsActivity,
                R.drawable.bg_vod_diag_button,
            )
            setTextColor(optionTextColor)
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.stage_text_body),
            )
            minHeight = optionMinHeight
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clearProxyButton = Button(this).apply {
            setText(R.string.vod_settings_clear)
            isAllCaps = false
            background = ContextCompat.getDrawable(
                this@MobileSettingsActivity,
                R.drawable.bg_vod_diag_button,
            )
            setTextColor(optionTextColor)
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.stage_text_body),
            )
            minHeight = optionMinHeight
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(8) }
        }
        proxyButtonRow.addView(testButton)
        proxyButtonRow.addView(clearProxyButton)
        proxyContainer.addView(formLabel(R.string.vod_settings_douban_label))
        proxyContainer.addView(baseInput)
        proxyContainer.addView(formLabel(R.string.vod_settings_douban_token_label))
        proxyContainer.addView(tokenInput)
        proxyContainer.addView(proxyButtonRow)
        proxyContainer.addView(proxyStatus)

        val offlineContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val offlineStatus = TextView(this).apply {
            setTextColor(captionColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, captionSize)
            setPadding(0, dp(4), 0, 0)
        }
        val offlineButtonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val updateMapButton = Button(this).apply {
            setText(R.string.vod_settings_offline_map_update)
            isAllCaps = false
            background = ContextCompat.getDrawable(
                this@MobileSettingsActivity,
                R.drawable.bg_vod_diag_button,
            )
            setTextColor(optionTextColor)
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.stage_text_body),
            )
            minHeight = optionMinHeight
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val clearMapButton = Button(this).apply {
            setText(R.string.vod_settings_offline_map_clearing)
            isAllCaps = false
            background = ContextCompat.getDrawable(
                this@MobileSettingsActivity,
                R.drawable.bg_vod_diag_button,
            )
            setTextColor(optionTextColor)
            setTextSize(
                TypedValue.COMPLEX_UNIT_PX,
                resources.getDimension(R.dimen.stage_text_body),
            )
            minHeight = optionMinHeight
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(8) }
        }
        offlineButtonRow.addView(updateMapButton)
        offlineButtonRow.addView(clearMapButton)
        offlineContainer.addView(formLabel(R.string.vod_settings_offline_map_label))
        offlineContainer.addView(offlineStatus)
        offlineContainer.addView(offlineButtonRow)

        form.addView(formLabel(R.string.vod_settings_douban_mode_label))
        form.addView(modeRow)
        form.addView(directContainer)
        form.addView(proxyContainer)
        form.addView(offlineContainer)

        var offlineOperationInFlight = false
        fun refreshOfflineStatus() {
            offlineStatus.text = getString(R.string.vod_settings_offline_map_loading)
            cacheIoExecutor.execute {
                val metadata =
                    VodHostWiring.doubanOfflineIdMap(applicationContext).metadata()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (!offlineOperationInFlight) {
                        offlineStatus.text = offlineMapStatusText(metadata)
                    }
                }
            }
        }

        fun applyModeVisibility() {
            modeButtons.forEach { (mode, view) -> view.isSelected = mode == selectedMode }
            directContainer.visibility =
                if (selectedMode == DoubanTransportMode.DIRECT) View.VISIBLE else View.GONE
            proxyContainer.visibility =
                if (selectedMode == DoubanTransportMode.PROXY) View.VISIBLE else View.GONE
            offlineContainer.visibility =
                if (selectedMode == DoubanTransportMode.OFF) View.GONE else View.VISIBLE
        }

        modeButtons.forEach { (mode, button) ->
            button.setOnClickListener {
                selectedMode = mode
                applyModeVisibility()
            }
        }
        applyModeVisibility()
        refreshOfflineStatus()

        testButton.setOnClickListener {
            val rawBase = baseInput.text?.toString()?.trim().orEmpty()
            val rawToken = tokenInput.text?.toString()?.trim().orEmpty()
            if (rawBase.isNotEmpty() &&
                VodMetadataConfigStore.sanitizeDoubanProxyBaseUrl(rawBase) == null
            ) {
                val err = getString(R.string.vod_settings_douban_invalid_url)
                baseInput.error = err
                proxyStatus.text = err
                return@setOnClickListener
            }
            testButton.isEnabled = false
            proxyStatus.text = getString(R.string.vod_settings_douban_testing)
            cacheIoExecutor.execute {
                val result = VodHostWiring.checkDoubanProxyHealth(
                    context = applicationContext,
                    baseUrl = rawBase.ifEmpty { null },
                    token = rawToken.ifEmpty { null },
                )
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    testButton.isEnabled = true
                    proxyStatus.text = doubanHealthText(result)
                }
            }
        }
        clearProxyButton.setOnClickListener {
            baseInput.setText("")
            tokenInput.setText("")
            proxyStatus.text = getString(R.string.vod_settings_douban_cleared_pending)
        }
        updateMapButton.setOnClickListener {
            offlineOperationInFlight = true
            updateMapButton.isEnabled = false
            clearMapButton.isEnabled = false
            offlineStatus.text = getString(R.string.vod_settings_offline_map_updating)
            cacheIoExecutor.execute {
                val result = VodHostWiring.doubanOfflineMapUpdater(applicationContext).update()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    offlineOperationInFlight = false
                    updateMapButton.isEnabled = true
                    clearMapButton.isEnabled = true
                    offlineStatus.text = offlineUpdateResultText(result)
                }
            }
        }
        clearMapButton.setOnClickListener {
            offlineOperationInFlight = true
            updateMapButton.isEnabled = false
            clearMapButton.isEnabled = false
            cacheIoExecutor.execute {
                val cleared =
                    VodHostWiring.doubanOfflineIdMap(applicationContext).clear()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    offlineOperationInFlight = false
                    updateMapButton.isEnabled = true
                    clearMapButton.isEnabled = true
                    offlineStatus.text = offlineMapStatusText(null)
                    Toast.makeText(
                        this,
                        if (cleared) R.string.vod_settings_offline_map_cleared
                        else R.string.vod_settings_offline_map_clear_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }

        MobileAppDialogs.showForm(
            context = this,
            title = getString(R.string.mobile_settings_douban_edit_title),
            contentView = form,
            positiveLabel = getString(R.string.vod_settings_save),
            negativeLabel = getString(R.string.vod_settings_cancel),
        ) {
            val rawBase = baseInput.text?.toString()?.trim().orEmpty()
            if (selectedMode == DoubanTransportMode.PROXY) {
                if (rawBase.isEmpty()) {
                    val err = getString(R.string.vod_settings_douban_proxy_required)
                    baseInput.error = err
                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                    return@showForm false
                }
                if (VodMetadataConfigStore.sanitizeDoubanProxyBaseUrl(rawBase) == null) {
                    val err = getString(R.string.vod_settings_douban_invalid_url)
                    baseInput.error = err
                    Toast.makeText(this, err, Toast.LENGTH_SHORT).show()
                    return@showForm false
                }
            }
            when (selectedMode) {
                DoubanTransportMode.OFF -> {
                    store.setDoubanTransportMode(DoubanTransportMode.OFF)
                }
                DoubanTransportMode.DIRECT -> {
                    store.setDoubanDirectCookie(
                        cookieInput.text?.toString()?.trim().orEmpty().ifEmpty { null },
                    )
                    store.setDoubanTransportMode(DoubanTransportMode.DIRECT)
                }
                DoubanTransportMode.PROXY -> {
                    store.setDoubanProxyBaseUrl(rawBase.ifEmpty { null })
                    store.setDoubanProxyToken(
                        tokenInput.text?.toString()?.trim().orEmpty().ifEmpty { null },
                    )
                    store.setDoubanTransportMode(DoubanTransportMode.PROXY)
                }
            }
            Toast.makeText(this, R.string.vod_settings_saved, Toast.LENGTH_SHORT).show()
            notifyTmdbConfigChanged()
            true
        }
    }

    private fun doubanHealthText(result: com.livetv.android.data.vod.DoubanHealthCheckResult): String =
        when (result) {
            is com.livetv.android.data.vod.DoubanHealthCheckResult.Healthy ->
                getString(R.string.vod_settings_douban_health_ok, result.elapsedMs)
            is com.livetv.android.data.vod.DoubanHealthCheckResult.AuthFailed ->
                getString(
                    R.string.vod_settings_douban_health_auth,
                    result.httpCode,
                    result.elapsedMs,
                )
            is com.livetv.android.data.vod.DoubanHealthCheckResult.Unreachable ->
                when {
                    result.httpCode != null -> getString(
                        R.string.vod_settings_douban_health_unreachable_code,
                        result.httpCode,
                    )
                    result.elapsedMs != null -> getString(
                        R.string.vod_settings_douban_health_unreachable_elapsed,
                        result.elapsedMs,
                    )
                    else -> getString(R.string.vod_settings_douban_health_unreachable)
                }
            com.livetv.android.data.vod.DoubanHealthCheckResult.InvalidUrl ->
                getString(R.string.vod_settings_douban_invalid_url)
        }

    private fun notifyTmdbConfigChanged() {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_TMDB_CONFIG_CHANGED, true))
        summaryRefreshers.forEach { it() }
    }

    /** 后台 IO 查询三类真实自有缓存总占用，结果切回主线程刷新副文案，主线程不做磁盘 / SQLite 访问。 */
    private fun refreshVodCacheSpace() {
        cacheIoExecutor.execute {
            val bytes = runCatching {
                com.livetv.android.data.cache.AppCacheManager(this).queryOverviewSnapshot().totalBytes
            }.getOrDefault(0L)
            if (isFinishing || isDestroyed) return@execute
            binding.mobileSettingsRoot.post {
                if (isFinishing || isDestroyed) return@post
                vodCacheBytes = bytes
                summaryRefreshers.forEach { it() }
            }
        }
    }

    private fun formLabel(labelRes: Int): TextView = TextView(this).apply {
        text = getString(labelRes)
        setTextColor(ContextCompat.getColor(this@MobileSettingsActivity, R.color.mobile_text_secondary))
        setPadding(0, dp(8), 0, dp(4))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        const val EXTRA_TMDB_CONFIG_CHANGED = "extra_tmdb_config_changed"
        private const val KEY_PENDING_EXPORT_APK_PATH = "pending_export_apk_path"

        fun createIntent(context: Context): Intent = Intent(context, MobileSettingsActivity::class.java)
    }
}

/** 点播媒体缓存占用文案格式化（纯函数，供 JVM 单测直接覆盖）。 */
internal object VodCacheSettingsUi {
    fun formatSpace(bytes: Long): String {
        if (bytes <= 0L) return "0 MB"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb < 0.1) "0 MB" else String.format(Locale.US, "%.1f MB", mb)
    }
}
