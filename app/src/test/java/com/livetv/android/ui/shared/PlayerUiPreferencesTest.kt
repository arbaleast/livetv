package com.livetv.android.ui.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import com.livetv.android.ui.shared.playerloading.LoadingCharacterStyle

/**
 * [PlayerUiPreferenceStore] 与 [PlayerUiPreferences] CCTV 网页控件状态持久化的纯 JVM 单元测试。
 */
class PlayerUiPreferencesTest {

    private class InMemoryStore : PlayerUiPreferenceBackend {
        private val strings = mutableMapOf<String, String>()
        private val stringSets = mutableMapOf<String, Set<String>>()
        private val booleans = mutableMapOf<String, Boolean>()

        override fun getString(key: String, defaultValue: String?): String? = strings[key] ?: defaultValue
        override fun putString(key: String, value: String) {
            strings[key] = value
        }

        override fun getStringSet(key: String, defaultValue: Set<String>): Set<String> =
            stringSets[key] ?: defaultValue

        override fun putStringSet(key: String, value: Set<String>) {
            stringSets[key] = value.toSet()
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            booleans[key] ?: defaultValue

        override fun putBoolean(key: String, value: Boolean) {
            booleans[key] = value
        }
    }

    @Test
    fun `cctv web controls preference defaults to false and persists round-trip`() {
        val backend = InMemoryStore()
        val store = PlayerUiPreferenceStore(backend)

        assertFalse("默认应为纯净模式（false）", store.isCctvWebControlsVisible())

        store.setCctvWebControlsVisible(true)
        assertTrue(store.isCctvWebControlsVisible())

        // 模拟杀进程重建新实例，底层持久化仍保留为 true
        val reopened = PlayerUiPreferenceStore(backend)
        assertTrue(reopened.isCctvWebControlsVisible())

        reopened.setCctvWebControlsVisible(false)
        assertFalse(PlayerUiPreferenceStore(backend).isCctvWebControlsVisible())
    }

    @Test
    fun `auto check update preference defaults to true and persists round-trip`() {
        val backend = InMemoryStore()
        val store = PlayerUiPreferenceStore(backend)

        assertTrue("自动检查更新默认应开启", store.isAutoCheckUpdateEnabled())

        store.setAutoCheckUpdateEnabled(false)
        assertFalse(store.isAutoCheckUpdateEnabled())

        val reopened = PlayerUiPreferenceStore(backend)
        assertFalse("关闭后重建仍保留关闭", reopened.isAutoCheckUpdateEnabled())

        reopened.setAutoCheckUpdateEnabled(true)
        assertTrue(PlayerUiPreferenceStore(backend).isAutoCheckUpdateEnabled())
        assertEquals(PlayerUiPreferenceStore.KEY_AUTO_CHECK_UPDATE_ENABLED, "auto_check_update_enabled")
    }

    @Test
    fun `favorite and last played helpers remain consistent on the shared preference store`() {
        val store = PlayerUiPreferenceStore(InMemoryStore())
        assertEquals(null, store.getLastPlayedChannelId())
        store.setLastPlayedChannelId("cctv:cctv13")
        assertEquals("cctv:cctv13", store.getLastPlayedChannelId())

        assertTrue(store.toggleFavoriteChannel("cctv:cctv13"))
        assertTrue("cctv:cctv13" in store.getFavoriteChannelIds())
        assertFalse(store.toggleFavoriteChannel("cctv:cctv13"))
        assertTrue(store.getFavoriteChannelIds().isEmpty())
    }

    @Test
    fun `PlayerUiPreferences exposes context APIs with false default`() {
        val src = File("src/main/java/com/livetv/android/ui/shared/PlayerUiPreferences.kt")
            .readText(Charsets.UTF_8)
        assertTrue(src.contains("fun isCctvWebControlsVisible("))
        assertTrue(src.contains("fun setCctvWebControlsVisible("))
        assertTrue(src.contains("cctv_web_controls_visible"))
    }

    @Test
    fun `video enhance mode preference defaults to OFF and persists round-trip`() {
        val backend = InMemoryStore()
        val store = PlayerUiPreferenceStore(backend)
        assertEquals("off", store.getVideoEnhanceModeStorageValue())

        store.setVideoEnhanceModeStorageValue("standard")
        assertEquals("standard", PlayerUiPreferenceStore(backend).getVideoEnhanceModeStorageValue())

        store.setVideoEnhanceModeStorageValue("strong")
        assertEquals("strong", PlayerUiPreferenceStore(backend).getVideoEnhanceModeStorageValue())
    }

