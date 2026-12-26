package com.livetv.android.data.vod

import android.content.Context
import android.content.SharedPreferences
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.net.URI

/** L1 发现页元数据入口三态（未配置隐藏 / 联网就绪 / 断网读缓存 / 无缓存可重试）。 */
enum class VodDiscoveryEntryState {
    HIDDEN_UNCONFIGURED,
    READY_ONLINE,
    OFFLINE_CACHE,
    OFFLINE_RETRYABLE,
}

/** 便于纯 JVM 单测注入的轻量键值存储后端。 */
interface VodKeyValueBackend {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
}

internal class SharedPrefsKeyValueBackend(
    private val prefs: SharedPreferences,
) : VodKeyValueBackend {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        val editor = prefs.edit()
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.apply()
    }
}

/**
 * 元数据提供方配置存储（独立 `vod_metadata_config_prefs`，与直播偏好完全隔离）。
 *
 * 存储可选 TMDB Read Access Token 与可选自定义 HTTPS 反代基址；
 * 反代基址写入与读取均通过 [VodUrlSafetyPolicy] 强制校验 HTTPS 且拒绝私网/回环 IP。
 */
class VodMetadataConfigStore(
    private val backend: VodKeyValueBackend,
) {
    constructor(context: Context) : this(
        SharedPrefsKeyValueBackend(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        ),
    )

    fun getTmdbReadAccessToken(): String? =
        backend.getString(KEY_TMDB_TOKEN)?.trim()?.takeIf { it.isNotEmpty() }

    fun setTmdbReadAccessToken(token: String?) {
        val cleaned = token?.trim()?.takeIf { it.isNotEmpty() }
        backend.putString(KEY_TMDB_TOKEN, cleaned)
    }

    /** 读取自定义 API 反代基址；读取期同样校验安全性，非法值按 null 忽略。 */
    fun getCustomApiBaseUrl(): String? =
        sanitizeBaseUrl(backend.getString(KEY_CUSTOM_API_BASE_URL))

    /** 写入自定义 API 反代基址；传入 null/空串表示清除；非法地址拒绝保存并返回 false。 */
    fun setCustomApiBaseUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) {
            backend.putString(KEY_CUSTOM_API_BASE_URL, null)
            return true
        }
        val safe = sanitizeBaseUrl(rawUrl) ?: return false
        backend.putString(KEY_CUSTOM_API_BASE_URL, safe)
        return true
    }

    /** 读取自定义图片反代基址；读取期同样校验安全性。 */
    fun getCustomImageBaseUrl(): String? =
        sanitizeBaseUrl(backend.getString(KEY_CUSTOM_IMAGE_BASE_URL))

    /** 写入自定义图片反代基址；传入 null/空串表示清除；非法地址拒绝保存并返回 false。 */
    fun setCustomImageBaseUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) {
            backend.putString(KEY_CUSTOM_IMAGE_BASE_URL, null)
            return true
        }
        val safe = sanitizeBaseUrl(rawUrl) ?: return false
        backend.putString(KEY_CUSTOM_IMAGE_BASE_URL, safe)
        return true
    }

    /** 当前有效 API 基址：已配置安全反代时优先反代（自动补齐 `/3`，无双斜杠），否则返回 TMDB 官方基址。 */
    fun effectiveApiBaseUrl(): String {
        val custom = getCustomApiBaseUrl() ?: return DEFAULT_TMDB_API_BASE_URL
        return if (custom.endsWith("/3")) custom else "$custom/3"
    }

    /**
     * 当前有效图片基址：
     * 1. 优先显式配置的自定义图片反代（自动补齐 `/t/p`，无双斜杠）；
     * 2. 未单独配置图片反代但配置了 API 反代时，自动跟随同一反代域名并拼接 `/t/p`；
     * 3. 均未配置时回退 TMDB 官方图片基址。
     */
    fun effectiveImageBaseUrl(): String {
        val customImage = getCustomImageBaseUrl()
        if (customImage != null) {
            return if (customImage.endsWith("/t/p")) customImage else "$customImage/t/p"
        }
        val customApi = getCustomApiBaseUrl() ?: return DEFAULT_TMDB_IMAGE_BASE_URL
        val root = customApi.removeSuffix("/3").removeSuffix("/t/p").trimEnd('/')
        return "$root/t/p"
    }

    /** 是否已配置有效 TMDB 凭据。 */
    fun isConfigured(): Boolean = getTmdbReadAccessToken() != null

    /** 计算 L1 元数据入口状态：未配置隐藏，联网就绪，断网有缓存读缓存，无缓存可重试。 */
    fun resolveEntryState(isOnline: Boolean, hasCache: Boolean): VodDiscoveryEntryState = when {
        !isConfigured() -> VodDiscoveryEntryState.HIDDEN_UNCONFIGURED
        isOnline -> VodDiscoveryEntryState.READY_ONLINE
        hasCache -> VodDiscoveryEntryState.OFFLINE_CACHE
        else -> VodDiscoveryEntryState.OFFLINE_RETRYABLE
    }

    fun clear() {
        backend.putString(KEY_TMDB_TOKEN, null)
        backend.putString(KEY_CUSTOM_API_BASE_URL, null)
        backend.putString(KEY_CUSTOM_IMAGE_BASE_URL, null)
    }

    companion object {
        const val PREFS_NAME: String = "vod_metadata_config_prefs"
        const val DEFAULT_TMDB_API_BASE_URL: String = "https://api.themoviedb.org/3"
        const val DEFAULT_TMDB_IMAGE_BASE_URL: String = "https://image.tmdb.org/t/p"

        private const val KEY_TMDB_TOKEN = "tmdb_read_access_token"
        private const val KEY_CUSTOM_API_BASE_URL = "tmdb_custom_api_base_url"
        private const val KEY_CUSTOM_IMAGE_BASE_URL = "tmdb_custom_image_base_url"

        /** 校验反代基址：必须为 HTTPS，无 userinfo/query/fragment，且通过 [VodUrlSafetyPolicy]。 */
        fun sanitizeBaseUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
            if (!trimmed.startsWith("https://", ignoreCase = true)) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
            if (!VodUrlSafetyPolicy.isAllowed(trimmed)) return null
            return trimmed
        }
    }
}
