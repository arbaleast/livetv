package com.livetv.android.data.vod

import android.content.Context
import android.content.SharedPreferences
import com.livetv.android.domain.vod.VodUrlSafetyPolicy
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/** L1 发现页元数据入口三态（未配置隐藏 / 联网就绪 / 断网读缓存 / 无缓存可重试）。 */
enum class VodDiscoveryEntryState {
    HIDDEN_UNCONFIGURED,
    READY_ONLINE,
    OFFLINE_CACHE,
    OFFLINE_RETRYABLE,
}

/** 豆瓣数据源模式：OFF 关闭 / DIRECT 客户端直连 / PROXY 自建代理。 */
enum class DoubanTransportMode(val wireValue: String) {
    OFF("off"),
    DIRECT("direct"),
    PROXY("proxy");

    companion object {
        fun fromWire(raw: String?): DoubanTransportMode? =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase() }
    }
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
    private val doubanConfigListeners = CopyOnWriteArrayList<() -> Unit>()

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

    /** 豆瓣代理基址：默认空串；读取时规范化，非法值按空串处理。 */
    fun getDoubanProxyBaseUrl(): String =
        sanitizeDoubanProxyBaseUrl(backend.getString(KEY_DOUBAN_PROXY_BASE_URL)).orEmpty()

    /** 保存豆瓣代理基址；非法地址拒绝保存并返回 false，值变化时通知熔断重置。 */
    fun setDoubanProxyBaseUrl(rawUrl: String?): Boolean {
        val old = getDoubanProxyBaseUrl()
        if (rawUrl.isNullOrBlank()) {
            if (old.isNotEmpty()) {
                backend.putString(KEY_DOUBAN_PROXY_BASE_URL, null)
                notifyDoubanConfigChanged()
            }
            return true
        }
        val safe = sanitizeDoubanProxyBaseUrl(rawUrl) ?: return false
        if (safe != old) {
            backend.putString(KEY_DOUBAN_PROXY_BASE_URL, safe)
            notifyDoubanConfigChanged()
        }
        return true
    }

    /** 可选豆瓣代理 Bearer Token；默认空串，绝不在日志中输出。 */
    fun getDoubanProxyToken(): String =
        backend.getString(KEY_DOUBAN_PROXY_TOKEN)?.trim().orEmpty()

    fun setDoubanProxyToken(token: String?): Boolean {
        val old = getDoubanProxyToken()
        val cleaned = token?.trim().orEmpty()
        if (cleaned != old) {
            backend.putString(KEY_DOUBAN_PROXY_TOKEN, cleaned.takeIf { it.isNotEmpty() })
            notifyDoubanConfigChanged()
        }
        return true
    }

    /** 可选豆瓣代理开关；默认开启，但基址为空时整体仍为未配置。 */
    fun getDoubanProxyEnabled(): Boolean =
        backend.getString(KEY_DOUBAN_PROXY_ENABLED)?.trim()?.lowercase() != "false"

    fun setDoubanProxyEnabled(enabled: Boolean): Boolean {
        val old = getDoubanProxyEnabled()
        if (old != enabled) {
            backend.putString(KEY_DOUBAN_PROXY_ENABLED, if (enabled) null else "false")
            notifyDoubanConfigChanged()
        }
        return true
    }

    fun isDoubanProxyConfigured(): Boolean =
        getDoubanProxyEnabled() && getDoubanProxyBaseUrl().isNotEmpty()

    /**
     * 豆瓣数据源模式；尚未写入 `douban_transport_mode` 时按旧代理开关与合法代理地址
     * 做无损迁移：旧开关为真且地址非空合法 → `PROXY`，否则 `OFF`。
     */
    fun getDoubanTransportMode(): DoubanTransportMode {
        val raw = backend.getString(KEY_DOUBAN_TRANSPORT_MODE)?.trim()
        if (!raw.isNullOrEmpty()) {
            return DoubanTransportMode.fromWire(raw) ?: DoubanTransportMode.OFF
        }
        return if (getDoubanProxyEnabled() && getDoubanProxyBaseUrl().isNotEmpty()) {
            DoubanTransportMode.PROXY
        } else {
            DoubanTransportMode.OFF
        }
    }

    /** 保存模式并同步旧代理开关（仅 PROXY 为 true），值实际变化时通知监听器。 */
    fun setDoubanTransportMode(mode: DoubanTransportMode): Boolean {
        val oldMode = getDoubanTransportMode()
        val oldProxyEnabled = getDoubanProxyEnabled()
        val desiredProxyEnabled = mode == DoubanTransportMode.PROXY
        backend.putString(KEY_DOUBAN_TRANSPORT_MODE, mode.wireValue)
        backend.putString(KEY_DOUBAN_PROXY_ENABLED, if (desiredProxyEnabled) "true" else "false")
        if (oldMode != mode || oldProxyEnabled != desiredProxyEnabled) {
            notifyDoubanConfigChanged()
        }
        return true
    }

    /** 可选个人 Cookie（仅 DIRECT 模式使用）；读取时剔除 CR/LF 并 trim。 */
    fun getDoubanDirectCookie(): String =
        sanitizeDoubanCookie(backend.getString(KEY_DOUBAN_DIRECT_COOKIE))

    /** 保存个人 Cookie；值实际变化时通知监听器。绝不写入日志、异常或 Toast。 */
    fun setDoubanDirectCookie(cookie: String?): Boolean {
        val old = getDoubanDirectCookie()
        val cleaned = sanitizeDoubanCookie(cookie)
        if (cleaned != old) {
            backend.putString(KEY_DOUBAN_DIRECT_COOKIE, cleaned.takeIf { it.isNotEmpty() })
            notifyDoubanConfigChanged()
        }
        return true
    }

    fun addDoubanConfigChangedListener(listener: () -> Unit) {
        doubanConfigListeners += listener
    }

    fun removeDoubanConfigChangedListener(listener: () -> Unit) {
        doubanConfigListeners -= listener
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
        val hadDoubanConfig = backend.getString(KEY_DOUBAN_PROXY_BASE_URL) != null ||
            backend.getString(KEY_DOUBAN_PROXY_TOKEN) != null ||
            backend.getString(KEY_DOUBAN_PROXY_ENABLED) != null ||
            backend.getString(KEY_DOUBAN_TRANSPORT_MODE) != null ||
            backend.getString(KEY_DOUBAN_DIRECT_COOKIE) != null
        backend.putString(KEY_TMDB_TOKEN, null)
        backend.putString(KEY_CUSTOM_API_BASE_URL, null)
        backend.putString(KEY_CUSTOM_IMAGE_BASE_URL, null)
        backend.putString(KEY_DOUBAN_PROXY_BASE_URL, null)
        backend.putString(KEY_DOUBAN_PROXY_TOKEN, null)
        backend.putString(KEY_DOUBAN_PROXY_ENABLED, null)
        backend.putString(KEY_DOUBAN_TRANSPORT_MODE, null)
        backend.putString(KEY_DOUBAN_DIRECT_COOKIE, null)
        if (hadDoubanConfig) notifyDoubanConfigChanged()
    }

    private fun notifyDoubanConfigChanged() {
        doubanConfigListeners.forEach { listener ->
            runCatching { listener() }
        }
    }

    companion object {
        const val PREFS_NAME: String = "vod_metadata_config_prefs"
        const val DEFAULT_TMDB_API_BASE_URL: String = "https://api.themoviedb.org/3"
        const val DEFAULT_TMDB_IMAGE_BASE_URL: String = "https://image.tmdb.org/t/p"

        private const val KEY_TMDB_TOKEN = "tmdb_read_access_token"
        private const val KEY_CUSTOM_API_BASE_URL = "tmdb_custom_api_base_url"
        private const val KEY_CUSTOM_IMAGE_BASE_URL = "tmdb_custom_image_base_url"
        private const val KEY_DOUBAN_PROXY_BASE_URL = "douban_proxy_base_url"
        private const val KEY_DOUBAN_PROXY_TOKEN = "douban_proxy_token"
        private const val KEY_DOUBAN_PROXY_ENABLED = "douban_proxy_enabled"
        const val KEY_DOUBAN_TRANSPORT_MODE = "douban_transport_mode"
        private const val KEY_DOUBAN_DIRECT_COOKIE = "douban_direct_cookie"

        private fun sanitizeDoubanCookie(raw: String?): String =
            raw.orEmpty()
                .filterNot { it == '\r' || it == '\n' }
                .trim()

        /** 校验反代基址：必须为 HTTPS，无 userinfo/query/fragment，且通过 [VodUrlSafetyPolicy]。 */
        fun sanitizeBaseUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
            if (!trimmed.startsWith("https://", ignoreCase = true)) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
            if (!VodUrlSafetyPolicy.isAllowed(trimmed)) return null
            return trimmed
        }

        /** 豆瓣代理基址允许 http / https；拒绝 userinfo、query 与 fragment。 */
        fun sanitizeDoubanProxyBaseUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
            if (uri.host.isNullOrBlank()) return null
            return trimmed
        }
    }
}

