package com.livetv.android.ui.shared

import android.content.Context
import android.content.SharedPreferences

/** 手机首页默认落点：直播 / 影视。 */
enum class DefaultHomePage(val storageValue: String) {
    LIVE("live"),
    VOD("vod");

    companion object {
        fun fromStorageValue(raw: String?): DefaultHomePage =
            values().firstOrNull { it.storageValue == raw } ?: LIVE
    }
}

/**
 * 轻量偏好读写后端接口（纯 Kotlin，便于纯 JVM 单元测试）。
 */
internal interface PlayerUiPreferenceBackend {
    fun getString(key: String, defaultValue: String?): String?
    fun putString(key: String, value: String)
    fun getStringSet(key: String, defaultValue: Set<String>): Set<String>
    fun putStringSet(key: String, value: Set<String>)
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
}

/**
 * 手机端 UI 偏好的纯 Kotlin 存取逻辑（可独立单测）。
 */
internal class PlayerUiPreferenceStore(
    private val backend: PlayerUiPreferenceBackend,
) : com.livetv.android.data.settings.PlayerUiBackupStore {
    fun getLastPlayedChannelId(): String? =
        backend.getString(KEY_LAST_PLAYED, null)

    fun setLastPlayedChannelId(channelId: String) {
        backend.putString(KEY_LAST_PLAYED, channelId)
    }

    fun getFavoriteChannelIds(): Set<String> =
        backend.getStringSet(KEY_FAVORITES, emptySet()).toSet()

    fun toggleFavoriteChannel(channelId: String): Boolean {
        val current = getFavoriteChannelIds().toMutableSet()
        val nowFavorite = if (current.contains(channelId)) {
            current.remove(channelId)
            false
        } else {
            current.add(channelId)
            true
        }
        backend.putStringSet(KEY_FAVORITES, current)
        return nowFavorite
    }

    /** CCTV 网页控件是否处于显示态（默认 `false`，即纯净模式）。 */
    override fun isCctvWebControlsVisible(): Boolean =
        backend.getBoolean(KEY_CCTV_WEB_CONTROLS_VISIBLE, false)

    override fun setCctvWebControlsVisible(visible: Boolean) {
        backend.putBoolean(KEY_CCTV_WEB_CONTROLS_VISIBLE, visible)
    }

    /** 实时画质增强档位持久化读写（默认 `off`）。 */
    override fun getVideoEnhanceModeStorageValue(): String =
        backend.getString(KEY_VIDEO_ENHANCE_MODE, "off") ?: "off"

    override fun setVideoEnhanceModeStorageValue(storageValue: String) {
        backend.putString(KEY_VIDEO_ENHANCE_MODE, storageValue)
    }

    /** 点播画质增强档位持久化读写，与直播偏好隔离（默认 `off`）。 */
    override fun getVodVideoEnhanceModeStorageValue(): String =
        backend.getString(KEY_VOD_VIDEO_ENHANCE_MODE, "off") ?: "off"

    override fun setVodVideoEnhanceModeStorageValue(storageValue: String) {
        backend.putString(KEY_VOD_VIDEO_ENHANCE_MODE, storageValue)
    }

    /** 视频播放信息悬浮条是否显示（默认 `true`）。 */
    override fun isVideoInfoVisible(): Boolean =
        backend.getBoolean(KEY_VIDEO_INFO_VISIBLE, true)

    override fun setVideoInfoVisible(visible: Boolean) {
        backend.putBoolean(KEY_VIDEO_INFO_VISIBLE, visible)
    }

    /** 原生播放器广告语音自动静音开关（默认 `false`）。 */
    override fun isAdAutoMuteEnabled(): Boolean =
        backend.getBoolean(KEY_AD_AUTO_MUTE_ENABLED, false)

    override fun setAdAutoMuteEnabled(enabled: Boolean) {
        backend.putBoolean(KEY_AD_AUTO_MUTE_ENABLED, enabled)
    }

    /** 加载动图角色风格持久化读写（默认 `maid`）。 */
    override fun getLoadingCharacterStyleStorageValue(): String =
        backend.getString(KEY_LOADING_CHARACTER_STYLE, "maid") ?: "maid"

    override fun setLoadingCharacterStyleStorageValue(storageValue: String) {
        backend.putString(KEY_LOADING_CHARACTER_STYLE, storageValue)
    }

    /** 默认首页持久化读写，非法/未知值回退直播。 */
    fun getDefaultHomePage(): DefaultHomePage =
        DefaultHomePage.fromStorageValue(
            backend.getString(KEY_DEFAULT_HOME_PAGE, DefaultHomePage.LIVE.storageValue),
        )

    fun setDefaultHomePage(page: DefaultHomePage) {
        backend.putString(KEY_DEFAULT_HOME_PAGE, page.storageValue)
    }

    /** 记录 CCTV 频道访问频次与跳转习惯（from -> to），用于概率命中预热。 */
    fun recordCctvSwitch(fromChannelId: String?, toChannelId: String) {
        val toKey = normalizeCctvKey(toChannelId) ?: return
        val freqs = parseCountMap(backend.getString(KEY_CCTV_CHANNEL_FREQ, null)).toMutableMap()
        freqs[toKey] = (freqs[toKey] ?: 0) + 1
        backend.putString(KEY_CCTV_CHANNEL_FREQ, encodeCountMap(decayIfNeeded(freqs), MAX_FREQ_ENTRIES))

        val fromKey = normalizeCctvKey(fromChannelId)
        if (fromKey != null && fromKey != toKey) {
            val trans = parseCountMap(backend.getString(KEY_CCTV_CHANNEL_TRANSITIONS, null)).toMutableMap()
            val edge = "$fromKey>$toKey"
            trans[edge] = (trans[edge] ?: 0) + 1
            backend.putString(
                KEY_CCTV_CHANNEL_TRANSITIONS,
                encodeCountMap(decayIfNeeded(trans), MAX_TRANSITION_ENTRIES),
            )
        }
    }

    fun getCctvChannelFrequencies(): Map<String, Int> =
        parseCountMap(backend.getString(KEY_CCTV_CHANNEL_FREQ, null))

    fun getCctvChannelTransitions(): Map<String, Int> =
        parseCountMap(backend.getString(KEY_CCTV_CHANNEL_TRANSITIONS, null))

    /** 手机端点播媒体缓存上限（字节），非法值自动回落默认 384 MiB。 */
    override fun getVodMediaCacheMaxBytes(): Long {
        val raw = backend.getString(KEY_VOD_MEDIA_CACHE_MAX_BYTES, null)?.toLongOrNull()
        return if (raw != null && raw in MOBILE_VOD_CACHE_QUOTA_OPTIONS) {
            raw
        } else {
            DEFAULT_MOBILE_VOD_CACHE_MAX_BYTES
        }
    }

    override fun setVodMediaCacheMaxBytes(maxBytes: Long) {
        val valid = if (maxBytes in MOBILE_VOD_CACHE_QUOTA_OPTIONS) {
            maxBytes
        } else {
            DEFAULT_MOBILE_VOD_CACHE_MAX_BYTES
        }
        backend.putString(KEY_VOD_MEDIA_CACHE_MAX_BYTES, valid.toString())
    }

    fun getLoadingCopyOverrideUrl(): String? =
        backend.getString(KEY_LOADING_COPY_OVERRIDE_URL, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setLoadingCopyOverrideUrl(url: String?) {
        backend.putString(KEY_LOADING_COPY_OVERRIDE_URL, url?.trim().orEmpty())
    }

    fun getLastUpdateCheckMs(): Long =
        backend.getString(KEY_LAST_UPDATE_CHECK_MS, null)?.toLongOrNull() ?: 0L

    fun setLastUpdateCheckMs(timestampMs: Long) {
        backend.putString(KEY_LAST_UPDATE_CHECK_MS, timestampMs.toString())
    }

    fun getIgnoredUpdateVersionCode(): Int =
        backend.getString(KEY_IGNORED_UPDATE_VERSION_CODE, null)?.toIntOrNull() ?: 0

    fun setIgnoredUpdateVersionCode(versionCode: Int) {
        backend.putString(KEY_IGNORED_UPDATE_VERSION_CODE, versionCode.toString())
    }

    /** 自动检查更新开关（默认 `true`，手机与电视共享同一个偏好键）。 */
    override fun isAutoCheckUpdateEnabled(): Boolean =
        backend.getBoolean(KEY_AUTO_CHECK_UPDATE_ENABLED, true)

    override fun setAutoCheckUpdateEnabled(enabled: Boolean) {
        backend.putBoolean(KEY_AUTO_CHECK_UPDATE_ENABLED, enabled)
    }

    fun getUpdateManifestOverrideUrl(): String? =
        backend.getString(KEY_UPDATE_MANIFEST_OVERRIDE_URL, null)?.trim()?.takeIf { it.isNotEmpty() }

    fun setUpdateManifestOverrideUrl(url: String?) {
        backend.putString(KEY_UPDATE_MANIFEST_OVERRIDE_URL, url?.trim().orEmpty())
    }

    private fun normalizeCctvKey(channelId: String?): String? {
        val raw = channelId?.trim()?.lowercase()?.removePrefix("cctv:").orEmpty()
        return raw.takeIf { it.isNotEmpty() && !it.contains(',') && !it.contains('=') && !it.contains('>') }
    }

    private fun decayIfNeeded(map: MutableMap<String, Int>): Map<String, Int> {
        val maxVal = map.values.maxOrNull() ?: 0
        if (maxVal <= DECAY_THRESHOLD) return map
        return map.mapValues { (_, v) -> maxOf(1, v / 2) }
    }

    private fun parseCountMap(raw: String?): Map<String, Int> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, Int>()
        raw.split(',').forEach { entry ->
            val idx = entry.indexOf('=')
            if (idx <= 0 || idx >= entry.length - 1) return@forEach
            val key = entry.substring(0, idx).trim()
            val count = entry.substring(idx + 1).trim().toIntOrNull() ?: return@forEach
            if (key.isNotEmpty() && count > 0) {
                out[key] = count
            }
        }
        return out
    }

    private fun encodeCountMap(map: Map<String, Int>, limit: Int): String =
        map.entries
            .sortedByDescending { it.value }
            .take(limit)
            .joinToString(",") { "${it.key}=${it.value}" }

    companion object {
        const val KEY_VOD_MEDIA_CACHE_MAX_BYTES = "vod_media_cache_max_bytes"
        const val QUOTA_256_MIB: Long = 256L * 1024L * 1024L
        const val QUOTA_384_MIB: Long = 384L * 1024L * 1024L
        const val QUOTA_512_MIB: Long = 512L * 1024L * 1024L
        const val QUOTA_1_GIB: Long = 1024L * 1024L * 1024L
        const val DEFAULT_MOBILE_VOD_CACHE_MAX_BYTES: Long = QUOTA_384_MIB
        val MOBILE_VOD_CACHE_QUOTA_OPTIONS: List<Long> = listOf(
            QUOTA_256_MIB,
            QUOTA_384_MIB,
            QUOTA_512_MIB,
            QUOTA_1_GIB,
        )

        const val KEY_LAST_PLAYED = "last_played_channel_id"
        const val KEY_FAVORITES = "favorite_channel_ids"
        const val KEY_CCTV_WEB_CONTROLS_VISIBLE = "cctv_web_controls_visible"
        const val KEY_VIDEO_ENHANCE_MODE = "video_enhance_mode"
        const val KEY_VOD_VIDEO_ENHANCE_MODE = "vod_video_enhance_mode"
        const val KEY_VIDEO_INFO_VISIBLE = "video_info_visible"
        const val KEY_AD_AUTO_MUTE_ENABLED = "ad_auto_mute_enabled"
        const val KEY_LOADING_CHARACTER_STYLE = "loading_character_style"
        const val KEY_DEFAULT_HOME_PAGE = "default_home_page"
        const val KEY_CCTV_CHANNEL_FREQ = "cctv_channel_freq"
        const val KEY_CCTV_CHANNEL_TRANSITIONS = "cctv_channel_transitions"
        const val KEY_LOADING_COPY_OVERRIDE_URL = "debug_loading_copy_override_url"
        const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
        const val KEY_IGNORED_UPDATE_VERSION_CODE = "ignored_update_version_code"
        const val KEY_AUTO_CHECK_UPDATE_ENABLED = "auto_check_update_enabled"
        const val KEY_UPDATE_MANIFEST_OVERRIDE_URL = "debug_update_manifest_override_url"
        private const val MAX_FREQ_ENTRIES = 24
        private const val MAX_TRANSITION_ENTRIES = 32
        private const val DECAY_THRESHOLD = 500
    }
}

