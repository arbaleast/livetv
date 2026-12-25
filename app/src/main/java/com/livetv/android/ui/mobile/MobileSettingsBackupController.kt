package com.livetv.android.ui.mobile

import android.content.ActivityNotFoundException
import android.net.Uri
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import com.livetv.android.BuildConfig
import com.livetv.android.R
import com.livetv.android.data.settings.SettingsBackupCodec
import com.livetv.android.data.settings.SettingsBackupParseResult
import com.livetv.android.data.settings.SettingsBackupPreview
import com.livetv.android.ui.shared.PlayerUiPreferences
import com.livetv.android.ui.vod.VodHostWiring
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 手机设置页 SAF 纯设置配置导入导出薄控制器。
 *
 * 零存储权限，全部 I/O 在独立守护单线程执行；严禁将 JSON 原文或 TMDB 密钥写入日志。
 */
internal class MobileSettingsBackupController(
    private val activity: ComponentActivity,
    private val onImportApplied: (tmdbConfigChanged: Boolean) -> Unit,
) {
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "livetv-settings-backup-io").apply { isDaemon = true }
    }

    private val createDocumentLauncher = activity.registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) exportToUri(uri)
    }

    private val openDocumentLauncher = activity.registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) importFromUri(uri)
    }

    fun launchExport() {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val fileName = "livetv-settings-$stamp.json"
        try {
            createDocumentLauncher.launch(fileName)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.mobile_settings_backup_no_picker, Toast.LENGTH_SHORT).show()
        }
    }

    fun launchImport() {
        try {
            openDocumentLauncher.launch(
                arrayOf("application/json", "text/plain", "application/octet-stream", "*/*"),
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.mobile_settings_backup_no_picker, Toast.LENGTH_SHORT).show()
        }
    }

    fun release() {
        ioExecutor.shutdownNow()
    }

    private fun exportToUri(uri: Uri) {
        val appContext = activity.applicationContext
        ioExecutor.execute {
            val ok = runCatching {
                val json = SettingsBackupCodec.exportJson(
                    playerUiStore = PlayerUiPreferences.storeForBackup(appContext),
                    metadataStore = VodHostWiring.metadataConfigStore(appContext),
                    appVersionName = BuildConfig.VERSION_NAME,
                )
                appContext.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                    out.flush()
                } ?: return@runCatching false
                true
            }.getOrDefault(false)
            runOnUiIfAlive {
                val msgRes = if (ok) {
                    R.string.mobile_settings_backup_export_success
                } else {
                    R.string.mobile_settings_backup_export_failed
                }
                Toast.makeText(activity, msgRes, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun importFromUri(uri: Uri) {
        val appContext = activity.applicationContext
        ioExecutor.execute {
            val raw = try {
                appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    SettingsBackupCodec.readBoundedUtf8(stream, SettingsBackupCodec.MAX_IMPORT_BYTES)
                }
            } catch (_: Throwable) {
                runOnUiIfAlive {
                    Toast.makeText(activity, R.string.mobile_settings_backup_import_read_failed, Toast.LENGTH_SHORT).show()
                }
                return@execute
            }
            if (raw == null) {
                runOnUiIfAlive {
                    Toast.makeText(activity, R.string.mobile_settings_backup_import_too_large, Toast.LENGTH_LONG).show()
                }
                return@execute
            }
            val parsed = SettingsBackupCodec.parseImport(raw)
            runOnUiIfAlive {
                when (parsed) {
                    is SettingsBackupParseResult.Failure -> showParseFailure(parsed.reason)
                    is SettingsBackupParseResult.Success -> showImportConfirmDialog(parsed.preview)
                }
            }
        }
    }

    private fun showParseFailure(reason: SettingsBackupParseResult.Failure.Reason) {
        val msgRes = when (reason) {
            SettingsBackupParseResult.Failure.Reason.FILE_TOO_LARGE -> R.string.mobile_settings_backup_import_too_large
            SettingsBackupParseResult.Failure.Reason.UNSUPPORTED_SCHEMA_VERSION -> R.string.mobile_settings_backup_import_unsupported_version
            SettingsBackupParseResult.Failure.Reason.EMPTY_PAYLOAD -> R.string.mobile_settings_backup_import_empty
            SettingsBackupParseResult.Failure.Reason.INVALID_JSON -> R.string.mobile_settings_backup_import_invalid_json
        }
        Toast.makeText(activity, msgRes, Toast.LENGTH_LONG).show()
    }

    private fun showImportConfirmDialog(preview: SettingsBackupPreview) {
        if (preview.applicableCount == 0) {
            Toast.makeText(activity, R.string.mobile_settings_backup_import_empty, Toast.LENGTH_LONG).show()
            return
        }
        val tmdbHint = if (preview.includesTmdbConfig) {
            activity.getString(R.string.mobile_settings_backup_import_tmdb_included)
        } else {
            activity.getString(R.string.mobile_settings_backup_import_tmdb_omitted)
        }
        val message = activity.getString(
            R.string.mobile_settings_backup_import_confirm_message,
            preview.applicableCount,
            preview.skippedCount,
            tmdbHint,
        )
        MobileAppDialogs.showConfirm(
            context = activity,
            title = activity.getString(R.string.mobile_settings_backup_import_confirm_title),
            message = message,
            negativeLabel = activity.getString(android.R.string.cancel),
            positiveLabel = activity.getString(R.string.mobile_settings_backup_import_confirm_action),
            onConfirm = {
                val appContext = activity.applicationContext
                val applied = SettingsBackupCodec.applyImport(
                    preview = preview,
                    playerUiStore = PlayerUiPreferences.storeForBackup(appContext),
                    metadataStore = VodHostWiring.metadataConfigStore(appContext),
                )
                onImportApplied(applied.tmdbConfigChanged)
                Toast.makeText(
                    activity,
                    activity.getString(R.string.mobile_settings_backup_import_success, applied.appliedCount),
                    Toast.LENGTH_SHORT,
                ).show()
            },
        )
    }

    private fun runOnUiIfAlive(block: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) block()
        }
    }
}
