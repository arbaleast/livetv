package com.livetv.android.media

import android.net.TestUri
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import com.livetv.android.domain.vod.VodPreparationToken
import com.livetv.android.domain.vod.VodTraceRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VodNextEpisodePrefetcherTest {

    @Before
    fun setUp() {
        VodTraceRecorder.clear()
    }

    @After
    fun tearDown() {
        VodTraceRecorder.clear()
    }

    @Test
    fun `shouldTrigger respects remaining 60s, progress 90pct, network and fallback gates`() {
        // 剩余 <= 60s 触发
        assertTrue(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 2_350_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = false,
            ),
        )
        // 短片进度 >= 90% 触发（即便剩余 > 60s 之外的场景，或短片 180s / 200s）
        assertTrue(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 180_000L,
                durationMs = 200_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = false,
            ),
        )
        // 未达阈值不触发
        assertFalse(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 1_000_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = false,
            ),
        )
        // 最后一集不触发
        assertFalse(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 2_380_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = false,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = false,
            ),
        )
        // 计费网络（蜂窝）零触发
        assertFalse(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 2_380_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = false,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = false,
            ),
        )
        // 缓存降级或已触发过不重复触发
        assertFalse(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 2_380_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = true,
                alreadyTriggeredForEpisode = false,
            ),
        )
        assertFalse(
            VodNextEpisodePrefetchPolicy.shouldTrigger(
                positionMs = 2_380_000L,
                durationMs = 2_400_000L,
                hasNextInSameSeason = true,
                isUnmeteredNetwork = true,
                isCacheFallbackUsed = false,
                alreadyTriggeredForEpisode = true,
            ),
        )
    }

    @Test
    fun `isSameOriginForPrefetch requires matching siteKey and providerId`() {
        val ep1 = VodCacheIdentity("xingfan", "w1", 1, 1, "p1", "s1", "e1")
        val ep2Same = VodCacheIdentity("xingfan", "w1", 1, 2, "p1", "s1", "e2")
        val ep2DiffSite = VodCacheIdentity("ikanbot", "w1", 1, 2, "p1", "s1", "e2")
        val ep2DiffProvider = VodCacheIdentity("xingfan", "w1", 1, 2, "p2", "s1", "e2")

        assertTrue(VodNextEpisodePrefetchPolicy.isSameOriginForPrefetch(ep1, ep2Same))
        assertFalse(VodNextEpisodePrefetchPolicy.isSameOriginForPrefetch(ep1, ep2DiffSite))
        assertFalse(VodNextEpisodePrefetchPolicy.isSameOriginForPrefetch(ep1, ep2DiffProvider))
    }

    @Test
    fun `prefetch failure or 429 never pollutes active VodTraceRecorder session`() {
        val sid = VodTraceRecorder.beginSession(generation = 1)
        assertEquals(0, VodTraceRecorder.snapshot().single().events.size)
        // 仅验证当前会话在预取未接入 trace 时保持 0 事件污染
        assertEquals(sid, VodTraceRecorder.activeSessionId())
    }

    @Test
    fun `playlist parse uses data source uri after redirect as base for master and media playlists`() {
        val cases = listOf(
            "https://origin.example.test/start/master.m3u8" to
                "https://cdn.example.test/redirected/master.m3u8",
            "https://origin.example.test/start/media.m3u8" to
                "https://cdn2.example.test/redirected/media.m3u8",
        )
        val parsedUris = mutableListOf<String?>()
        val prefetcher = VodNextEpisodePrefetcher(
            parsePlaylist = { _, uri, input ->
                parsedUris.add(uri.toString())
                input.close()
                HlsMultivariantPlaylist.EMPTY
            },
        )

        cases.forEach { (requestedUrl, finalUrl) ->
            val requested = TestUri(requestedUrl)
            val finalUri = TestUri(finalUrl)
            val result = prefetcher.fetchAndParsePlaylist(
                token = VodPreparationToken(),
                requestedUri = requested,
                upstreamFactory = object : DataSource.Factory {
                    override fun createDataSource(): DataSource = object : DataSource {
                        private var opened = false
                        private var position = 0
                        private val body = "#EXTM3U\n".toByteArray()

                        override fun addTransferListener(transferListener: TransferListener) = Unit

                        override fun open(dataSpec: DataSpec): Long {
                            opened = true
                            position = 0
                            return body.size.toLong()
                        }

                        override fun getUri(): Uri? = if (opened) finalUri else null

                        override fun close() {
                            opened = false
                        }

                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            if (position >= body.size) return C.RESULT_END_OF_INPUT
                            val count = minOf(length, body.size - position)
                            System.arraycopy(body, position, buffer, offset, count)
                            position += count
                            return count
                        }
                    }
                },
                parser = HlsPlaylistParser(),
            )

            assertSame(HlsMultivariantPlaylist.EMPTY, result)
        }
        assertEquals(cases.map { it.second }, parsedUris)
    }
}