/** 豆瓣熔断状态轻量持久化：独立 `vod_douban_breaker_prefs`，不进入缓存清理范围。 */
class SharedPrefsDoubanBreakerStore(context: Context) : DoubanCircuitBreakerStore {
    private val prefs: SharedPreferences = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun readState(): String? = prefs.getString(KEY_STATE, null)

    override fun readOpenUntilMs(): Long? =
        if (prefs.contains(KEY_OPEN_UNTIL_MS)) prefs.getLong(KEY_OPEN_UNTIL_MS, 0L) else null

    override fun readBackoffLevel(): Int? =
        if (prefs.contains(KEY_BACKOFF_LEVEL)) prefs.getInt(KEY_BACKOFF_LEVEL, 0) else null

    override fun write(state: String?, openUntilMs: Long, backoffLevel: Int) {
        prefs.edit().apply {
            if (state == null) remove(KEY_STATE) else putString(KEY_STATE, state)
            putLong(KEY_OPEN_UNTIL_MS, openUntilMs)
            putInt(KEY_BACKOFF_LEVEL, backoffLevel)
        }.apply()
    }

    override fun clear() {
        prefs.edit()
            .remove(KEY_STATE)
            .remove(KEY_OPEN_UNTIL_MS)
            .remove(KEY_BACKOFF_LEVEL)
            .apply()
    }

    companion object {
        const val PREFS_NAME: String = "vod_douban_breaker_prefs"
        private const val KEY_STATE = "douban_breaker_state"
        private const val KEY_OPEN_UNTIL_MS = "douban_breaker_open_until_ms"
        private const val KEY_BACKOFF_LEVEL = "douban_breaker_backoff_level"
    }
}
