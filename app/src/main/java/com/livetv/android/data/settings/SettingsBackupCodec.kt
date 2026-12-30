package com.livetv.android.data.settings

import com.livetv.android.data.vod.DoubanTransportMode
import com.livetv.android.data.vod.VodMetadataConfigStore
import com.livetv.android.util.VideoEnhanceMode
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * 纯 Kotlin 播放器 UI 偏好备份存储契约（零 Android / UI 依赖）。
 *
 * 由 `ui/shared/PlayerUiPreferenceStore` 实现，使 [SettingsBackupCodec] 无需反向引用 `ui/` 包。
 */
internal interface PlayerUiBackupStore {
    fun getVideoEnhanceModeStorageValue(): String
    fun setVideoEnhanceModeStorageValue(storageValue: String)
    fun getVodVideoEnhanceModeStorageValue(): String
    fun setVodVideoEnhanceModeStorageValue(storageValue: String)
    fun isAdAutoMuteEnabled(): Boolean
    fun setAdAutoMuteEnabled(enabled: Boolean)
    fun getLoadingCharacterStyleStorageValue(): String
    fun setLoadingCharacterStyleStorageValue(storageValue: String)
    fun getVodMediaCacheMaxBytes(): Long
    fun setVodMediaCacheMaxBytes(maxBytes: Long)
    fun isVideoInfoVisible(): Boolean
    fun setVideoInfoVisible(visible: Boolean)
    fun isCctvWebControlsVisible(): Boolean
    fun setCctvWebControlsVisible(visible: Boolean)
    fun isAutoCheckUpdateEnabled(): Boolean
    fun setAutoCheckUpdateEnabled(enabled: Boolean)

    companion object {
        const val KEY_CCTV_WEB_CONTROLS_VISIBLE = "cctv_web_controls_visible"
        const val KEY_VIDEO_ENHANCE_MODE = "video_enhance_mode"
        const val KEY_VOD_VIDEO_ENHANCE_MODE = "vod_video_enhance_mode"
        const val KEY_VIDEO_INFO_VISIBLE = "video_info_visible"
        const val KEY_AD_AUTO_MUTE_ENABLED = "ad_auto_mute_enabled"
        const val KEY_LOADING_CHARACTER_STYLE = "loading_character_style"
        const val KEY_VOD_MEDIA_CACHE_MAX_BYTES = "vod_media_cache_max_bytes"
        const val KEY_AUTO_CHECK_UPDATE_ENABLED = "auto_check_update_enabled"

        val MOBILE_VOD_CACHE_QUOTA_OPTIONS: List<Long> = listOf(
            256L * 1024L * 1024L,
            512L * 1024L * 1024L,
            1024L * 1024L * 1024L,
            2048L * 1024L * 1024L,
        )

        val VALID_LOADING_CHARACTER_STYLES: Set<String> = setOf("maid", "hoodie")
    }
}