    @Test
    fun `vod and live video enhance modes are isolated and both default OFF`() {
        val backend = InMemoryStore()
        val store = PlayerUiPreferenceStore(backend)
        assertEquals("off", store.getVideoEnhanceModeStorageValue())
        assertEquals("off", store.getVodVideoEnhanceModeStorageValue())

        store.setVideoEnhanceModeStorageValue("standard")
        assertEquals("standard", store.getVideoEnhanceModeStorageValue())
        assertEquals("off", store.getVodVideoEnhanceModeStorageValue())

        store.setVodVideoEnhanceModeStorageValue("strong")
        assertEquals("strong", store.getVodVideoEnhanceModeStorageValue())
        assertEquals("standard", store.getVideoEnhanceModeStorageValue())

        val reopened = PlayerUiPreferenceStore(backend)
        assertEquals("standard", reopened.getVideoEnhanceModeStorageValue())
        assertEquals("strong", reopened.getVodVideoEnhanceModeStorageValue())
    }

    @Test
    fun `video info overlay preference defaults to true and persists round-trip`() {
        val backend = InMemoryStore()
        val store = PlayerUiPreferenceStore(backend)
        assertTrue(store.isVideoInfoVisible())

        store.setVideoInfoVisible(false)
        assertFalse(PlayerUiPreferenceStore(backend).isVideoInfoVisible())

        store.setVideoInfoVisible(true)
        assertTrue(PlayerUiPreferenceStore(backend).isVideoInfoVisible())
    }

    @Test
    fun `ad auto mute preference defaults to false and persists round-trip`() {
        val backend = InMemoryStore()
        val store = PlayerUiPreferenceStore(backend)
        assertFalse(store.isAdAutoMuteEnabled())

        store.setAdAutoMuteEnabled(true)
        assertTrue(PlayerUiPreferenceStore(backend).isAdAutoMuteEnabled())

        store.setAdAutoMuteEnabled(false)
        assertFalse(PlayerUiPreferenceStore(backend).isAdAutoMuteEnabled())
    }

    @Test
    fun `loading character style defaults to maid and persists round-trip`() {
        val backend = InMemoryStore()
        val store = PlayerUiPreferenceStore(backend)
        assertEquals("maid", store.getLoadingCharacterStyleStorageValue())
        assertEquals(LoadingCharacterStyle.MAID, LoadingCharacterStyle.fromStorageValue(store.getLoadingCharacterStyleStorageValue()))

        store.setLoadingCharacterStyleStorageValue(LoadingCharacterStyle.HOODIE.storageValue)
        assertEquals("hoodie", PlayerUiPreferenceStore(backend).getLoadingCharacterStyleStorageValue())
        assertEquals(LoadingCharacterStyle.HOODIE, LoadingCharacterStyle.fromStorageValue(PlayerUiPreferenceStore(backend).getLoadingCharacterStyleStorageValue()))

        store.setLoadingCharacterStyleStorageValue("unknown")
        assertEquals(LoadingCharacterStyle.MAID, LoadingCharacterStyle.fromStorageValue(PlayerUiPreferenceStore(backend).getLoadingCharacterStyleStorageValue()))
    }

    @Test
    fun `default home page defaults to live persists and falls back on invalid value`() {
        val backend = InMemoryStore()
        val store = PlayerUiPreferenceStore(backend)
        assertEquals("default_home_page", PlayerUiPreferenceStore.KEY_DEFAULT_HOME_PAGE)
        assertEquals(DefaultHomePage.LIVE, store.getDefaultHomePage())

        store.setDefaultHomePage(DefaultHomePage.VOD)
        assertEquals("vod", backend.getString(PlayerUiPreferenceStore.KEY_DEFAULT_HOME_PAGE, null))
        assertEquals(DefaultHomePage.VOD, PlayerUiPreferenceStore(backend).getDefaultHomePage())

        store.setDefaultHomePage(DefaultHomePage.LIVE)
        assertEquals(DefaultHomePage.LIVE, PlayerUiPreferenceStore(backend).getDefaultHomePage())

        backend.putString(PlayerUiPreferenceStore.KEY_DEFAULT_HOME_PAGE, "invalid")
        assertEquals(DefaultHomePage.LIVE, PlayerUiPreferenceStore(backend).getDefaultHomePage())
    }
}
