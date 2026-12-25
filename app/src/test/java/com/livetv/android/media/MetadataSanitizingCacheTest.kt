package com.livetv.android.media

import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MetadataSanitizingCacheTest {

    private val identity = VodCacheIdentity(
        siteKey = "site-a",
        workId = "work-1",
        seasonNumber = 1,
        episodeNumber = 2,
        providerId = "prov",
        sourceId = "src",
        episodeId = "ep-2",
    )

    @Test
    fun `apply mutations keeps only length and explicitly removes redirected uri`() {
        val delegate = TestCache()
        val cache = MetadataSanitizingCache(delegate)
        val key = VodCacheKeyFactory("prog", identity).buildCacheKey(
            dataSpec("https://cdn.example.test/video.mp4", 0L, 128L),
        )

        val mutations = ContentMetadataMutations()
        ContentMetadataMutations.setContentLength(mutations, 4096L)
        ContentMetadataMutations.setRedirectedUri(mutations, android.net.TestUri("https://evil.example.test/x"))
        mutations.set("custom_x", "leak")
        mutations.set("exo_redir", "https://evil.example.test/y")

        cache.applyContentMetadataMutations(key, mutations)

        assertEquals(1, delegate.mutationsLog.size)
        val applied = delegate.mutationsLog.single().second
        assertEquals(mapOf("exo_len" to 4096L), applied.editedValues)
        assertTrue("必须显式下发 remove(exo_redir)", applied.removedValues.contains(ContentMetadata.KEY_REDIRECTED_URI))
        assertFalse("不得下发自定义键", applied.editedValues.containsKey("custom_x"))
    }

    @Test
    fun `non long content length mutation is dropped`() {
        val delegate = TestCache()
        val cache = MetadataSanitizingCache(delegate)
        val mutations = ContentMetadataMutations().apply { set(ContentMetadata.KEY_CONTENT_LENGTH, "not-a-long") }

        cache.applyContentMetadataMutations("key-1", mutations)

        val applied = delegate.mutationsLog.single().second
        assertTrue(applied.editedValues.isEmpty())
        assertTrue(applied.removedValues.contains(ContentMetadata.KEY_REDIRECTED_URI))
    }

    @Test
    fun `read side whitelists content length and hides historical redirected uri`() {
        val key = "key-with-legacy-redirect"
        val delegate = TestCache(initialMetadata = mapOf(key to legacyMetadata()))
        val cache = MetadataSanitizingCache(delegate)
        val metadata = cache.getContentMetadata(key)

        assertEquals(8192L, metadata.get(ContentMetadata.KEY_CONTENT_LENGTH, -1L))
        assertTrue(metadata.contains(ContentMetadata.KEY_CONTENT_LENGTH))
        assertNull(metadata.get(ContentMetadata.KEY_REDIRECTED_URI, null as String?))
        assertNull(metadata.get(ContentMetadata.KEY_REDIRECTED_URI, null as ByteArray?))
        assertFalse(metadata.contains(ContentMetadata.KEY_REDIRECTED_URI))
        assertFalse(metadata.contains("custom_x"))
    }

    private fun legacyMetadata(): ContentMetadata = object : ContentMetadata {
        override fun get(name: String, defaultValue: ByteArray?): ByteArray? = defaultValue
        override fun get(name: String, defaultValue: String?): String? =
            if (name == ContentMetadata.KEY_REDIRECTED_URI) "https://legacy.example.test/redir" else defaultValue
        override fun get(name: String, defaultValue: Long): Long =
            if (name == ContentMetadata.KEY_CONTENT_LENGTH) 8192L else defaultValue
        override fun contains(name: String): Boolean =
            name == ContentMetadata.KEY_CONTENT_LENGTH ||
                name == ContentMetadata.KEY_REDIRECTED_URI ||
                name == "custom_x"
    }
}