/**
 * 手机/平板与播放页共享的本地轻量 UI 偏好（上次播放频道 + 本地收藏 + CCTV 网页控件模式）。
 */
object PlayerUiPreferences {

    private const val PREFS_NAME = "livetv_mobile_ui"

    internal fun storeForBackup(context: Context): PlayerUiPreferenceStore = store(context)

    fun getLastPlayedChannelId(context: Context): String? =
        store(context).getLastPlayedChannelId()

    fun setLastPlayedChannelId(context: Context, channelId: String) {
        store(context).setLastPlayedChannelId(channelId)
    }

    fun getFavoriteChannelIds(context: Context): Set<String> =
        store(context).getFavoriteChannelIds()

    /**
     * 切换收藏状态并返回切换后是否处于已收藏状态。
     */
    fun toggleFavoriteChannel(context: Context, channelId: String): Boolean =
        store(context).toggleFavoriteChannel(channelId)

    /** CCTV 网页控件持久化状态：默认 `false`（纯净模式）。 */
    fun isCctvWebControlsVisible(context: Context): Boolean =
        store(context).isCctvWebControlsVisible()

    /** 持久化保存 CCTV 网页控件开关状态。 */
    fun setCctvWebControlsVisible(context: Context, visible: Boolean) {
        store(context).setCctvWebControlsVisible(visible)
    }

