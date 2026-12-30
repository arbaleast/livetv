package com.livetv.android.data.settings

import com.livetv.android.data.vod.DoubanTransportMode
import com.livetv.android.data.vod.VodKeyValueBackend
import com.livetv.android.data.vod.VodMetadataConfigStore
import com.livetv.android.ui.shared.PlayerUiPreferenceBackend
import com.livetv.android.ui.shared.PlayerUiPreferenceStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class SettingsBackupCodecTest {

    private class FakeUiBackend : PlayerUiPreferenceBackend {
        val strings = HashMap<String, String>()
        val sets = HashMap<String, Set<String>>()
        val bools = HashMap<String, Boolean>()

        override fun getString(key: String, defaultValue: String?): String? = strings[key] ?: defaultValue
        override fun putString(key: String, value: String) { strings[key] = value }
        override fun getStringSet(key: String, defaultValue: Set<String>): Set<String> = sets[key] ?: defaultValue
        override fun putStringSet(key: String, value: Set<String>) { sets[key] = value.toSet() }
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = bools[key] ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { bools[key] = value }
    }

    private class FakeMetaBackend : VodKeyValueBackend {
        val map = HashMap<String, String?>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    @Test
    fun `export then import round-trip preserves all 15 whitelisted settings`() {
        val srcUi = PlayerUiPreferenceStore(FakeUiBackend()).apply {
            setVideoEnhanceModeStorageValue("strong")
            setVodVideoEnhanceModeStorageValue("standard")
            setAdAutoMuteEnabled(true)
            setLoadingCharacterStyleStorageValue("hoodie")
            setVodMediaCacheMaxBytes(PlayerUiPreferenceStore.QUOTA_512_MIB)
            setVideoInfoVisible(false)
            setCctvWebControlsVisible(true)
            setAutoCheckUpdateEnabled(false)
            // 黑名单运行态与资产不应导出
            setLastPlayedChannelId("cctv:cctv1")
            toggleFavoriteChannel("cctv:cctv1")
            setLastUpdateCheckMs(123456L)
            setIgnoredUpdateVersionCode(99)
            setLoadingCopyOverrideUrl("https://debug.example/copy.json")
            setUpdateManifestOverrideUrl("https://debug.example/update.json")
        }
        val srcMeta = VodMetadataConfigStore(FakeMetaBackend()).apply {
            setTmdbReadAccessToken("secret-token-123")
            setCustomApiBaseUrl("https://tmdb-proxy.example.com")
            setCustomImageBaseUrl("https://img-proxy.example.com")
            setDoubanProxyBaseUrl("https://douban-proxy.example.com")
            setDoubanProxyToken("douban-secret-token-456")
        }

        val exported = SettingsBackupCodec.exportJson(srcUi, srcMeta, appVersionName = "1.2.3", nowMs = 1700000000000L)
        assertFalse(exported.contains("favorite_channel_ids"))
        assertFalse(exported.contains("last_played_channel_id"))
        assertFalse(exported.contains("last_update_check_ms"))
        assertFalse(exported.contains("ignored_update_version_code"))
        assertFalse(exported.contains("debug_loading_copy_override_url"))
        assertFalse(exported.contains("debug_update_manifest_override_url"))

        val parsed = SettingsBackupCodec.parseImport(exported)
        assertTrue(parsed is SettingsBackupParseResult.Success)
        val preview = (parsed as SettingsBackupParseResult.Success).preview
        assertEquals(15, preview.applicableCount)
        assertEquals(0, preview.skippedCount)
        assertTrue(preview.includesTmdbSecret)
        assertTrue(preview.includesDoubanConfig)
        assertTrue(preview.includesDoubanSecret)
        assertEquals(DoubanTransportMode.PROXY, preview.doubanTransportMode)

        val dstUi = PlayerUiPreferenceStore(FakeUiBackend())
        val dstMeta = VodMetadataConfigStore(FakeMetaBackend())
        val applied = SettingsBackupCodec.applyImport(preview, dstUi, dstMeta)
        assertEquals(15, applied.appliedCount)
        assertFalse(dstUi.isAutoCheckUpdateEnabled())
        assertTrue(applied.tmdbConfigChanged)
        assertEquals("https://douban-proxy.example.com", dstMeta.getDoubanProxyBaseUrl())
        assertEquals("douban-secret-token-456", dstMeta.getDoubanProxyToken())
        assertTrue(dstMeta.getDoubanProxyEnabled())
        assertEquals(DoubanTransportMode.PROXY, dstMeta.getDoubanTransportMode())

        val reExported = SettingsBackupCodec.exportJson(dstUi, dstMeta, appVersionName = "1.2.3", nowMs = 1700000000000L)
        assertEquals(exported, reExported)
    }

    @Test
    fun `douban proxy enable flag round-trips and invalid douban fields are skipped`() {
        val ui = PlayerUiPreferenceStore(FakeUiBackend())
        val src = VodMetadataConfigStore(FakeMetaBackend()).apply {
            setDoubanProxyBaseUrl("https://douban-proxy.example.com")
            setDoubanProxyEnabled(false)
        }
        val exported = SettingsBackupCodec.exportJson(ui, src, appVersionName = "1.2.3")
        val preview = (SettingsBackupCodec.parseImport(exported) as SettingsBackupParseResult.Success).preview
        assertFalse(preview.doubanProxyEnabled ?: true)
        val dst = VodMetadataConfigStore(FakeMetaBackend())
        SettingsBackupCodec.applyImport(preview, ui, dst)
        assertEquals("https://douban-proxy.example.com", dst.getDoubanProxyBaseUrl())
        assertFalse(dst.getDoubanProxyEnabled())

        val invalid = JSONObject().apply {
            put("schemaVersion", 1)
            put("vodMetadata", JSONObject().apply {
                put("douban_proxy_base_url", "ftp://bad.example.com")
                put("douban_proxy_enabled", "true")
                put("douban_proxy_token", 123)
            })
        }.toString()
        val invalidPreview = (SettingsBackupCodec.parseImport(invalid) as SettingsBackupParseResult.Success).preview
        assertEquals(0, invalidPreview.applicableCount)
        assertEquals(3, invalidPreview.skippedCount)
    }

    @Test
    fun `blacklist and invalid fields are skipped while valid fields apply`() {
        val json = JSONObject().apply {
            put("schemaVersion", 1)
            put("unknown_top", "x")
            put("playerUi", JSONObject().apply {
                put("video_enhance_mode", "invalid_mode")
                put("vod_video_enhance_mode", "strong")
                put("ad_auto_mute_enabled", "not_a_bool")
                put("loading_character_style", "unknown_style")
                put("vod_media_cache_max_bytes", 123456L) // 非四档
                put("video_info_visible", false)
                put("favorite_channel_ids", "cctv:1")
                put("last_update_check_ms", 99999L)
                put("debug_update_manifest_override_url", "https://evil.test")
            })
            put("vodMetadata", JSONObject().apply {
                put("tmdb_custom_api_base_url", "http://127.0.0.1:8080") // 非 HTTPS & 回环
                put("tmdb_read_access_token", "tok-ok")
            })
        }.toString()

        val parsed = SettingsBackupCodec.parseImport(json) as SettingsBackupParseResult.Success
        assertEquals(3, parsed.preview.applicableCount)
        assertEquals(9, parsed.preview.skippedCount)

        val ui = PlayerUiPreferenceStore(FakeUiBackend())
        val meta = VodMetadataConfigStore(FakeMetaBackend())
        val res = SettingsBackupCodec.applyImport(parsed.preview, ui, meta)
        assertEquals(3, res.appliedCount)
        assertEquals("strong", ui.getVodVideoEnhanceModeStorageValue())
        assertFalse(ui.isVideoInfoVisible())
        assertEquals("tok-ok", meta.getTmdbReadAccessToken())
        assertNull(meta.getCustomApiBaseUrl())
        assertTrue(ui.getFavoriteChannelIds().isEmpty())
    }

    @Test
    fun `omitted keys preserve existing values and explicit null clears vodMetadata`() {
        val ui = PlayerUiPreferenceStore(FakeUiBackend()).apply {
            setVideoEnhanceModeStorageValue("strong")
            setAutoCheckUpdateEnabled(false)
        }
        val meta = VodMetadataConfigStore(FakeMetaBackend()).apply {
            setTmdbReadAccessToken("old-token")
            setCustomApiBaseUrl("https://old.example.com")
        }

        val partialJson = JSONObject().apply {
            put("schemaVersion", 1)
            put("vodMetadata", JSONObject().apply {
                put("tmdb_read_access_token", JSONObject.NULL)
            })
        }.toString()

        val preview = (SettingsBackupCodec.parseImport(partialJson) as SettingsBackupParseResult.Success).preview
        val res = SettingsBackupCodec.applyImport(preview, ui, meta)
        assertEquals(1, res.appliedCount)
        assertTrue(res.tmdbConfigChanged)
        assertEquals("strong", ui.getVideoEnhanceModeStorageValue())
        assertFalse(ui.isAutoCheckUpdateEnabled())
        assertNull(meta.getTmdbReadAccessToken())
        assertEquals("https://old.example.com", meta.getCustomApiBaseUrl())

        // 再次导入相同值，tmdbConfigChanged 应为 false
        val resAgain = SettingsBackupCodec.applyImport(preview, ui, meta)
        assertFalse(resAgain.tmdbConfigChanged)
    }

    @Test
    fun `invalid json, unsupported schemaVersion, and oversized stream are rejected`() {
        assertEquals(
            SettingsBackupParseResult.Failure(SettingsBackupParseResult.Failure.Reason.INVALID_JSON),
            SettingsBackupCodec.parseImport("{not-json"),
        )
        assertEquals(
            SettingsBackupParseResult.Failure(SettingsBackupParseResult.Failure.Reason.UNSUPPORTED_SCHEMA_VERSION),
            SettingsBackupCodec.parseImport("""{"schemaVersion": 99}"""),
        )
        val oversized = ByteArray(SettingsBackupCodec.MAX_IMPORT_BYTES + 1) { 'a'.code.toByte() }
        assertNull(SettingsBackupCodec.readBoundedUtf8(ByteArrayInputStream(oversized)))
    }

    @Test
    fun `strict type checking rejects implicit org_json coercions`() {
        val json = JSONObject().apply {
            put("schemaVersion", 1)
            put("playerUi", JSONObject().apply {
                put("ad_auto_mute_enabled", "true")
                put("video_info_visible", 1)
                put("cctv_web_controls_visible", JSONObject.NULL)
                put("vod_media_cache_max_bytes", "402653184")
                put("video_enhance_mode", JSONObject.NULL)
                put("vod_video_enhance_mode", 123)
                put("auto_check_update_enabled", "false")
            })
            put("vodMetadata", JSONObject().apply {
                put("tmdb_read_access_token", 12345)
                put("tmdb_custom_api_base_url", true)
                put("tmdb_custom_image_base_url", JSONObject())
            })
        }.toString()

        val parsed = SettingsBackupCodec.parseImport(json) as SettingsBackupParseResult.Success
        assertEquals(0, parsed.preview.applicableCount)
        assertEquals(10, parsed.preview.skippedCount)
    }

    @Test
    fun `douban transport mode round-trips and direct cookie never enters backup or preview`() {
        val ui = PlayerUiPreferenceStore(FakeUiBackend()).apply {
            setVodMediaCacheMaxBytes(PlayerUiPreferenceStore.QUOTA_512_MIB)
        }
        val secret = "dbcl2=SUPER_SECRET_COOKIE_VALUE"
        val src = VodMetadataConfigStore(FakeMetaBackend()).apply {
            setDoubanTransportMode(DoubanTransportMode.DIRECT)
            setDoubanDirectCookie(secret)
        }
        val exported = SettingsBackupCodec.exportJson(ui, src, appVersionName = "1.2.3")
        assertFalse("Cookie 明文绝不得进入导出 JSON", exported.contains(secret))
        assertFalse("Cookie 键不得进入导出 JSON", exported.contains("douban_direct_cookie"))
        assertTrue(exported.contains("douban_transport_mode"))
        assertTrue(exported.contains("\"direct\""))

        val preview = (SettingsBackupCodec.parseImport(exported) as SettingsBackupParseResult.Success).preview
        assertEquals(DoubanTransportMode.DIRECT, preview.doubanTransportMode)
        assertTrue(preview.hasDoubanTransportMode)
        assertFalse(preview.toString().contains(secret))

        val dst = VodMetadataConfigStore(FakeMetaBackend()).apply {
            setDoubanDirectCookie("keep-existing-cookie")
        }
        val result = SettingsBackupCodec.applyImport(preview, ui, dst)
        assertTrue(result.appliedCount > 0)
        assertEquals(DoubanTransportMode.DIRECT, dst.getDoubanTransportMode())
        assertEquals("导入不得覆盖或清空现有 Cookie", "keep-existing-cookie", dst.getDoubanDirectCookie())

        // 恶意注入的 cookie 字段在导入时按黑名单跳过，绝不应用也不进入预览。
        val injectedJson = JSONObject(exported).apply {
            getJSONObject("vodMetadata").put("douban_direct_cookie", "injected-secret")
        }.toString()
        val injectedPreview =
            (SettingsBackupCodec.parseImport(injectedJson) as SettingsBackupParseResult.Success).preview
        assertFalse(injectedPreview.toString().contains("injected-secret"))
        SettingsBackupCodec.applyImport(injectedPreview, ui, dst)
        assertEquals("keep-existing-cookie", dst.getDoubanDirectCookie())
        assertEquals(1, injectedPreview.skippedCount)
    }

    @Test
    fun `legacy backup without mode derives proxy or off from old proxy fields`() {
        fun legacyJson(enabled: Boolean, baseUrl: String?): String = JSONObject().apply {
            put("schemaVersion", 1)
            put("vodMetadata", JSONObject().apply {
                if (baseUrl != null) put("douban_proxy_base_url", baseUrl)
                put("douban_proxy_enabled", enabled)
            })
        }.toString()

        val ui = PlayerUiPreferenceStore(FakeUiBackend())
        val enabledPreview = (
            SettingsBackupCodec.parseImport(
                legacyJson(true, "https://proxy.example.test"),
            ) as SettingsBackupParseResult.Success
            ).preview
        assertFalse(enabledPreview.hasDoubanTransportMode)
        val enabledStore = VodMetadataConfigStore(FakeMetaBackend())
        val enabledResult = SettingsBackupCodec.applyImport(enabledPreview, ui, enabledStore)
        assertTrue(enabledResult.tmdbConfigChanged)
        assertEquals(DoubanTransportMode.PROXY, enabledStore.getDoubanTransportMode())
        assertTrue(enabledStore.getDoubanProxyEnabled())

        val disabledPreview = (
            SettingsBackupCodec.parseImport(
                legacyJson(false, "https://proxy.example.test"),
            ) as SettingsBackupParseResult.Success
            ).preview
        val disabledStore = VodMetadataConfigStore(FakeMetaBackend())
        SettingsBackupCodec.applyImport(disabledPreview, ui, disabledStore)
        assertEquals(DoubanTransportMode.OFF, disabledStore.getDoubanTransportMode())
        assertFalse(disabledStore.getDoubanProxyEnabled())
    }
}
