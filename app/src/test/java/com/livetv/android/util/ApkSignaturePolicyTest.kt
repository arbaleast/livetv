package com.livetv.android.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkSignaturePolicyTest {

    private fun digest(char: Char): String = char.toString().repeat(64)

    private val a = digest('a')
    private val b = digest('b')
    private val c = digest('c')

    @Test
    fun `single signer with the same certificate matches`() {
        assertTrue(
            ApkSignaturePolicy.isCompatible(
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a)),
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a)),
            ),
        )
    }

    @Test
    fun `single signer with a different certificate does not match`() {
        assertFalse(
            ApkSignaturePolicy.isCompatible(
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a)),
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(b)),
            ),
        )
    }

    @Test
    fun `multiple signers require the exact same signer set`() {
        assertTrue(
            ApkSignaturePolicy.isCompatible(
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a, b)),
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a, b)),
            ),
        )
        assertFalse(
            ApkSignaturePolicy.isCompatible(
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a, b)),
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a)),
            ),
        )
        assertFalse(
            ApkSignaturePolicy.isCompatible(
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a)),
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a, b)),
            ),
        )
    }

    @Test
    fun `key rotation lineage with new signer matches`() {
        assertTrue(
            ApkSignaturePolicy.isCompatible(
                installed = ApkSignaturePolicy.SigningCertificates(
                    currentSigners = setOf(b),
                    signingCertificateHistory = setOf(a, b),
                ),
                candidate = ApkSignaturePolicy.SigningCertificates(
                    currentSigners = setOf(c),
                    signingCertificateHistory = setOf(a, b, c),
                ),
            ),
        )
    }

    @Test
    fun `key rotation lineage missing the installed history does not match`() {
        assertFalse(
            ApkSignaturePolicy.isCompatible(
                installed = ApkSignaturePolicy.SigningCertificates(
                    currentSigners = setOf(b),
                    signingCertificateHistory = setOf(a, b),
                ),
                candidate = ApkSignaturePolicy.SigningCertificates(
                    currentSigners = setOf(c),
                    signingCertificateHistory = setOf(a, c),
                ),
            ),
        )
    }

    @Test
    fun `old key after rotation does not match`() {
        assertFalse(
            ApkSignaturePolicy.isCompatible(
                installed = ApkSignaturePolicy.SigningCertificates(
                    currentSigners = setOf(b),
                    signingCertificateHistory = setOf(a, b),
                ),
                candidate = ApkSignaturePolicy.SigningCertificates(
                    currentSigners = setOf(a),
                    signingCertificateHistory = setOf(a, b),
                ),
            ),
        )
    }

    @Test
    fun `empty or malformed certificates fail closed`() {
        assertFalse(
            ApkSignaturePolicy.isCompatible(
                ApkSignaturePolicy.SigningCertificates(currentSigners = emptySet()),
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a)),
            ),
        )
        assertFalse(
            ApkSignaturePolicy.isCompatible(
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a)),
                ApkSignaturePolicy.SigningCertificates(currentSigners = emptySet()),
            ),
        )
        assertFalse(
            ApkSignaturePolicy.isCompatible(
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf("not-a-sha256")),
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a)),
            ),
        )
        assertFalse(
            ApkSignaturePolicy.isCompatible(
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a)),
                ApkSignaturePolicy.SigningCertificates(
                    currentSigners = setOf(a),
                    signingCertificateHistory = setOf("bad-history"),
                ),
            ),
        )
    }

    @Test
    fun `digest comparison is case insensitive`() {
        assertTrue(
            ApkSignaturePolicy.isCompatible(
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a.uppercase())),
                ApkSignaturePolicy.SigningCertificates(currentSigners = setOf(a)),
            ),
        )
    }
}
