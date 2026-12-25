package com.livetv.android.media

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.hls.HlsDataSourceFactory

/**
 * HLS 专用数据源工厂：白名单路由，只有媒体分片进缓存。
 *
 * - [C.DATA_TYPE_MEDIA]（含 `.ts` / `.m4s` 与 `EXT-X-MAP` 初始化段）：
 *   `VodUrlValidatingDataSource -> CacheDataSource -> ScopedHeaderDataSourceFactory`；
 * - 其余所有类型（清单、AES-128 Key / DRM、未知类型）：直接返回上游工厂，
 *   确保清单与密钥零污染、不入磁盘缓存。
 */
@UnstableApi
class VodHlsDataSourceFactory(
    private val cachedDataSourceFactory: DataSource.Factory,
    private val upstreamDataSourceFactory: DataSource.Factory,
    private val requireHttps: Boolean = true,
    private val urlSafetyCheck: ((String) -> Boolean)? = null,
) : HlsDataSourceFactory {

    private val validatingFactory = VodUrlValidatingDataSourceFactory(
        delegate = cachedDataSourceFactory,
        requireHttps = requireHttps,
        urlSafetyCheck = urlSafetyCheck,
    )

    override fun createDataSource(dataType: Int): DataSource =
        if (dataType == C.DATA_TYPE_MEDIA) {
            validatingFactory.createDataSource()
        } else {
            upstreamDataSourceFactory.createDataSource()
        }
}