    /** 读取画质增强档位（默认 [com.livetv.android.util.VideoEnhanceMode.OFF]）。 */
    fun getVideoEnhanceMode(context: Context): com.livetv.android.util.VideoEnhanceMode =
        com.livetv.android.util.VideoEnhanceMode.fromStorageValue(
            store(context).getVideoEnhanceModeStorageValue()
        )

    /** 持久化保存画质增强档位。 */
    fun setVideoEnhanceMode(context: Context, mode: com.livetv.android.util.VideoEnhanceMode) {
        store(context).setVideoEnhanceModeStorageValue(mode.storageValue)
    }

    /** 读取点播画质增强档位，与直播偏好隔离（默认 [com.livetv.android.util.VideoEnhanceMode.OFF]）。 */
    fun getVodVideoEnhanceMode(context: Context): com.livetv.android.util.VideoEnhanceMode =
        com.livetv.android.util.VideoEnhanceMode.fromStorageValue(
            store(context).getVodVideoEnhanceModeStorageValue()
        )

    /** 持久化保存点播画质增强档位。 */
    fun setVodVideoEnhanceMode(context: Context, mode: com.livetv.android.util.VideoEnhanceMode) {
        store(context).setVodVideoEnhanceModeStorageValue(mode.storageValue)
    }