/** 纯设置配置导入预览（两阶段确认的第一阶段产物）。 */
data class SettingsBackupPreview(
    val schemaVersion: Int,
    val exportedAtMs: Long,
    val appVersionName: String,
    val videoEnhanceMode: String? = null,
    val vodVideoEnhanceMode: String? = null,
    val adAutoMuteEnabled: Boolean? = null,
    val loadingCharacterStyle: String? = null,
    val vodMediaCacheMaxBytes: Long? = null,
    val videoInfoVisible: Boolean? = null,
    val cctvWebControlsVisible: Boolean? = null,
    val autoCheckUpdateEnabled: Boolean? = null,
    val hasTmdbToken: Boolean = false,
    val tmdbToken: String? = null,
    val hasCustomApiBaseUrl: Boolean = false,
    val customApiBaseUrl: String? = null,
    val hasCustomImageBaseUrl: Boolean = false,
    val customImageBaseUrl: String? = null,
    val hasDoubanProxyBaseUrl: Boolean = false,
    val doubanProxyBaseUrl: String? = null,
    val hasDoubanProxyEnabled: Boolean = false,
    val doubanProxyEnabled: Boolean? = null,
    val hasDoubanProxyToken: Boolean = false,
    val doubanProxyToken: String? = null,
    val hasDoubanTransportMode: Boolean = false,
    val doubanTransportMode: DoubanTransportMode? = null,
    val skippedCount: Int = 0,
) {
    val applicableCount: Int
        get() = listOfNotNull(
            videoEnhanceMode,
            vodVideoEnhanceMode,
            adAutoMuteEnabled,
            loadingCharacterStyle,
            vodMediaCacheMaxBytes,
            videoInfoVisible,
            cctvWebControlsVisible,
            autoCheckUpdateEnabled,
        ).size +
            (if (hasTmdbToken) 1 else 0) +
            (if (hasCustomApiBaseUrl) 1 else 0) +
            (if (hasCustomImageBaseUrl) 1 else 0) +
            (if (hasDoubanProxyBaseUrl) 1 else 0) +
            (if (hasDoubanProxyEnabled) 1 else 0) +
            (if (hasDoubanProxyToken) 1 else 0) +
            (if (hasDoubanTransportMode) 1 else 0)

    val includesTmdbConfig: Boolean
        get() = hasTmdbToken || hasCustomApiBaseUrl || hasCustomImageBaseUrl

    val includesTmdbSecret: Boolean
        get() = hasTmdbToken && !tmdbToken.isNullOrBlank()

    val includesDoubanConfig: Boolean
        get() = hasDoubanProxyBaseUrl || hasDoubanProxyEnabled || hasDoubanProxyToken ||
            hasDoubanTransportMode

    val includesDoubanSecret: Boolean
        get() = hasDoubanProxyToken && !doubanProxyToken.isNullOrBlank()
}

sealed interface SettingsBackupParseResult {
    data class Success(val preview: SettingsBackupPreview) : SettingsBackupParseResult
    data class Failure(val reason: Reason) : SettingsBackupParseResult {
        enum class Reason {
            FILE_TOO_LARGE,
            INVALID_JSON,
            UNSUPPORTED_SCHEMA_VERSION,
            EMPTY_PAYLOAD,
        }
    }
}

data class SettingsBackupApplyResult(
    val appliedCount: Int,
    val tmdbConfigChanged: Boolean,
)

/**
 * 纯 Kotlin 设置配置编解码与校验器（零 Android 依赖，仅使用 `org.json`）。
 *
 * 白名单仅覆盖 15 项纯用户设置（8 项 `playerUi` + 7 项 `vodMetadata`）；
 * 用户资产、运行态、调试态与设备标识严格排除。
 */
internal object SettingsBackupCodec {

    const val SCHEMA_VERSION: Int = 1
    const val MAX_IMPORT_BYTES: Int = 256 * 1024

    private const val FIELD_SCHEMA_VERSION = "schemaVersion"
    private const val FIELD_EXPORTED_AT_MS = "exportedAtMs"
    private const val FIELD_APP_VERSION_NAME = "appVersionName"
    private const val FIELD_PLAYER_UI = "playerUi"
    private const val FIELD_VOD_METADATA = "vodMetadata"

    private const val KEY_TMDB_TOKEN = "tmdb_read_access_token"
    private const val KEY_CUSTOM_API_BASE_URL = "tmdb_custom_api_base_url"
    private const val KEY_CUSTOM_IMAGE_BASE_URL = "tmdb_custom_image_base_url"
    private const val KEY_DOUBAN_PROXY_BASE_URL = "douban_proxy_base_url"
    private const val KEY_DOUBAN_PROXY_ENABLED = "douban_proxy_enabled"
    private const val KEY_DOUBAN_PROXY_TOKEN = "douban_proxy_token"
    private const val KEY_DOUBAN_TRANSPORT_MODE =
        VodMetadataConfigStore.KEY_DOUBAN_TRANSPORT_MODE

