package com.livetv.android.media

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations

/**
 * 缓存元数据白名单净化包装。
 *
 * Media3 的 `CacheDataSource` 默认会把重定向 URI（`exo_redir`）与 `custom_*` 元数据写入
 * `CachedContentIndex` 数据库。点播媒体缓存禁止任何原始签名 URL / 重定向落点落盘，
 * 因此写侧只保留 `exo_len`（分片长度，供 Range 命中判定），并显式下发 `remove(exo_redir)`，
 * 读侧也只放行 `exo_len`，把历史库里残留的重定向字段彻底屏蔽。
 */
@UnstableApi
class MetadataSanitizingCache(
    private val delegate: Cache,
) : Cache by delegate {

    override fun applyContentMetadataMutations(
        key: String,
        mutations: ContentMetadataMutations,
    ) {
        val sanitized = ContentMetadataMutations()
        val length = mutations.editedValues[ContentMetadata.KEY_CONTENT_LENGTH]
        if (length is Long) {
            ContentMetadataMutations.setContentLength(sanitized, length)
        }
        // 无条件下发删除指令，清掉历史索引里可能已有的 exo_redir。
        sanitized.remove(ContentMetadata.KEY_REDIRECTED_URI)
        delegate.applyContentMetadataMutations(key, sanitized)
    }

    override fun getContentMetadata(key: String): ContentMetadata =
        WhitelistedContentMetadata(delegate.getContentMetadata(key))

    private class WhitelistedContentMetadata(
        private val delegate: ContentMetadata,
    ) : ContentMetadata {

        override fun get(key: String, defaultValue: ByteArray?): ByteArray? =
            if (key == ContentMetadata.KEY_CONTENT_LENGTH) {
                delegate.get(key, defaultValue)
            } else {
                defaultValue
            }

        override fun get(key: String, defaultValue: String?): String? =
            if (key == ContentMetadata.KEY_CONTENT_LENGTH) {
                delegate.get(key, defaultValue)
            } else {
                defaultValue
            }

        override fun get(key: String, defaultValue: Long): Long =
            if (key == ContentMetadata.KEY_CONTENT_LENGTH) {
                delegate.get(key, defaultValue)
            } else {
                defaultValue
            }

        override fun contains(key: String): Boolean =
            key == ContentMetadata.KEY_CONTENT_LENGTH && delegate.contains(key)
    }
}
