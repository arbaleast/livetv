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

    // ncat22 实测片源（23.976fps 主内容 + 25fps 中插）的 57 个 DISCONTINUITY 块 / 339 片真实时长序列（已脱敏，仅时长）。
    private val ncat22RealBlockDurations: List<List<Double>> = listOf(
        listOf(4.338, 4.171, 4.171, 4.171, 4.171), // block 0
        listOf(5.339, 4.171, 4.171, 2.503, 4.171), // block 1
        listOf(5.255, 4.171, 3.003, 4.171, 4.171), // block 2
        listOf(4.171, 4.171, 4.171, 4.171, 4.171), // block 3
        listOf(1.001, 7.174, 4.171, 4.171, 4.171), // block 4
        listOf(1.752, 4.171, 4.171, 4.171, 4.171), // block 5
        listOf(4.171, 2.878, 4.171, 3.086, 4.796), // block 6
        listOf(4.922, 3.253, 4.129, 3.253, 4.171), // block 7
        listOf(4.171, 4.171, 4.171, 4.171, 4.171), // block 8
        listOf(4.171, 4.171, 2.336, 4.171, 3.962), // block 9
        listOf(4.171, 4.171, 4.171, 4.171, 2.753), // block 10
        listOf(6.131, 3.629, 3.128, 4.171, 4.171), // block 11
        listOf(3.587, 4.171, 4.171, 2.878, 4.046), // block 12
        listOf(4.171, 6.673, 4.171, 4.171, 4.171), // block 13
        listOf(4.171, 3.420, 4.171, 4.171, 4.171, 4.171, 4.171, 4.087, 2.586, 4.171), // block 14
        listOf(4.171, 4.171, 4.171, 2.336, 4.171), // block 15
        listOf(2.794, 4.171, 3.837, 4.171, 5.380, 1.919, 4.338, 4.171, 3.962, 6.298, 4.171, 4.171, 3.795, 1.084, 4.421, 6.089, 3.045, 6.465, 4.171, 0.626), // block 16
        listOf(4.296, 4.171, 4.713, 2.628, 4.171), // block 17
        listOf(4.755, 3.337, 4.171, 4.171, 4.171), // block 18
        listOf(2.544, 4.171, 5.380, 4.171, 4.171, 5.839, 4.171, 4.171, 4.171, 3.003), // block 19
        listOf(4.171, 0.751, 4.463, 4.171, 4.046), // block 20
        listOf(3.337, 4.171, 4.171, 5.964, 2.211), // block 21
        listOf(3.545, 4.671, 3.754, 7.257, 4.171), // block 22
        listOf(4.171, 1.502, 4.213, 2.169, 4.755), // block 23
        listOf(3.837, 3.795, 4.004, 5.047), // block 24
        listOf(6.880, 3.440), // block 25（中插前 2 片，1 片显著偏离主网格）
        listOf(2.760, 5.760, 0.920), // block 26（中插后 3 片，2 片显著偏离主网格）
        listOf(3.670, 4.755, 2.753, 3.837, 3.754), // block 27
        listOf(4.171, 4.171, 4.171, 4.588, 4.171), // block 28
        listOf(4.171, 4.171, 4.171, 2.753, 5.505), // block 29
        listOf(4.171, 4.171, 4.171, 4.004, 4.171, 4.171, 4.171, 2.794, 2.711, 4.171), // block 30
        listOf(4.171, 6.840, 4.171, 0.792, 3.212), // block 31
        listOf(5.631, 4.171, 4.254, 4.171, 4.171), // block 32
        listOf(4.171, 4.171, 4.171, 4.171, 4.171), // block 33
        listOf(1.126, 4.087, 5.172, 4.171, 2.586), // block 34
        listOf(4.171, 4.129, 4.171, 4.171, 4.171), // block 35
        listOf(4.171, 4.171, 4.171, 4.171, 4.546), // block 36
        listOf(1.752, 7.299, 2.920, 4.171, 4.171), // block 37
        listOf(4.171, 4.171, 4.171, 4.171, 4.171), // block 38
        listOf(4.171, 4.171, 4.171, 4.171, 4.171, 1.460, 4.171, 2.294, 4.171, 5.839, 3.795, 3.003, 4.713, 4.171, 3.462), // block 39
        listOf(3.128, 6.381, 2.711, 4.171, 2.336), // block 40
        listOf(4.171, 4.171, 4.171, 3.712, 7.257), // block 41
        listOf(4.171, 4.171, 1.919, 5.714, 4.171), // block 42
        listOf(4.171, 4.171, 4.171, 4.171, 4.171), // block 43
        listOf(3.795, 4.171, 4.004, 4.171, 4.171), // block 44
        listOf(2.294, 4.171, 1.919, 4.171, 4.713), // block 45
        listOf(4.171, 4.171, 4.171, 4.171, 4.171), // block 46
        listOf(3.212, 4.171, 2.419, 3.462, 4.171), // block 47
        listOf(4.171, 4.171, 4.171, 4.588, 3.420), // block 48
        listOf(3.295, 3.712, 3.921, 4.171, 5.214), // block 49
        listOf(2.377, 4.254, 4.004, 4.922, 4.213, 4.296, 5.172, 2.377, 4.171, 4.171), // block 50
        listOf(4.171, 3.587, 4.171, 4.171, 2.836), // block 51
        listOf(6.215, 3.295, 2.419, 7.132, 4.171, 4.171, 1.835, 2.169, 6.089, 3.837), // block 52
        listOf(4.171, 3.212, 3.253, 4.171, 3.545), // block 53
        listOf(4.171, 7.508, 4.171, 4.171, 4.171, 4.171, 4.171, 4.171, 1.627, 2.002, 4.922, 2.878, 3.837, 3.837, 4.796), // block 54
        listOf(3.837, 3.670, 6.006, 4.171, 2.044), // block 55
        listOf(5.631, 2.419, 6.340, 1.668, 6.006), // block 56
    )

    // ncat22 实测 S1 片源（23.976fps 主内容 + 25fps 3+2 拆块中插）的 64 个 DISCONTINUITY 块 / 344 片真实时长序列（已脱敏，仅时长）。
    private val s1Ep10RealBlockDurations: List<List<Double>> = listOf(
        listOf(4.755, 4.171, 4.171, 4.171, 5.214), // block 0
        listOf(1.543, 4.171, 4.087, 7.841, 4.171), // block 1
        listOf(4.171, 3.629, 3.587, 4.004, 2.461), // block 2
        listOf(4.171, 2.211, 6.215, 4.171, 4.171), // block 3
        listOf(4.171, 1.835, 3.003, 4.504, 5.339), // block 4
        listOf(2.628, 4.171, 5.672, 4.796, 4.171), // block 5
        listOf(4.171, 3.795, 4.171, 4.588, 4.171), // block 6
        listOf(4.171, 4.171, 2.586, 4.171, 1.251), // block 7
        listOf(4.713, 4.171, 6.173, 4.171, 4.171), // block 8
        listOf(1.627, 3.086, 4.046, 4.171, 6.506), // block 9
        listOf(0.709, 7.466, 3.378, 3.045, 4.171), // block 10
        listOf(1.96, 6.715, 3.378, 4.171, 1.793), // block 11
        listOf(4.755, 3.128, 4.171, 4.63, 4.171), // block 12
        listOf(4.171, 3.837, 6.423, 1.793, 4.171), // block 13
        listOf(2.544, 4.171, 4.087, 4.379, 4.171), // block 14
        listOf(6.673, 4.171, 4.171, 4.171, 4.171), // block 15
        listOf(3.587, 3.17, 4.171, 4.922, 2.002), // block 16
        listOf(4.171, 2.336, 4.838, 4.838, 4.171, 4.171, 1.71, 4.171, 4.171, 4.171), // block 17
        listOf(3.962, 4.171, 4.129, 4.171, 6.798), // block 18
        listOf(1.168, 3.17, 7.257, 2.92, 3.337), // block 19
        listOf(4.171, 4.171, 3.837, 4.171, 4.171), // block 20
        listOf(4.171, 2.169, 4.171, 4.171, 4.171), // block 21
        listOf(3.378, 7.341, 0.626, 4.171, 4.379), // block 22
        listOf(6.798, 4.171, 0.584, 5.589, 2.628), // block 23
        listOf(4.171, 4.796, 6.048, 4.171, 4.171), // block 24
        listOf(4.171, 4.171, 2.586, 4.171, 2.002), // block 25
        listOf(5.756, 4.171, 4.171, 3.587, 4.171), // block 26
        listOf(0.876, 6.215, 2.961, 3.503, 4.88), // block 27
        listOf(4.004, 4.171, 4.171, 3.921), // block 28
        listOf(6.88, 3.44, 2.76), // block 29
        listOf(5.76, 0.92), // block 30
        listOf(4.171, 3.253, 4.171, 3.212, 3.754), // block 31
        listOf(6.59, 1.46, 5.547, 2.92, 5.047), // block 32
        listOf(2.961, 5.881, 4.171, 2.961, 4.004), // block 33
        listOf(3.962, 4.171, 3.545, 4.671, 4.171), // block 34
        listOf(4.171, 3.462, 4.171, 3.754, 4.171), // block 35
        listOf(4.171, 1.627, 4.171, 4.171, 6.548), // block 36
        listOf(4.171, 4.171, 4.171, 4.171, 1.71, 4.171, 2.669, 6.965, 2.002, 4.171), // block 37
        listOf(4.171, 4.171, 3.921, 4.171, 5.589), // block 38
        listOf(1.835, 4.171, 4.171, 4.171, 4.171), // block 39
        listOf(4.171, 2.252, 4.171, 4.171, 4.171), // block 40
        listOf(3.42, 6.423, 4.171, 4.171, 4.171), // block 41
        listOf(4.171, 0.834, 3.962, 5.339, 2.878), // block 42
        listOf(4.171, 3.879, 6.548, 3.67, 3.253), // block 43
        listOf(2.878, 4.796, 2.753, 4.046, 3.754), // block 44
        listOf(5.297, 3.462, 4.171, 3.587, 7.257), // block 45
        listOf(1.668, 4.171, 3.42, 4.171, 6.173), // block 46
        listOf(1.126, 4.171, 4.171, 4.171, 3.212), // block 47
        listOf(4.171, 4.171, 4.713, 6.673, 2.711), // block 48
        listOf(2.252, 4.171, 4.171, 4.171, 5.255, 4.087, 2.336, 4.171, 3.337, 4.171), // block 49
        listOf(4.171, 3.253, 4.963, 4.171, 3.045), // block 50
        listOf(4.171, 5.214, 4.171, 4.171, 4.171), // block 51
        listOf(5.631, 3.837, 3.337, 4.171, 1.293), // block 52
        listOf(4.171, 4.171, 4.171, 4.171, 4.171), // block 53
        listOf(4.171, 3.545, 6.173, 2.127, 4.171, 2.586, 7.841, 0.667, 5.756, 2.711), // block 54
        listOf(3.921, 3.503, 3.42, 4.129, 6.84), // block 55
        listOf(3.337, 3.337, 3.212, 4.171, 4.171), // block 56
        listOf(3.378, 4.171, 4.171, 4.171, 6.632, 4.171, 4.171, 4.171, 4.171, 4.171), // block 57
        listOf(3.962, 2.419, 4.171, 2.794, 4.171), // block 58
        listOf(4.171, 4.671, 4.171, 4.171, 3.17), // block 59
        listOf(1.71, 4.171, 6.548, 4.755, 4.171), // block 60
        listOf(2.336, 1.793, 5.172, 3.587, 4.588), // block 61
        listOf(2.794, 4.671, 3.712, 3.67, 7.424), // block 62
        listOf(4.171, 4.171, 1.168, 4.129, 3.378, 3.712, 5.005, 2.794, 4.922, 4.505) // block 63
    )

    private fun buildNcat22HashPlaylist(withKeySwitches: Boolean = false): String {
        val sb = StringBuilder()
        fun line(s: String) {
            sb.append(s).append('\n')
        }
        var seq = 1
        fun emitSeg(dur: Double) {
            line("#EXTINF:%.3f,".format(java.util.Locale.US, dur))
            line(fakeHex32(seq++))
        }
        line("#EXTM3U")
        line("#EXT-X-VERSION:3")
        line("#EXT-X-PLAYLIST-TYPE:VOD")
        line("#EXT-X-MEDIA-SEQUENCE:0")
        line("#EXT-X-TARGETDURATION:8")
        for ((blockIndex, durations) in ncat22RealBlockDurations.withIndex()) {
            line("#EXT-X-DISCONTINUITY")
            if (withKeySwitches && blockIndex == 25) {
                line("#EXT-X-KEY:METHOD=AES-128,URI=\"ad-key-1.key\"")
            }
            if (withKeySwitches && blockIndex == 26) {
                line("#EXT-X-KEY:METHOD=AES-128,URI=\"ad-key-2.key\"")
            }
            if (withKeySwitches && blockIndex == 27) {
                line("#EXT-X-KEY:METHOD=NONE")
            }
            for (d in durations) emitSeg(d)
        }
        line("#EXT-X-ENDLIST")
        return sb.toString()
    }

    private fun buildHashPlaylistFromBlocks(blockDurations: List<List<Double>>): String {
        val sb = StringBuilder()
        fun line(s: String) {
            sb.append(s).append('\n')
        }
        var seq = 1
        fun emitSeg(dur: Double) {
            line("#EXTINF:%.3f,".format(java.util.Locale.US, dur))
            line(fakeHex32(seq++))
        }
        line("#EXTM3U")
        line("#EXT-X-VERSION:3")
        line("#EXT-X-PLAYLIST-TYPE:VOD")
        line("#EXT-X-MEDIA-SEQUENCE:0")
        line("#EXT-X-TARGETDURATION:8")
        for (durations in blockDurations) {
            line("#EXT-X-DISCONTINUITY")
            for (d in durations) emitSeg(d)
        }
        line("#EXT-X-ENDLIST")
        return sb.toString()
    }

    private fun buildHighFrequency23Point976MainPlaylist(withSingleDeviatingSegment: Boolean): String {
        // 77/78/79/81/82 帧的 23.976fps 切片严格只对齐 23.976 网格（非 4 的倍数，避免与 29.97 网格重叠）。
        val frameDurations = listOf(77, 78, 79, 81, 82).map { it * 1001.0 / 24000.0 }
        val blocks = ArrayList<List<Double>>()
        for (block in 0 until 30) {
            blocks.add(
                frameDurations.mapIndexed { seg, dur ->
                    if (withSingleDeviatingSegment && block == 14 && seg == 4) 4.020 else dur
                },
            )
        }
        return buildHashPlaylistFromBlocks(blocks)
    }

    private fun build29Point97HashSplitAdPlaylist(): String {
        val mainDurations = listOf(118, 121, 119, 117, 122).map { it * 1001.0 / 30000.0 }
        val blocks = ArrayList<List<Double>>()
        for (i in 0 until 30) blocks.add(mainDurations)
        blocks.add(15, listOf(3.16, 3.28))
        blocks.add(16, listOf(3.20, 3.24, 3.16))
        return buildHashPlaylistFromBlocks(blocks)
    }

    private fun buildSameFps25HashPlaylist(): String {
        val mainCycle = listOf(4.0, 3.72, 4.56, 3.84, 4.08, 3.48, 6.24, 2.56)
        val main1 = List(120) { mainCycle[it % mainCycle.size] }
        val main2 = List(240) { mainCycle[it % mainCycle.size] }
        val main3 = List(180) { mainCycle[it % mainCycle.size] }
        val sameFpsAd = listOf(4.0, 4.0, 4.0, 4.0, 4.0)
        return buildHashPlaylistFromBlocks(
            listOf(main1, sameFpsAd, main2, sameFpsAd, main3),
        )
    }

    private fun buildAes128MethodNoneAdsPlaylist(): String {
        val sb = StringBuilder()
        fun line(s: String) {
            sb.append(s).append('\n')
        }
        var seq = 1
        fun emitSeg(dur: Double) {
            line("#EXTINF:%.3f,".format(java.util.Locale.US, dur))
            line(fakeHex32(seq++))
        }
        line("#EXTM3U")
        line("#EXT-X-VERSION:3")
        line("#EXT-X-PLAYLIST-TYPE:VOD")
        line("#EXT-X-MEDIA-SEQUENCE:0")
        line("#EXT-X-TARGETDURATION:8")
        line("#EXT-X-KEY:METHOD=AES-128,URI=\"main.key\"")
        line("#EXT-X-DISCONTINUITY")
        repeat(120) { emitSeg(4.0) }
        line("#EXT-X-DISCONTINUITY")
        line("#EXT-X-KEY:METHOD=NONE")
        repeat(4) { emitSeg(4.171) }
        line("#EXT-X-DISCONTINUITY")
        line("#EXT-X-KEY:METHOD=AES-128,URI=\"main.key\"")
        repeat(120) { emitSeg(4.0) }
        line("#EXT-X-DISCONTINUITY")
        line("#EXT-X-KEY:METHOD=NONE")
        repeat(4) { emitSeg(4.171) }
        line("#EXT-X-ENDLIST")
        return sb.toString()
    }

    private fun buildFourBlockNonMainRunPlaylist(): String {
        val mainDurations = listOf(77, 78, 79, 81, 82).map { it * 1001.0 / 24000.0 }
        val blocks = ArrayList<List<Double>>()
        for (i in 0 until 30) blocks.add(mainDurations)
        blocks.add(listOf(3.16, 3.28))
        blocks.add(listOf(3.16, 3.20))
        blocks.add(listOf(3.28, 3.24))
        blocks.add(listOf(3.20, 3.16))
        for (i in 0 until 30) blocks.add(mainDurations)
        return buildHashPlaylistFromBlocks(blocks)
    }

    private fun buildIntegerSecondHashPlaylist(): String {
        val blocks = List(30) { List(5) { 4.0 } }
        return buildHashPlaylistFromBlocks(blocks)
    }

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
    fun `strategy C strips yzzyvip hash-filename mid-roll ads and high-confidence 30fps post-roll ad`() {
        val raw = buildYzzyvipHashPlaylist(includeMid1 = true, includeMid2 = true, includePostRoll = true)
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertTrue(result.modified)
        // 两个中插岛命中后，片尾 30fps 贴片满足高置信 C2 门禁，一并剥离。
        assertEquals(3, result.strippedIslandCount)
        assertEquals(13, result.strippedSegmentCount)
        assertEquals(50.60, result.strippedDurationSec, 0.02)

        val cleaned = result.playlistText
        assertTrue(cleaned.trimEnd().endsWith("#EXT-X-ENDLIST"))
        // 仅保留清单最前端的前置 DISCONTINUITY，末尾不得残留悬空断层标签。
        assertEquals(1, cleaned.lines().count { it.trim() == "#EXT-X-DISCONTINUITY" })
        val cleanedLines = cleaned.trimEnd().lines()
        assertEquals("#EXT-X-ENDLIST", cleanedLines.last().trim())
        assertEquals(fakeHex32(549), cleanedLines[cleanedLines.lastIndex - 1].trim())
        for (adSeq in 121..124) {
            assertFalse("中插广告 seq=$adSeq 不得残留", cleaned.contains(fakeHex32(adSeq)))
        }
        for (adSeq in 365..369) {
            assertFalse("中插广告 seq=$adSeq 不得残留", cleaned.contains(fakeHex32(adSeq)))
        }
        for (postSeq in 550..553) {
            assertFalse("高置信片尾贴片 seq=$postSeq 不得残留", cleaned.contains(fakeHex32(postSeq)))
        }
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

    @Test
    fun `ncat22 full fixture locks 23_976 grid and strips merged ad island without touching B24 or B27`() {
        val raw = buildNcat22HashPlaylist()
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertEquals(57, ncat22RealBlockDurations.size)
        assertEquals(339, ncat22RealBlockDurations.sumOf { it.size })
        assertTrue(result.modified)
        assertEquals(1, result.strippedIslandCount)
        assertEquals(5, result.strippedSegmentCount)
        assertEquals(19.76, result.strippedDurationSec, 0.01)

        val cleaned = result.playlistText
        // 广告岛 149..153 共 5 片：块 25 的前 2 片与块 26 的 3 片必须全部移除，不得残留前 2 片。
        for (adSeq in 150..154) {
            assertFalse("广告切片 seq=$adSeq 不得残留", cleaned.contains(fakeHex32(adSeq)))
        }
        // B24（4 片全对齐正片块）与 B27（后续主块）必须完整保留。
        for (keepSeq in 146..149) {
            assertTrue("B24 正片切片 seq=$keepSeq 必须保留", cleaned.contains(fakeHex32(keepSeq)))
        }
        for (keepSeq in 155..159) {
            assertTrue("B27 正片切片 seq=$keepSeq 必须保留", cleaned.contains(fakeHex32(keepSeq)))
        }
        // 仅去掉 2 个广告块及其成对断层：57 个原 DISCONTINUITY 中应剩 54 个。
        assertEquals(54, cleaned.lines().count { it.trim() == "#EXT-X-DISCONTINUITY" })
        assertEquals(334, cleaned.lines().count { it.trim().startsWith("#EXTINF:") })
        assertEquals("#EXT-X-MEDIA-SEQUENCE:0", cleaned.lines().first { it.trim().startsWith("#EXT-X-MEDIA-SEQUENCE:") }.trim())
        assertEquals("vod_hls_ad_stripped islands=1 segments=5 durationSec=19.76", VodHlsPlaylistSanitizer.formatSanitizedLogSummary(result))
    }

    @Test
    fun `ncat22 cleaned playlist keeps syntax valid and has no consecutive discontinuities`() {
        val raw = buildNcat22HashPlaylist()
        val cleansed = VodHlsPlaylistSanitizer.sanitize(raw).playlistText

        assertTrue(cleansed.trimEnd().endsWith("#EXT-X-ENDLIST"))
        val bodyLines = cleansed.lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertTrue(bodyLines.first() == "#EXTM3U")
        for (i in 0 until bodyLines.size - 1) {
            assertFalse(
                "删除合并岛后不得出现连续 #EXT-X-DISCONTINUITY",
                bodyLines[i] == "#EXT-X-DISCONTINUITY" && bodyLines[i + 1] == "#EXT-X-DISCONTINUITY",
            )
            if (bodyLines[i].startsWith("#EXTINF:")) {
                assertFalse("每个 #EXTINF 后必须紧跟切片 URI", bodyLines[i + 1].startsWith("#"))
            }
        }
        assertTrue(bodyLines.none { it.contains("ad-key") })
        val durRegex = Regex("^#EXTINF:([0-9.]+)")
        val retainedDuration = bodyLines.mapNotNull { durRegex.find(it)?.groupValues?.get(1)?.toDoubleOrNull() }.sum()
        assertEquals(1358.504 - 19.76, retainedDuration, 0.02)
    }

    @Test
    fun `high-frequency 23_976 main grid with occasional deviation and key switches fails closed`() {
        val cleanMain = buildHighFrequency23Point976MainPlaylist(withSingleDeviatingSegment = false)
        val cleanResult = VodHlsPlaylistSanitizer.sanitize(cleanMain)
        assertFalse("23.976fps 高频 DISCONTINUITY 纯正片不得被误删", cleanResult.modified)
        assertEquals(cleanMain, cleanResult.playlistText)

        val deviatingMain = buildHighFrequency23Point976MainPlaylist(withSingleDeviatingSegment = true)
        val deviatingResult = VodHlsPlaylistSanitizer.sanitize(deviatingMain)
        assertFalse("单块仅 1 片轻微偏离且无广告岛证据时不得误删", deviatingResult.modified)
        assertEquals(deviatingMain, deviatingResult.playlistText)

        val keySwitch = buildNcat22HashPlaylist(withKeySwitches = true)
        val keyResult = VodHlsPlaylistSanitizer.sanitize(keySwitch)
        assertFalse("广告岛内发生 KEY 切换时必须 fail-closed 原样放行", keyResult.modified)
        assertEquals(keySwitch, keyResult.playlistText)
    }

    @Test
    fun `ncat22 S1 three plus two split ad island strips all five segments without tail residue`() {
        val raw = buildHashPlaylistFromBlocks(s1Ep10RealBlockDurations)
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertEquals(64, s1Ep10RealBlockDurations.size)
        assertEquals(344, s1Ep10RealBlockDurations.sumOf { it.size })
        assertTrue(result.modified)
        assertEquals(1, result.strippedIslandCount)
        assertEquals(5, result.strippedSegmentCount)
        assertEquals(19.76, result.strippedDurationSec, 0.02)

        val cleaned = result.playlistText
        for (adSeq in 150..154) {
            assertFalse("S1 广告切片 seq=$adSeq 不得残留", cleaned.contains(fakeHex32(adSeq)))
        }
        for (keepSeq in 146..149) {
            assertTrue("S1 block28 正片 seq=$keepSeq 必须保留", cleaned.contains(fakeHex32(keepSeq)))
        }
        for (keepSeq in 155..159) {
            assertTrue("S1 block31 正片 seq=$keepSeq 必须保留", cleaned.contains(fakeHex32(keepSeq)))
        }
        assertEquals(61, cleaned.lines().count { it.trim() == "#EXT-X-DISCONTINUITY" })
        assertEquals(339, cleaned.lines().count { it.trim().startsWith("#EXTINF:") })
    }

    @Test
    fun `same fps 25 hash ads pass through untouched`() {
        val raw = buildSameFps25HashPlaylist()
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertFalse("25fps 正片内同帧率哈希广告无网格偏离，C2 无法识别，必须原样放行", result.modified)
        assertEquals(raw, result.playlistText)
    }

    @Test
    fun `AES128 main with METHOD NONE mid-roll and tail ads fails closed`() {
        val raw = buildAes128MethodNoneAdsPlaylist()
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertFalse("跨 EXT-X-KEY 状态切换与片尾无右侧主块的广告必须 fail-closed 放行", result.modified)
        assertEquals(raw, result.playlistText)
    }

    @Test
    fun `high-frequency 29_97 hash stream with split 25fps mid-roll strips merged island accurately`() {
        val raw = build29Point97HashSplitAdPlaylist()
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertTrue(result.modified)
        assertEquals(1, result.strippedIslandCount)
        assertEquals(5, result.strippedSegmentCount)
        assertEquals(16.04, result.strippedDurationSec, 0.02)

        val cleaned = result.playlistText
        // 广告块插在主块 14 与 15 之间，seq=76..80（block 0..14 各 5 片 = 75 片）。
        for (adSeq in 76..80) {
            assertFalse("29.97 广告 seq=$adSeq 不得残留", cleaned.contains(fakeHex32(adSeq)))
        }
        for (keepSeq in 71..75) {
            assertTrue("29.97 左侧主片 seq=$keepSeq 必须保留", cleaned.contains(fakeHex32(keepSeq)))
        }
        for (keepSeq in 81..85) {
            assertTrue("29.97 右侧主片 seq=$keepSeq 必须保留", cleaned.contains(fakeHex32(keepSeq)))
        }
        assertEquals(29, cleaned.lines().count { it.trim() == "#EXT-X-DISCONTINUITY" })
        assertEquals(150, cleaned.lines().count { it.trim().startsWith("#EXTINF:") })
    }

    @Test
    fun `non-unique fallback grids fail closed and never strip integer second hash playlists`() {
        val raw = buildIntegerSecondHashPlaylist()
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertFalse("24/25/30 多网格同时满足回退锁定门槛时必须放弃锁定并原样放行", result.modified)
        assertEquals(raw, result.playlistText)
    }

    @Test
    fun `more than three consecutive non-main abnormal blocks fail closed without partial truncation`() {
        val raw = buildFourBlockNonMainRunPlaylist()
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertFalse("连续 4 个非主异常块超过 3 块合并上限时必须整段放弃，不得截断硬删", result.modified)
        assertEquals(raw, result.playlistText)
    }

    @Test
    fun `xifang cowboy bebop ep6 23_976 main strips 30fps mid-roll B1 and tail B3`() {
        val raw = buildXifangCowboyBebopEp6Fixture()
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertTrue(result.modified)
        assertEquals(2, result.strippedIslandCount)
        assertEquals(9, result.strippedSegmentCount)
        assertEquals(34.13, result.strippedDurationSec, 0.05)

        val cleaned = result.playlistText
        for (adSeq in 125..128) {
            assertFalse("B1 广告切片 seq=$adSeq 不得残留", cleaned.contains(fakeHex32(adSeq)))
        }
        for (adSeq in 375..379) {
            assertFalse("B3 片尾贴片 seq=$adSeq 不得残留", cleaned.contains(fakeHex32(adSeq)))
        }
        for (keepSeq in 1..124) {
            assertTrue("B0 主片 seq=$keepSeq 必须保留", cleaned.contains(fakeHex32(keepSeq)))
        }
        for (keepSeq in 129..374) {
            assertTrue("B2 主片 seq=$keepSeq 必须保留", cleaned.contains(fakeHex32(keepSeq)))
        }
        assertEquals(370, cleaned.lines().count { it.trim().startsWith("#EXTINF:") })
        val cleanedLines = cleaned.trimEnd().lines()
        assertEquals("#EXT-X-ENDLIST", cleanedLines.last().trim())
        assertEquals(fakeHex32(374), cleanedLines[cleanedLines.lastIndex - 1].trim())
        assertEquals(1, cleaned.lines().count { it.trim() == "#EXT-X-DISCONTINUITY" })
    }

    @Test
    fun `high-confidence tail C2 requires a stripped mid-roll island`() {
        val frameDurations = listOf(77, 78, 79, 81, 82).map { it * 1001.0 / 24000.0 }
        val main = List(150) { frameDurations[it % frameDurations.size] }
        val tail = listOf(5.933333, 3.333333, 2.800000, 5.300000, 0.300000)
        val raw = buildHashPlaylistFromBlocks(listOf(main, tail))
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertFalse("无中插剥离岛时片尾不能启用高置信 C2", result.modified)
        assertEquals(raw, result.playlistText)
    }

    @Test
    fun `high-confidence tail C2 rejects tail longer than 25 seconds`() {
        val frameDurations = listOf(77, 78, 79, 81, 82).map { it * 1001.0 / 24000.0 }
        val main = List(150) { frameDurations[it % frameDurations.size] }
        val midAd = listOf(6.633333, 3.333333, 4.800000, 1.700000)
        val overLimitTail = listOf(6.0, 5.0, 5.0, 5.0, 5.0)
        val raw = buildHashPlaylistFromBlocks(listOf(main, midAd, main, overLimitTail))
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertTrue(result.modified)
        assertEquals(1, result.strippedIslandCount)
        assertEquals(4, result.strippedSegmentCount)
        assertEquals(16.47, result.strippedDurationSec, 0.02)
        val cleaned = result.playlistText
        for (adSeq in 151..154) {
            assertFalse("中插广告 seq=$adSeq 不得残留", cleaned.contains(fakeHex32(adSeq)))
        }
        for (tailSeq in 305..309) {
            assertTrue("超出 25s 上限的片尾 seq=$tailSeq 必须保留", cleaned.contains(fakeHex32(tailSeq)))
        }
    }

    @Test
    fun `high-confidence tail C2 requires two hard deviations and full alternative grid alignment`() {
        val frameDurations = listOf(77, 78, 79, 81, 82).map { it * 1001.0 / 24000.0 }
        val main = List(150) { frameDurations[it % frameDurations.size] }
        val midAd = listOf(6.633333, 3.333333, 4.800000, 1.700000)

        val onlyOneHardTail = listOf(5.933333, 3.333333, 5.300000)
        val singleDeviation = VodHlsPlaylistSanitizer.sanitize(
            buildHashPlaylistFromBlocks(listOf(main, midAd, main, onlyOneHardTail)),
        )
        assertTrue(singleDeviation.modified)
        assertEquals(1, singleDeviation.strippedIslandCount)
        assertEquals(4, singleDeviation.strippedSegmentCount)
        for (tailSeq in 305..307) {
            assertTrue("仅 1 片强偏离的片尾 seq=$tailSeq 必须保留", singleDeviation.playlistText.contains(fakeHex32(tailSeq)))
        }

        val notFullyAlignedTail = listOf(5.933333, 3.333333, 2.800000, 5.300000, 4.123456)
        val mixedGrid = VodHlsPlaylistSanitizer.sanitize(
            buildHashPlaylistFromBlocks(listOf(main, midAd, main, notFullyAlignedTail)),
        )
        assertTrue(mixedGrid.modified)
        assertEquals(1, mixedGrid.strippedIslandCount)
        assertEquals(4, mixedGrid.strippedSegmentCount)
        for (tailSeq in 305..309) {
            assertTrue("未 100% 对齐替代网格的片尾 seq=$tailSeq 必须保留", mixedGrid.playlistText.contains(fakeHex32(tailSeq)))
        }
    }

    @Test
    fun `strong alternative grid lock rejects main block with more than 20 percent alt grid alignment`() {
        val raw = buildStrongAltGuardPlaylist(altAlignedPerTen = 3)
        val result = VodHlsPlaylistSanitizer.sanitize(raw)

        assertFalse("主块对 30fps 网格对齐率超过 20% 时强异网格分支必须 fail-closed", result.modified)
        assertEquals(raw, result.playlistText)
    }

    @Test
    fun `strong alternative grid requires at least one hard deviation and three segments`() {
        val frameDurations = listOf(77, 78, 79, 81, 82).map { it * 1001.0 / 24000.0 }
        val main1 = List(150) { frameDurations[it % frameDurations.size] }
        val main2 = main1
        // 4 片全部落在 2–4ms（无任何 >4ms），强异网格分支不得命中。
        val softOnly = buildHashPlaylistFromBlocks(listOf(main1, List(4) { 3.333333 }, main2))
        assertFalse(VodHlsPlaylistSanitizer.sanitize(softOnly).modified)
        // 2 片虽满足软/硬偏离，但不足强异网格分支最少 3 片。
        val tooShort = buildHashPlaylistFromBlocks(listOf(main1, listOf(3.333333, 1.700000), main2))
        assertFalse(VodHlsPlaylistSanitizer.sanitize(tooShort).modified)
    }

    private fun buildXifangCowboyBebopEp6Fixture(): String {
        val frameDurations = listOf(77, 78, 79, 81, 82).map { it * 1001.0 / 24000.0 }
        val main1 = List(124) { frameDurations[it % frameDurations.size] }
        val main2 = List(246) { frameDurations[it % frameDurations.size] }
        val ad = listOf(6.633333, 3.333333, 4.800000, 1.700000)
        val postRoll = listOf(5.933333, 3.333333, 2.800000, 5.300000, 0.300000)
        return buildHashPlaylistFromBlocks(listOf(main1, ad, main2, postRoll))
    }

    private fun buildStrongAltGuardPlaylist(altAlignedPerTen: Int): String {
        val frame23Only = 77 * 1001.0 / 24000.0
        val common23And30 = 4 * 1001.0 / 24000.0
        val cycle = List(10) { if (it < altAlignedPerTen) common23And30 else frame23Only }
        val main1 = List(150) { cycle[it % cycle.size] }
        val main2 = main1
        val ad = listOf(6.633333, 3.333333, 4.800000, 1.700000)
        return buildHashPlaylistFromBlocks(listOf(main1, ad, main2))
    }
}