    private val VALID_ENHANCE_VALUES: Set<String> = VideoEnhanceMode.entries.map { it.storageValue }.toSet()
    private val VALID_LOADING_STYLES: Set<String> = PlayerUiBackupStore.VALID_LOADING_CHARACTER_STYLES

    fun exportJson(
        playerUiStore: PlayerUiBackupStore,
        metadataStore: VodMetadataConfigStore,
        appVersionName: String,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val playerUi = JSONObject().apply {
            put(PlayerUiBackupStore.KEY_VIDEO_ENHANCE_MODE, playerUiStore.getVideoEnhanceModeStorageValue())
            put(PlayerUiBackupStore.KEY_VOD_VIDEO_ENHANCE_MODE, playerUiStore.getVodVideoEnhanceModeStorageValue())
            put(PlayerUiBackupStore.KEY_AD_AUTO_MUTE_ENABLED, playerUiStore.isAdAutoMuteEnabled())
            put(PlayerUiBackupStore.KEY_LOADING_CHARACTER_STYLE, playerUiStore.getLoadingCharacterStyleStorageValue())
            put(PlayerUiBackupStore.KEY_VOD_MEDIA_CACHE_MAX_BYTES, playerUiStore.getVodMediaCacheMaxBytes())
            put(PlayerUiBackupStore.KEY_VIDEO_INFO_VISIBLE, playerUiStore.isVideoInfoVisible())
            put(PlayerUiBackupStore.KEY_CCTV_WEB_CONTROLS_VISIBLE, playerUiStore.isCctvWebControlsVisible())
            put(PlayerUiBackupStore.KEY_AUTO_CHECK_UPDATE_ENABLED, playerUiStore.isAutoCheckUpdateEnabled())
        }
        val vodMetadata = JSONObject().apply {
            put(KEY_TMDB_TOKEN, metadataStore.getTmdbReadAccessToken() ?: JSONObject.NULL)
            put(KEY_CUSTOM_API_BASE_URL, metadataStore.getCustomApiBaseUrl() ?: JSONObject.NULL)
            put(KEY_CUSTOM_IMAGE_BASE_URL, metadataStore.getCustomImageBaseUrl() ?: JSONObject.NULL)
            put(
                KEY_DOUBAN_PROXY_BASE_URL,
                metadataStore.getDoubanProxyBaseUrl().takeIf { it.isNotEmpty() } ?: JSONObject.NULL,
            )
            put(KEY_DOUBAN_PROXY_ENABLED, metadataStore.getDoubanProxyEnabled())
            put(
                KEY_DOUBAN_PROXY_TOKEN,
                metadataStore.getDoubanProxyToken().takeIf { it.isNotEmpty() } ?: JSONObject.NULL,
            )
            put(KEY_DOUBAN_TRANSPORT_MODE, metadataStore.getDoubanTransportMode().wireValue)
            // 安全红线：douban_direct_cookie 属于本机个人凭据，绝不进入备份 JSON 或预览。
        }
        val root = JSONObject().apply {
            put(FIELD_SCHEMA_VERSION, SCHEMA_VERSION)
            put(FIELD_EXPORTED_AT_MS, nowMs)
            put(FIELD_APP_VERSION_NAME, appVersionName)
            put(FIELD_PLAYER_UI, playerUi)
            put(FIELD_VOD_METADATA, vodMetadata)
        }
        return root.toString(2)
    }

