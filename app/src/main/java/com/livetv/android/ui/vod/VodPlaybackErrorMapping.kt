package com.livetv.android.ui.vod

import com.livetv.android.domain.stream.StreamResolveError
import com.livetv.android.player.PlaybackError

/**
 * 把播放阶段错误映射为来源解析错误码，供失败切换与诊断共用。
 *
 * 鉴权失效与上游 5xx 不归入“来源不支持”，避免被当成换源就能恢复的问题。
 */
fun toStreamResolveError(error: PlaybackError): StreamResolveError = when (error) {
    PlaybackError.Network -> StreamResolveError.NETWORK_ERROR
    is PlaybackError.HttpStatus -> when (error.code) {
        401 -> StreamResolveError.AUTH_UNAVAILABLE
        403 -> StreamResolveError.HTTP_FORBIDDEN
        404 -> StreamResolveError.HTTP_NOT_FOUND
        429 -> StreamResolveError.HTTP_RATE_LIMITED
        in 500..599 -> StreamResolveError.NETWORK_ERROR
        else -> StreamResolveError.UNSUPPORTED_SOURCE
    }
    PlaybackError.SourceParsing -> StreamResolveError.PARSE_ERROR
    PlaybackError.Timeout -> StreamResolveError.NETWORK_ERROR
    is PlaybackError.Unknown -> StreamResolveError.PARSE_ERROR
}
