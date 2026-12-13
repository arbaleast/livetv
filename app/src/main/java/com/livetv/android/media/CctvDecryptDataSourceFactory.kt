package com.livetv.android.media

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import com.livetv.android.domain.logging.LogSink
import com.livetv.android.domain.logging.NoOpLogSink

/**
 * [CctvDecryptDataSource] 的工厂，供 `PlayerManager` 在构建 MediaSource 时装配。
 *
 * 每个 `createDataSource()` 产出独立实例，切片 / 切台之间的解密缓冲互不干扰。
 */
@UnstableApi
class CctvDecryptDataSourceFactory(
    private val delegate: DataSource.Factory,
    private val logSink: LogSink = NoOpLogSink,
) : DataSource.Factory {
    override fun createDataSource(): DataSource =
        CctvDecryptDataSource(delegate.createDataSource(), logSink = logSink)
}