    /** 流式读取输入字节，超过 [maxBytes] 立即返回 null，防止 OOM。 */
    fun readBoundedUtf8(input: InputStream, maxBytes: Int = MAX_IMPORT_BYTES): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    fun parseImport(rawJson: String): SettingsBackupParseResult {
        if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES) {
            return SettingsBackupParseResult.Failure(SettingsBackupParseResult.Failure.Reason.FILE_TOO_LARGE)
        }
        val root = try {
            JSONObject(rawJson)
        } catch (_: Throwable) {
            return SettingsBackupParseResult.Failure(SettingsBackupParseResult.Failure.Reason.INVALID_JSON)
        }
        val schemaVal = root.opt(FIELD_SCHEMA_VERSION)
        val schemaVersion = when (schemaVal) {
            is Int -> schemaVal
            is Long -> schemaVal.toInt()
            else -> -1
        }
        if (schemaVersion <= 0 || schemaVersion > SCHEMA_VERSION) {
            return SettingsBackupParseResult.Failure(
                SettingsBackupParseResult.Failure.Reason.UNSUPPORTED_SCHEMA_VERSION,
            )
        }

        val exportedAtMs = (root.opt(FIELD_EXPORTED_AT_MS) as? Number)?.toLong() ?: 0L
        val appVersionName = (root.opt(FIELD_APP_VERSION_NAME) as? String).orEmpty()

        var skipped = 0
        var videoEnhanceMode: String? = null
        var vodVideoEnhanceMode: String? = null
        var adAutoMuteEnabled: Boolean? = null
        var loadingCharacterStyle: String? = null
        var vodMediaCacheMaxBytes: Long? = null
        var videoInfoVisible: Boolean? = null
        var cctvWebControlsVisible: Boolean? = null
        var autoCheckUpdateEnabled: Boolean? = null

        var hasTmdbToken = false
        var tmdbToken: String? = null
        var hasCustomApiBaseUrl = false
        var customApiBaseUrl: String? = null
        var hasCustomImageBaseUrl = false
        var customImageBaseUrl: String? = null
        var hasDoubanProxyBaseUrl = false
        var doubanProxyBaseUrl: String? = null
        var hasDoubanProxyEnabled = false
        var doubanProxyEnabled: Boolean? = null
        var hasDoubanProxyToken = false
        var doubanProxyToken: String? = null
        var hasDoubanTransportMode = false
        var doubanTransportMode: DoubanTransportMode? = null

        // 顶层未知或黑名单键计入 skipped
        val topKeys = root.keys()
        while (topKeys.hasNext()) {
            val k = topKeys.next()
            if (k !in setOf(
                    FIELD_SCHEMA_VERSION,
                    FIELD_EXPORTED_AT_MS,
                    FIELD_APP_VERSION_NAME,
                    FIELD_PLAYER_UI,
                    FIELD_VOD_METADATA,
                )
            ) {
                skipped += 1
            }
        }

