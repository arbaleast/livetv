package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VodHlsPlaylistSanitizerTest {

    private fun buildXingfanEp15LikePlaylist(includeComment: Boolean, lineEnding: String = "\n"): String {
        val sb = StringBuilder()
        fun line(s: String) {
            sb.append(s).append(lineEnding)
        }
        line("#EXTM3U")
        line("#EXT-X-VERSION:3")
        line("#EXT-X-TARGETDURATION:6")
        line("#EXT-X-MEDIA-SEQUENCE:0")
        // 主内容段 1：001..074（含 0.36s~0.76s 短切片）
        for (i in 1..72) {
            line("#EXTINF:4.000,")
            line("/hls/ep15/seg_%03d.ts".format(i))
        }
        line("#EXTINF:0.360,")
        line("/hls/ep15/seg_073.ts")
        line("#EXTINF:0.760,")
        line("/hls/ep15/seg_074.ts")

        // 广告岛 1：7 片 25.76s（7 * 3.68 = 25.76）
        if (includeComment) line("# ppvod-ad-injected v1")
        line("#EXT-X-DISCONTINUITY")
        for (j in 1..7) {
            line("#EXTINF:3.680,")
            line("/ad/promo_a/clip_%02d.ts".format(j))
        }
        line("#EXT-X-DISCONTINUITY")

        // 主内容段 2：075..494
        for (i in 75..494) {
            line("#EXTINF:4.000,")
            line("/hls/ep15/seg_%03d.ts".format(i))
        }

        // 广告岛 2：7 片 25.76s（重复同一广告岛 URI）
        if (includeComment) line("# ppvod-ad-injected v1")
        line("#EXT-X-DISCONTINUITY")
        for (j in 1..7) {
            line("#EXTINF:3.680,")
            line("/ad/promo_a/clip_%02d.ts".format(j))
        }
        line("#EXT-X-DISCONTINUITY")

        // 主内容段 3：495..690
        for (i in 495..690) {
            line("#EXTINF:4.000,")
            line("/hls/ep15/seg_%03d.ts".format(i))
        }
        line("#EXT-X-ENDLIST")
        return sb.toString()
    }

    @Test
    fun `strips xingfan ep15 style explicit ad islands without touching short main segments`() {
        val raw = buildXingfanEp15LikePlaylist(includeComment = true)
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertTrue(result.modified)
        assertEquals(2, result.strippedIslandCount)
        assertEquals(14, result.strippedSegmentCount)
        assertEquals(51.52, result.strippedDurationSec, 0.01)

        val cleaned = result.playlistText
        assertFalse(cleaned.contains("ppvod-ad-injected"))
        assertFalse(cleaned.contains("/ad/promo_a/"))
        assertFalse(cleaned.contains("#EXT-X-DISCONTINUITY"))
        assertTrue(cleaned.contains("#EXT-X-MEDIA-SEQUENCE:0"))
        // 确认主内容短切片与衔接切片零缺失
        assertTrue(cleaned.contains("/hls/ep15/seg_073.ts"))
        assertTrue(cleaned.contains("/hls/ep15/seg_074.ts"))
        assertTrue(cleaned.contains("/hls/ep15/seg_075.ts"))
        assertTrue(cleaned.contains("/hls/ep15/seg_494.ts"))
        assertTrue(cleaned.contains("/hls/ep15/seg_495.ts"))

        val logSummary = VodHlsPlaylistSanitizer.formatSanitizedLogSummary(result)
        assertEquals("vod_hls_ad_stripped islands=2 segments=14 durationSec=51.52", logSummary)
    }

    @Test
    fun `strategy B strips structural ad islands without explicit comment`() {
        val raw = buildXingfanEp15LikePlaylist(includeComment = false)
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertTrue(result.modified)
        assertEquals(2, result.strippedIslandCount)
        assertEquals(14, result.strippedSegmentCount)
        assertEquals(51.52, result.strippedDurationSec, 0.01)
        assertFalse(result.playlistText.contains("/ad/promo_a/"))
        assertFalse(result.playlistText.contains("#EXT-X-DISCONTINUITY"))
    }

    @Test
    fun `master playlist passes through untouched`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720
            720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4800000,RESOLUTION=1920x1080
            1080p/index.m3u8
        """.trimIndent()
        val result = VodHlsPlaylistSanitizer.sanitize(master)
        assertFalse(result.modified)
        assertEquals(master, result.playlistText)
    }

    @Test
    fun `live playlist without ENDLIST passes through untouched`() {
        val live = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:120
            #EXTINF:5.0,
            /live/seg_001.ts
            # ppvod-ad-injected v1
            #EXT-X-DISCONTINUITY
            #EXTINF:5.0,
            /ad/clip_01.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:5.0,
            /live/seg_002.ts
        """.trimIndent()
        val result = VodHlsPlaylistSanitizer.sanitize(live)
        assertFalse(result.modified)
        assertEquals(live, result.playlistText)
    }

    @Test
    fun `encrypted playlist with KEY inside candidate or key change fails closed`() {
        val keyInCandidate = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:0
            #EXT-X-KEY:METHOD=AES-128,URI="key1.key"
            #EXTINF:60.0,
            /main/seg_001.ts
            # ppvod-ad-injected v1
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:10.0,
            /ad/clip_01.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=AES-128,URI="key1.key"
            #EXTINF:60.0,
            /main/seg_002.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val res1 = VodHlsPlaylistSanitizer.sanitize(keyInCandidate)
        assertFalse("广告段内含 KEY 必须 fail-closed 放弃清洗", res1.modified)
        assertEquals(keyInCandidate, res1.playlistText)

        val sameKeyAcrossAd = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:0
            #EXT-X-KEY:METHOD=AES-128,URI="key1.key"
            #EXTINF:60.0,
            /main/seg_001.ts
            # ppvod-ad-injected v1
            #EXT-X-DISCONTINUITY
            #EXTINF:10.0,
            /ad/clip_01.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:60.0,
            /main/seg_002.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val res2 = VodHlsPlaylistSanitizer.sanitize(sameKeyAcrossAd)
        assertTrue("前后生效 KEY 完全一致且广告段无 KEY 时允许清洗", res2.modified)
        assertEquals(1, res2.strippedIslandCount)
    }

    @Test
    fun `normal discontinuity with same path prefix is not stripped`() {
        val normal = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:0
            #EXTINF:60.0,
            /main/seg_001.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:10.0,
            /main/seg_002.ts
            #EXT-X-DISCONTINUITY
            #EXTINF:60.0,
            /main/seg_003.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val result = VodHlsPlaylistSanitizer.sanitize(normal)
        assertFalse(result.modified)
        assertEquals(normal, result.playlistText)
    }

    @Test
    fun `preserves CRLF line endings`() {
        val rawCrlf = buildXingfanEp15LikePlaylist(includeComment = true, lineEnding = "\r\n")
        val result = VodHlsPlaylistSanitizer.sanitize(rawCrlf)
        assertTrue(result.modified)
        assertTrue(result.playlistText.contains("\r\n"))
        assertFalse(result.playlistText.replace("\r\n", "").contains("\n"))
    }

    private fun fakeHex32(seed: Int): String =
        "%08x%08x%08x%08x.ts".format(seed * 2654435761L.toInt(), seed * 1013904223, seed xor 0x5a5a5a5a, seed + 17)

    private fun buildYzzyvipHashPlaylist(
        includeMid1: Boolean = true,
        includeMid2: Boolean = true,
        includePostRoll: Boolean = true,
        postRollDurations: List<Double> = listOf(6.633333, 3.333333, 4.800000, 1.700000),
        mainDurationsCycle: List<Double> = listOf(4.000000, 3.720000, 4.560000, 3.840000, 4.080000, 3.480000, 6.240000, 2.560000),
        keyInAd: Boolean = false,
    ): String {
        val sb = StringBuilder()
        fun line(s: String) {
            sb.append(s).append('\n')
        }
        var seq = 1
        fun emitSeg(dur: Double) {
            line("#EXTINF:%.6f,".format(java.util.Locale.US, dur))
            line(fakeHex32(seq++))
        }
        line("#EXTM3U")
        line("#EXT-X-VERSION:3")
        line("#EXT-X-PLAYLIST-TYPE:VOD")
        line("#EXT-X-MEDIA-SEQUENCE:0")
        line("#EXT-X-TARGETDURATION:8")
        line("#EXT-X-DISCONTINUITY")
        // 主内容 1：120 片 (~480s)
        for (i in 0 until 120) emitSeg(mainDurationsCycle[i % mainDurationsCycle.size])

        if (includeMid1) {
            line("#EXT-X-DISCONTINUITY")
            if (keyInAd) line("#EXT-X-KEY:METHOD=AES-128,URI=\"ad.key\"")
            for (d in listOf(6.633333, 3.333333, 4.800000, 1.700000)) emitSeg(d)
            line("#EXT-X-DISCONTINUITY")
        }

        // 主内容 2：240 片 (~960s)
        for (i in 0 until 240) emitSeg(mainDurationsCycle[i % mainDurationsCycle.size])

        if (includeMid2) {
            line("#EXT-X-DISCONTINUITY")
            for (d in listOf(5.933333, 3.333333, 2.800000, 5.300000, 0.300000)) emitSeg(d)
            line("#EXT-X-DISCONTINUITY")
        }

        // 主内容 3：180 片 (~720s)
        for (i in 0 until 180) emitSeg(mainDurationsCycle[i % mainDurationsCycle.size])

        if (includePostRoll) {
            line("#EXT-X-DISCONTINUITY")
            for (d in postRollDurations) emitSeg(d)
        }
        line("#EXT-X-ENDLIST")
        return sb.toString()
    }

    @Test
    fun `strategy C strips yzzyvip hash-filename mid-roll and post-roll ads accurately`() {
        val raw = buildYzzyvipHashPlaylist(includeMid1 = true, includeMid2 = true, includePostRoll = true)
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertTrue(result.modified)
        assertEquals(3, result.strippedIslandCount)
        assertEquals(13, result.strippedSegmentCount)
        assertEquals(50.60, result.strippedDurationSec, 0.02)

        val cleaned = result.playlistText
        assertTrue(cleaned.trimEnd().endsWith("#EXT-X-ENDLIST"))
        // 仅保留最开头那 1 个前置 DISCONTINUITY，中插与片尾的 5 个 DISCONTINUITY 全部清理干净
        assertEquals(1, cleaned.lines().count { it.trim() == "#EXT-X-DISCONTINUITY" })
        assertEquals("vod_hls_ad_stripped islands=3 segments=13 durationSec=50.60", VodHlsPlaylistSanitizer.formatSanitizedLogSummary(result))
    }

    @Test
    fun `strategy C2 strips unique mid-roll ad via frame-rate grid mutation alone`() {
        val raw = buildYzzyvipHashPlaylist(includeMid1 = false, includeMid2 = true, includePostRoll = false)
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertTrue(result.modified)
        assertEquals(1, result.strippedIslandCount)
        assertEquals(5, result.strippedSegmentCount)
        assertEquals(17.67, result.strippedDurationSec, 0.02)
    }

    @Test
    fun `strategy C does not strip same-fps post-roll trailer or integer-second playlists or KEY islands`() {
        // 1) 同为 25fps 的 20s 片尾/预告且无重复指纹 -> 不得误删
        val sameFpsPostRoll = buildYzzyvipHashPlaylist(
            includeMid1 = false,
            includeMid2 = false,
            includePostRoll = true,
            postRollDurations = listOf(4.000000, 4.040000, 3.960000, 4.000000, 4.000000),
        )
        assertFalse(VodHlsPlaylistSanitizer.sanitize(sameFpsPostRoll).modified)

        // 2) 主内容与候选短岛均为整数秒且无重复指纹 -> 不得误删
        val integerSecondPlaylist = buildYzzyvipHashPlaylist(
            includeMid1 = false,
            includeMid2 = false,
            includePostRoll = true,
            mainDurationsCycle = listOf(4.0, 6.0, 4.0, 6.0),
            postRollDurations = listOf(4.0, 6.0, 5.0),
        )
        assertFalse(VodHlsPlaylistSanitizer.sanitize(integerSecondPlaylist).modified)

        // 3) 广告岛内含 #EXT-X-KEY -> fail-closed 放弃该岛
        val keyInMid1 = buildYzzyvipHashPlaylist(
            includeMid1 = true,
            includeMid2 = false,
            includePostRoll = false,
            keyInAd = true,
        )
        assertFalse(VodHlsPlaylistSanitizer.sanitize(keyInMid1).modified)
    }

    @Test
    fun `player manager isolates live path and wires vod hls ad stripping on cached and fallback paths`() {
        val pm = File("src/main/java/com/livetv/android/player/PlayerManager.kt").readText()
        assertTrue(
            "VOD 缓存 HLS 必须挂接 VodAdStrippingHlsPlaylistParserFactory",
            pm.contains(".setPlaylistParserFactory(createVodAdStrippingPlaylistParserFactory())"),
        )
        assertTrue(
            "VOD 降级纯在线 HLS 分支必须严格限定 channel == null && isVod",
            pm.contains("if (channel == null && isVod && streamKind == VodCacheStreamClassifier.KIND_HLS)"),
        )
        val sharedFactorySection = pm.substringAfter("object ProgressiveMediaSourceFactoryHolder")
        assertFalse(
            "共享 DefaultMediaSourceFactory 不得挂接点播广告过滤器（确保直播零介入）",
            sharedFactorySection.contains("VodAdStrippingHlsPlaylistParserFactory"),
        )
    }
}
