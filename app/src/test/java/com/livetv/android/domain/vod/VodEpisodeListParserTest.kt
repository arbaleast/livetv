package com.livetv.android.domain.vod

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodEpisodeListParserTest {

    private val url1 = "https://cdn.example.test/1.m3u8"
    private val url2 = "https://cdn.example.test/2.m3u8"

    @Test
    fun `parses hash separated entries and ignores single trailing hash`() {
        val result = VodEpisodeListParser.parse("第1集$$url1#第2集$$url2#")
        assertTrue(result.errors.isEmpty())
        assertEquals(2, result.entries.size)
        assertEquals(VodEpisodeEntry("第1集", url1), result.entries[0])
        assertEquals(VodEpisodeEntry("第2集", url2), result.entries[1])
    }

    @Test
    fun `splits only at first dollar so dollar in url is preserved`() {
        val urlWithDollar = "https://cdn.example.test/a\$b.m3u8"
        val result = VodEpisodeListParser.parse("第1集\$$urlWithDollar")
        assertTrue(result.errors.isEmpty())
        assertEquals(urlWithDollar, result.entries.single().url)
    }

    @Test
    fun `reports empty segment missing dollar empty title and invalid url`() {
        val result = VodEpisodeListParser.parse(
            "第1集$$url1##没有分隔符#\$https://cdn.example.test/x#第2集\$http://cdn.example.test/2#第3集\$$url2",
        )
        assertEquals(2, result.entries.size)
        assertEquals(4, result.errors.size)
        assertEquals(1, result.errors[0].index)
        assertEquals(VodEpisodeEntryErrorCode.EMPTY_SEGMENT, result.errors[0].code)
        assertEquals(2, result.errors[1].index)
        assertEquals(VodEpisodeEntryErrorCode.MISSING_DOLLAR, result.errors[1].code)
        assertEquals(3, result.errors[2].index)
        assertEquals(VodEpisodeEntryErrorCode.EMPTY_TITLE, result.errors[2].code)
        assertEquals(4, result.errors[3].index)
        assertEquals(VodEpisodeEntryErrorCode.INVALID_URL, result.errors[3].code)
        assertEquals(4, result.skippedCount)
        assertTrue(result.hasErrors)
    }

    @Test
    fun `double trailing hash keeps one empty segment error`() {
        val result = VodEpisodeListParser.parse("第1集$$url1##")
        assertEquals(1, result.entries.size)
        assertEquals(1, result.errors.size)
        assertEquals(VodEpisodeEntryErrorCode.EMPTY_SEGMENT, result.errors.single().code)
    }

    @Test
    fun `error policy fails source or degrades with skipped count`() {
        val raw = "第1集$$url1#坏条目#第2集$$url2"
        val failed = VodEpisodeListParser.parse(raw, VodEpisodeErrorPolicy.FAIL_SOURCE)
        assertTrue(failed.sourceFailed)
        assertTrue(failed.entries.isEmpty())
        assertEquals(1, failed.errors.size)
        assertEquals(VodEpisodeEntryErrorCode.MISSING_DOLLAR, failed.errors.single().code)

        val degraded = VodEpisodeListParser.parse(raw, VodEpisodeErrorPolicy.DEGRADE_SKIP)
        assertFalse(degraded.sourceFailed)
        assertEquals(2, degraded.entries.size)
        assertEquals(1, degraded.skippedCount)
        assertEquals(1, degraded.errors.size)

        val clean = VodEpisodeListParser.parse("第1集$$url1#第2集$$url2", VodEpisodeErrorPolicy.FAIL_SOURCE)
        assertFalse(clean.sourceFailed)
        assertEquals(2, clean.entries.size)
        assertEquals(0, clean.skippedCount)
    }

    @Test
    fun `blank and null input yield empty result`() {
        assertTrue(VodEpisodeListParser.parse(null).entries.isEmpty())
        assertTrue(VodEpisodeListParser.parse("   ").errors.isEmpty())
    }

    @Test
    fun `invalid unsafe and empty url produce structured invalid url errors`() {
        val result = VodEpisodeListParser.parse(
            "a\$https://127.0.0.1/1#b\$#c\$javascript:alert(1)",
        )
        assertEquals(3, result.errors.size)
        assertTrue(result.errors.all { it.code == VodEpisodeEntryErrorCode.INVALID_URL })
        assertTrue(result.entries.isEmpty())
    }
}