        if (root.has(FIELD_PLAYER_UI)) {
            val uiObj = root.optJSONObject(FIELD_PLAYER_UI)
            if (uiObj == null) {
                skipped += 1
            } else {
                val keys = uiObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val raw = uiObj.opt(key)
                    when (key) {
                        PlayerUiBackupStore.KEY_VIDEO_ENHANCE_MODE -> {
                            val s = raw as? String
                            if (s != null && s in VALID_ENHANCE_VALUES) {
                                videoEnhanceMode = s
                            } else {
                                skipped += 1
                            }
                        }

                        PlayerUiBackupStore.KEY_VOD_VIDEO_ENHANCE_MODE -> {
                            val s = raw as? String
                            if (s != null && s in VALID_ENHANCE_VALUES) {
                                vodVideoEnhanceMode = s
                            } else {
                                skipped += 1
                            }
                        }

                        PlayerUiBackupStore.KEY_AD_AUTO_MUTE_ENABLED -> {
                            if (raw is Boolean) adAutoMuteEnabled = raw else skipped += 1
                        }

                        PlayerUiBackupStore.KEY_LOADING_CHARACTER_STYLE -> {
                            val s = raw as? String
                            if (s != null && s in VALID_LOADING_STYLES) {
                                loadingCharacterStyle = s
                            } else {
                                skipped += 1
                            }
                        }

                        PlayerUiBackupStore.KEY_VOD_MEDIA_CACHE_MAX_BYTES -> {
                            val num = when (raw) {
                                is Int -> raw.toLong()
                                is Long -> raw
                                else -> null
                            }
                            if (num != null && num in PlayerUiBackupStore.MOBILE_VOD_CACHE_QUOTA_OPTIONS) {
                                vodMediaCacheMaxBytes = num
                            } else {
                                skipped += 1
                            }
                        }

                        PlayerUiBackupStore.KEY_VIDEO_INFO_VISIBLE -> {
                            if (raw is Boolean) videoInfoVisible = raw else skipped += 1
                        }

                        PlayerUiBackupStore.KEY_CCTV_WEB_CONTROLS_VISIBLE -> {
                            if (raw is Boolean) cctvWebControlsVisible = raw else skipped += 1
                        }

                        PlayerUiBackupStore.KEY_AUTO_CHECK_UPDATE_ENABLED -> {
                            if (raw is Boolean) autoCheckUpdateEnabled = raw else skipped += 1
                        }

                        else -> skipped += 1
                    }
                }
            }
        }

        if (root.has(FIELD_VOD_METADATA)) {
            val metaObj = root.optJSONObject(FIELD_VOD_METADATA)
            if (metaObj == null) {
                skipped += 1
            } else {
                val keys = metaObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val raw = metaObj.opt(key)
                    when (key) {
                        KEY_TMDB_TOKEN -> {
                            if (raw == null || raw === JSONObject.NULL) {
                                hasTmdbToken = true
                                tmdbToken = null
                            } else if (raw is String) {
                                hasTmdbToken = true
                                tmdbToken = raw.trim().takeIf { it.isNotEmpty() }
                            } else {
                                skipped += 1
                            }
                        }

                        KEY_CUSTOM_API_BASE_URL -> {
                            if (raw == null || raw === JSONObject.NULL) {
                                hasCustomApiBaseUrl = true
                                customApiBaseUrl = null
                            } else if (raw is String) {
                                val trimmed = raw.trim()
                                if (trimmed.isEmpty()) {
                                    hasCustomApiBaseUrl = true
                                    customApiBaseUrl = null
                                } else {
                                    val safe = VodMetadataConfigStore.sanitizeBaseUrl(trimmed)
                                    if (safe != null) {
                                        hasCustomApiBaseUrl = true
                                        customApiBaseUrl = safe
                                    } else {
                                        skipped += 1
                                    }
                                }
                            } else {
                                skipped += 1
                            }
                        }

                        KEY_CUSTOM_IMAGE_BASE_URL -> {
                            if (raw == null || raw === JSONObject.NULL) {
                                hasCustomImageBaseUrl = true
                                customImageBaseUrl = null
                            } else if (raw is String) {
                                val trimmed = raw.trim()
                                if (trimmed.isEmpty()) {
                                    hasCustomImageBaseUrl = true
                                    customImageBaseUrl = null
                                } else {
                                    val safe = VodMetadataConfigStore.sanitizeBaseUrl(trimmed)
                                    if (safe != null) {
                                        hasCustomImageBaseUrl = true
                                        customImageBaseUrl = safe
                                    } else {
                                        skipped += 1
                                    }
                                }
                            } else {
                                skipped += 1
                            }
                        }

                        KEY_DOUBAN_PROXY_BASE_URL -> {
                            if (raw == null || raw === JSONObject.NULL) {
                                hasDoubanProxyBaseUrl = true
                                doubanProxyBaseUrl = null
                            } else if (raw is String) {
                                val trimmed = raw.trim()
                                if (trimmed.isEmpty()) {
                                    hasDoubanProxyBaseUrl = true
                                    doubanProxyBaseUrl = null
                                } else {
                                    val safe = VodMetadataConfigStore.sanitizeDoubanProxyBaseUrl(trimmed)
                                    if (safe != null) {
                                        hasDoubanProxyBaseUrl = true
                                        doubanProxyBaseUrl = safe
                                    } else {
                                        skipped += 1
                                    }
                                }
                            } else {
                                skipped += 1
                            }
                        }

                        KEY_DOUBAN_PROXY_ENABLED -> {
                            if (raw is Boolean) {
                                hasDoubanProxyEnabled = true
                                doubanProxyEnabled = raw
                            } else {
                                skipped += 1
                            }
                        }

                        KEY_DOUBAN_PROXY_TOKEN -> {
                            if (raw == null || raw === JSONObject.NULL) {
                                hasDoubanProxyToken = true
                                doubanProxyToken = null
                            } else if (raw is String) {
                                hasDoubanProxyToken = true
                                doubanProxyToken = raw.trim().takeIf { it.isNotEmpty() }
                            } else {
                                skipped += 1
                            }
                        }

                        KEY_DOUBAN_TRANSPORT_MODE -> {
                            if (raw is String) {
                                val mode = DoubanTransportMode.fromWire(raw)
                                if (mode != null) {
                                    hasDoubanTransportMode = true
                                    doubanTransportMode = mode
                                } else {
                                    skipped += 1
                                }
                            } else {
                                skipped += 1
                            }
                        }

                        else -> skipped += 1
                    }
                }
            }
        }

        val preview = SettingsBackupPreview(
            schemaVersion = schemaVersion,
            exportedAtMs = exportedAtMs,
            appVersionName = appVersionName,
            videoEnhanceMode = videoEnhanceMode,
            vodVideoEnhanceMode = vodVideoEnhanceMode,
            adAutoMuteEnabled = adAutoMuteEnabled,
            loadingCharacterStyle = loadingCharacterStyle,
            vodMediaCacheMaxBytes = vodMediaCacheMaxBytes,
            videoInfoVisible = videoInfoVisible,
            cctvWebControlsVisible = cctvWebControlsVisible,
            autoCheckUpdateEnabled = autoCheckUpdateEnabled,
            hasTmdbToken = hasTmdbToken,
            tmdbToken = tmdbToken,
            hasCustomApiBaseUrl = hasCustomApiBaseUrl,
            customApiBaseUrl = customApiBaseUrl,
            hasCustomImageBaseUrl = hasCustomImageBaseUrl,
            customImageBaseUrl = customImageBaseUrl,
            hasDoubanProxyBaseUrl = hasDoubanProxyBaseUrl,
            doubanProxyBaseUrl = doubanProxyBaseUrl,
            hasDoubanProxyEnabled = hasDoubanProxyEnabled,
            doubanProxyEnabled = doubanProxyEnabled,
            hasDoubanProxyToken = hasDoubanProxyToken,
            doubanProxyToken = doubanProxyToken,
            hasDoubanTransportMode = hasDoubanTransportMode,
            doubanTransportMode = doubanTransportMode,
            skippedCount = skipped,
        )
        if (preview.applicableCount == 0 && skipped == 0) {
            return SettingsBackupParseResult.Failure(SettingsBackupParseResult.Failure.Reason.EMPTY_PAYLOAD)
        }
        return SettingsBackupParseResult.Success(preview)
    }

    fun applyImport(
        preview: SettingsBackupPreview,
        playerUiStore: PlayerUiBackupStore,
        metadataStore: VodMetadataConfigStore,
    ): SettingsBackupApplyResult {
        var applied = 0
        preview.videoEnhanceMode?.let {
            playerUiStore.setVideoEnhanceModeStorageValue(it)
            applied += 1
        }
        preview.vodVideoEnhanceMode?.let {
            playerUiStore.setVodVideoEnhanceModeStorageValue(it)
            applied += 1
        }
        preview.adAutoMuteEnabled?.let {
            playerUiStore.setAdAutoMuteEnabled(it)
            applied += 1
        }
        preview.loadingCharacterStyle?.let {
            playerUiStore.setLoadingCharacterStyleStorageValue(it)
            applied += 1
        }
        preview.vodMediaCacheMaxBytes?.let {
            playerUiStore.setVodMediaCacheMaxBytes(it)
            applied += 1
        }
        preview.videoInfoVisible?.let {
            playerUiStore.setVideoInfoVisible(it)
            applied += 1
        }
        preview.cctvWebControlsVisible?.let {
            playerUiStore.setCctvWebControlsVisible(it)
            applied += 1
        }
        preview.autoCheckUpdateEnabled?.let {
            playerUiStore.setAutoCheckUpdateEnabled(it)
            applied += 1
        }

        var tmdbChanged = false
        if (preview.hasTmdbToken) {
            val before = metadataStore.getTmdbReadAccessToken()
            metadataStore.setTmdbReadAccessToken(preview.tmdbToken)
            if (before != metadataStore.getTmdbReadAccessToken()) tmdbChanged = true
            applied += 1
        }
        if (preview.hasCustomApiBaseUrl) {
            val before = metadataStore.getCustomApiBaseUrl()
            metadataStore.setCustomApiBaseUrl(preview.customApiBaseUrl)
            if (before != metadataStore.getCustomApiBaseUrl()) tmdbChanged = true
            applied += 1
        }
        if (preview.hasCustomImageBaseUrl) {
            val before = metadataStore.getCustomImageBaseUrl()
            metadataStore.setCustomImageBaseUrl(preview.customImageBaseUrl)
            if (before != metadataStore.getCustomImageBaseUrl()) tmdbChanged = true
            applied += 1
        }
        if (preview.hasDoubanProxyBaseUrl) {
            val before = metadataStore.getDoubanProxyBaseUrl()
            metadataStore.setDoubanProxyBaseUrl(preview.doubanProxyBaseUrl)
            if (before != metadataStore.getDoubanProxyBaseUrl()) tmdbChanged = true
            applied += 1
        }
        if (preview.hasDoubanProxyEnabled) {
            val before = metadataStore.getDoubanProxyEnabled()
            metadataStore.setDoubanProxyEnabled(preview.doubanProxyEnabled ?: false)
            if (before != metadataStore.getDoubanProxyEnabled()) tmdbChanged = true
            applied += 1
        }
        if (preview.hasDoubanProxyToken) {
            val before = metadataStore.getDoubanProxyToken()
            metadataStore.setDoubanProxyToken(preview.doubanProxyToken)
            if (before != metadataStore.getDoubanProxyToken()) tmdbChanged = true
            applied += 1
        }
        if (preview.hasDoubanTransportMode) {
            val before = metadataStore.getDoubanTransportMode()
            metadataStore.setDoubanTransportMode(
                preview.doubanTransportMode ?: DoubanTransportMode.OFF,
            )
            if (before != metadataStore.getDoubanTransportMode()) tmdbChanged = true
            applied += 1
        } else if (preview.hasDoubanProxyBaseUrl || preview.hasDoubanProxyEnabled) {
            // 旧版备份没有模式键：按已恢复的代理开关与合法基址兼容推导 PROXY / OFF。
            val before = metadataStore.getDoubanTransportMode()
            val legacyMode = if (
                metadataStore.getDoubanProxyEnabled() &&
                metadataStore.getDoubanProxyBaseUrl().isNotEmpty()
            ) {
                DoubanTransportMode.PROXY
            } else {
                DoubanTransportMode.OFF
            }
            metadataStore.setDoubanTransportMode(legacyMode)
            if (before != metadataStore.getDoubanTransportMode()) tmdbChanged = true
        }
        return SettingsBackupApplyResult(appliedCount = applied, tmdbConfigChanged = tmdbChanged)
    }
}
