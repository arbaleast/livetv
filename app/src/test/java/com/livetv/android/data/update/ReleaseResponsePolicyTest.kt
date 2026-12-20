package com.livetv.android.data.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseResponsePolicyTest {

    private fun magic(vararg bytes: Int): ByteArray = ByteArray(bytes.size) { bytes[it].toByte() }

    @Test
    fun `html content type ignores case and charset parameter`() {
        assertTrue(ReleaseResponsePolicy.isHtmlContentType("text/html"))
        assertTrue(ReleaseResponsePolicy.isHtmlContentType("TEXT/HTML; charset=UTF-8"))
        assertTrue(ReleaseResponsePolicy.isHtmlContentType(" Text/Html ; charset=iso-8859-1"))
    }

    @Test
    fun `xhtml is html while json null and blank are not`() {
        assertTrue(ReleaseResponsePolicy.isHtmlContentType("application/xhtml+xml"))
        assertTrue(ReleaseResponsePolicy.isHtmlContentType("APPLICATION/XHTML+XML; charset=utf-8"))
        assertFalse(ReleaseResponsePolicy.isHtmlContentType("application/json; charset=utf-8"))
        assertFalse(ReleaseResponsePolicy.isHtmlContentType("application/octet-stream"))
        assertFalse(ReleaseResponsePolicy.isHtmlContentType(null))
        assertFalse(ReleaseResponsePolicy.isHtmlContentType("   "))
    }

    @Test
    fun `four html body prefixes are detected after bom and leading whitespace`() {
        val samples = listOf(
            "\uFEFF<!DOCTYPE html><html><body>hi</body></html>",
            "  \n<html lang=\"en\">",
            "\t<HEAD><title>x</title></HEAD>",
            "\uFEFF  <!-- comment --><html>",
        )
        samples.forEach { assertTrue(ReleaseResponsePolicy.looksLikeHtmlBody(it)) }
    }

    @Test
    fun `json and plain text bodies are not html`() {
        assertFalse(ReleaseResponsePolicy.looksLikeHtmlBody("{\"schemaVersion\":1}"))
        assertFalse(ReleaseResponsePolicy.looksLikeHtmlBody("   OK"))
        assertFalse(ReleaseResponsePolicy.looksLikeHtmlBody(""))
    }

    @Test
    fun `valid apk zip magic passes with sufficient length`() {
        val header = magic(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        assertTrue(ReleaseResponsePolicy.isValidApkMagic(header, header.size))
        assertTrue(ReleaseResponsePolicy.isValidApkMagic(header, 4))
    }

    @Test
    fun `invalid or short apk magic headers are rejected`() {
        assertFalse(ReleaseResponsePolicy.isValidApkMagic(magic(0x50, 0x4B, 0x03, 0x04), 3))
        assertFalse(ReleaseResponsePolicy.isValidApkMagic(magic(0x50, 0x4B, 0x05, 0x06), 4))
        assertFalse(ReleaseResponsePolicy.isValidApkMagic(magic(0x50, 0x4B, 0x03), 4))
        assertFalse(ReleaseResponsePolicy.isValidApkMagic(magic(0x50, 0x4B, 0x03, 0x05), 4))
        assertFalse(ReleaseResponsePolicy.isValidApkMagic(ByteArray(0), 0))
    }
}
