package com.livetv.android.media

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable
import com.livetv.android.domain.vod.VodHlsPlaylistSanitizer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.nio.charset.StandardCharsets

/**
 * 仅用于点播（VOD）HLS 播放链路的广告切片过滤 `HlsPlaylistParserFactory`。
 *
 * - Fail-Closed：超 2MB 上限或任何清洗异常均直接回退为原始字节流委托默认 `HlsPlaylistParser` 解析。
 * - 原样透传 `uri` 作为 `baseUri`，保证相对路径切片与密钥解析不变。
 */
@UnstableApi
class VodAdStrippingHlsPlaylistParserFactory(
    private val delegate: HlsPlaylistParserFactory = DefaultHlsPlaylistParserFactory(),
    private val maxBytes: Int = VodHlsPlaylistSanitizer.MAX_PLAYLIST_BYTES,
    private val onSanitized: ((VodHlsPlaylistSanitizer.SanitizeResult) -> Unit)? = null,
) : HlsPlaylistParserFactory {

    override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> =
        wrap(delegate.createPlaylistParser())

    override fun createPlaylistParser(
        multivariantPlaylist: HlsMultivariantPlaylist,
        previousMediaPlaylist: androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist?,
    ): ParsingLoadable.Parser<HlsPlaylist> =
        wrap(delegate.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist))

    private fun wrap(
        delegateParser: ParsingLoadable.Parser<HlsPlaylist>,
    ): ParsingLoadable.Parser<HlsPlaylist> =
        ParsingLoadable.Parser { uri: Uri, inputStream: InputStream ->
            parseWithSanitizer(uri, inputStream, delegateParser)
        }

    internal fun parseWithSanitizer(
        uri: Uri,
        inputStream: InputStream,
        delegateParser: ParsingLoadable.Parser<HlsPlaylist>,
    ): HlsPlaylist {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var totalRead = 0
        var exceededLimit = false

        while (true) {
            val read = inputStream.read(chunk)
            if (read == -1) break
            buffer.write(chunk, 0, read)
            totalRead += read
            if (totalRead > maxBytes) {
                exceededLimit = true
                break
            }
        }

        if (exceededLimit) {
            val passthroughStream = SequenceInputStream(
                ByteArrayInputStream(buffer.toByteArray()),
                inputStream,
            )
            return delegateParser.parse(uri, passthroughStream)
        }

        val rawBytes = buffer.toByteArray()
        val sanitizedBytes = runCatching {
            val rawText = String(rawBytes, StandardCharsets.UTF_8)
            val result = VodHlsPlaylistSanitizer.sanitize(rawText)
            if (result.modified) {
                onSanitized?.invoke(result)
                result.playlistText.toByteArray(StandardCharsets.UTF_8)
            } else {
                rawBytes
            }
        }.getOrElse {
            rawBytes
        }

        return delegateParser.parse(uri, ByteArrayInputStream(sanitizedBytes))
    }
}
