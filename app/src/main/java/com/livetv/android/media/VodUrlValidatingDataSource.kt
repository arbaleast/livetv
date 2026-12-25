package com.livetv.android.media

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.livetv.android.domain.logging.LogSanitizer
import java.io.IOException

/**
 * 点播媒体分片 URL 安全闸门，套在 `CacheDataSource` 外层。
 *
 * 必须在查缓存之前校验：即使资源已命中磁盘，也不允许被安全策略拒绝或明文的地址
 * 通过缓存命中绕过校验。校验逻辑与 [ScopedHeaderDataSourceFactory] 完全同源，
 * 失败时抛出同文案的 [IOException]，由上游错误映射归类为 Fatal。
 */
@UnstableApi
class VodUrlValidatingDataSource(
    private val delegate: DataSource,
    private val requireHttps: Boolean = true,
    private val urlSafetyCheck: ((String) -> Boolean)? = null,
) : DataSource by delegate {

    override fun open(dataSpec: DataSpec): Long {
        VodUrlGuard.requireAllowed(dataSpec.uri.toString(), requireHttps, urlSafetyCheck)
        return delegate.open(dataSpec)
    }
}

@UnstableApi
class VodUrlValidatingDataSourceFactory(
    private val delegate: DataSource.Factory,
    private val requireHttps: Boolean = true,
    private val urlSafetyCheck: ((String) -> Boolean)? = null,
) : DataSource.Factory {

    override fun createDataSource(): DataSource =
        VodUrlValidatingDataSource(delegate.createDataSource(), requireHttps, urlSafetyCheck)
}

/** 与 [ScopedHeaderDataSourceFactory] 逐跳校验同源的纯字符串判定，供单测直接覆盖。 */
internal object VodUrlGuard {
    fun requireAllowed(
        url: String,
        requireHttps: Boolean,
        urlSafetyCheck: ((String) -> Boolean)?,
    ) {
        if (requireHttps && !url.startsWith("https://", ignoreCase = true)) {
            throw IOException("VOD media URL must be HTTPS: ${LogSanitizer.sanitizeUrl(url)}")
        }
        if (urlSafetyCheck?.invoke(url) == false) {
            throw IOException("VOD media URL rejected by safety policy: ${LogSanitizer.sanitizeUrl(url)}")
        }
    }
}