    /** 读取视频播放信息悬浮条是否显示（默认 `true`）。 */
    fun isVideoInfoVisible(context: Context): Boolean =
        store(context).isVideoInfoVisible()

    /** 持久化保存视频播放信息悬浮条开关。 */
    fun setVideoInfoVisible(context: Context, visible: Boolean) {
        store(context).setVideoInfoVisible(visible)
    }

    /** 读取广告语音自动静音开关（默认 `false`）。 */
    fun isAdAutoMuteEnabled(context: Context): Boolean =
        store(context).isAdAutoMuteEnabled()

    /** 持久化保存广告语音自动静音开关。 */
    fun setAdAutoMuteEnabled(context: Context, enabled: Boolean) {
        store(context).setAdAutoMuteEnabled(enabled)
    }

    /** 读取加载动图角色风格（默认 [com.livetv.android.ui.shared.playerloading.LoadingCharacterStyle.MAID]）。 */
    fun getLoadingCharacterStyle(context: Context): com.livetv.android.ui.shared.playerloading.LoadingCharacterStyle =
        com.livetv.android.ui.shared.playerloading.LoadingCharacterStyle.fromStorageValue(
            store(context).getLoadingCharacterStyleStorageValue()
        )

    /** 持久化保存加载动图角色风格。 */
    fun setLoadingCharacterStyle(
        context: Context,
        style: com.livetv.android.ui.shared.playerloading.LoadingCharacterStyle,
    ) {
        store(context).setLoadingCharacterStyleStorageValue(style.storageValue)
    }

    /** 读取默认首页（直播 / 影视），非法值回退直播。 */
    fun getDefaultHomePage(context: Context): DefaultHomePage =
        store(context).getDefaultHomePage()

    /** 持久化保存默认首页。 */
    fun setDefaultHomePage(context: Context, page: DefaultHomePage) {
        store(context).setDefaultHomePage(page)
    }

    /** 记录 CCTV 频道访问频次与跳转习惯（from -> to）。 */
    fun recordCctvSwitch(context: Context, fromChannelId: String?, toChannelId: String) {
        store(context).recordCctvSwitch(fromChannelId, toChannelId)
    }

    /** 读取 CCTV 频道访问频次表（key 为规范化频道 key，如 `cctv1`）。 */
    fun getCctvChannelFrequencies(context: Context): Map<String, Int> =
        store(context).getCctvChannelFrequencies()

    /** 读取 CCTV 频道跳转频次表（key 为 `from>to`）。 */
    fun getCctvChannelTransitions(context: Context): Map<String, Int> =
        store(context).getCctvChannelTransitions()

    /** Debug 专属：读取远程加载文案覆盖 URL（与业务缓存文件隔离）。 */
    fun getLoadingCopyOverrideUrl(context: Context): String? =
        store(context).getLoadingCopyOverrideUrl()

    /** Debug 专属：设置或清除远程加载文案覆盖 URL。 */
    fun setLoadingCopyOverrideUrl(context: Context, url: String?) {
        store(context).setLoadingCopyOverrideUrl(url)
    }

    fun getLastUpdateCheckMs(context: Context): Long =
        store(context).getLastUpdateCheckMs()

    fun setLastUpdateCheckMs(context: Context, timestampMs: Long) {
        store(context).setLastUpdateCheckMs(timestampMs)
    }

    fun getIgnoredUpdateVersionCode(context: Context): Int =
        store(context).getIgnoredUpdateVersionCode()

    fun setIgnoredUpdateVersionCode(context: Context, versionCode: Int) {
        store(context).setIgnoredUpdateVersionCode(versionCode)
    }

    /** 读取自动检查更新开关（默认 `true`）。 */
    fun isAutoCheckUpdateEnabled(context: Context): Boolean =
        store(context).isAutoCheckUpdateEnabled()

    /** 持久化保存自动检查更新开关。 */
    fun setAutoCheckUpdateEnabled(context: Context, enabled: Boolean) {
        store(context).setAutoCheckUpdateEnabled(enabled)
    }

    /** 手机端点播媒体缓存容量可选档位（256 MiB / 384 MiB / 512 MiB / 1 GiB）。 */
    val MOBILE_VOD_CACHE_QUOTA_OPTIONS: List<Long>
        get() = PlayerUiPreferenceStore.MOBILE_VOD_CACHE_QUOTA_OPTIONS

    fun getVodMediaCacheMaxBytes(context: Context): Long =
        store(context).getVodMediaCacheMaxBytes()

    fun setVodMediaCacheMaxBytes(context: Context, maxBytes: Long) {
        store(context).setVodMediaCacheMaxBytes(maxBytes)
    }

    /** Debug 专属：读取 `update.json` 覆盖 URL。 */
    fun getUpdateManifestOverrideUrl(context: Context): String? =
        store(context).getUpdateManifestOverrideUrl()

    /** Debug 专属：设置或清除 `update.json` 覆盖 URL。 */
    fun setUpdateManifestOverrideUrl(context: Context, url: String?) {
        store(context).setUpdateManifestOverrideUrl(url)
    }

    private fun store(context: Context): PlayerUiPreferenceStore =
        PlayerUiPreferenceStore(SharedPrefsBackend(prefs(context)))

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private class SharedPrefsBackend(
        private val prefs: SharedPreferences,
    ) : PlayerUiPreferenceBackend {
        override fun getString(key: String, defaultValue: String?): String? =
            prefs.getString(key, defaultValue)

        override fun putString(key: String, value: String) {
            prefs.edit().putString(key, value).apply()
        }

        override fun getStringSet(key: String, defaultValue: Set<String>): Set<String> =
            prefs.getStringSet(key, defaultValue)?.toSet().orEmpty()

        override fun putStringSet(key: String, value: Set<String>) {
            prefs.edit().putStringSet(key, value).apply()
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            prefs.getBoolean(key, defaultValue)

        override fun putBoolean(key: String, value: Boolean) {
            prefs.edit().putBoolean(key, value).apply()
        }
    }
}
