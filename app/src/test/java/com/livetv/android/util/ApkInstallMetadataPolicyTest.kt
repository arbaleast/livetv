package com.livetv.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApkInstallMetadataPolicyTest {

    private val pkg = "com.livetv.android"

    @Test
    fun `matching package and valid non-downgrade version with manifest target passes`() {
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.OK,
            ApkInstallMetadataPolicy.verify(
                expectedPackageName = pkg,
                installedVersionCode = 2L,
                candidatePackageName = pkg,
                candidateVersionCode = 3L,
                expectedVersionCode = 3L,
            ),
        )
    }

    @Test
    fun `same version candidate is allowed when manifest target matches`() {
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.OK,
            ApkInstallMetadataPolicy.verify(
                expectedPackageName = pkg,
                installedVersionCode = 3L,
                candidatePackageName = pkg,
                candidateVersionCode = 3L,
                expectedVersionCode = 3L,
            ),
        )
    }

    @Test
    fun `mismatched or empty package names are rejected`() {
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.PACKAGE_NAME_MISMATCH,
            ApkInstallMetadataPolicy.verify(pkg, 2L, "com.other.app", 3L, 3L),
        )
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.PACKAGE_NAME_MISMATCH,
            ApkInstallMetadataPolicy.verify(pkg, 2L, "", 3L, 3L),
        )
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.PACKAGE_NAME_MISMATCH,
            ApkInstallMetadataPolicy.verify(pkg, 2L, null, 3L, 3L),
        )
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.PACKAGE_NAME_MISMATCH,
            ApkInstallMetadataPolicy.verify("", 2L, pkg, 3L, 3L),
        )
    }

    @Test
    fun `invalid candidate or installed version codes fail closed`() {
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.INVALID_VERSION_CODE,
            ApkInstallMetadataPolicy.verify(pkg, 2L, pkg, null, 3L),
        )
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.INVALID_VERSION_CODE,
            ApkInstallMetadataPolicy.verify(pkg, 2L, pkg, 0L, 0L),
        )
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.INVALID_VERSION_CODE,
            ApkInstallMetadataPolicy.verify(pkg, 2L, pkg, -1L, 3L),
        )
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.INVALID_VERSION_CODE,
            ApkInstallMetadataPolicy.verify(pkg, null, pkg, 3L, 3L),
        )
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.INVALID_VERSION_CODE,
            ApkInstallMetadataPolicy.verify(pkg, -1L, pkg, 3L, 3L),
        )
    }

    @Test
    fun `downgrade and manifest target mismatch are rejected`() {
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.VERSION_DOWNGRADE,
            ApkInstallMetadataPolicy.verify(pkg, 4L, pkg, 3L, 3L),
        )
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.VERSION_MISMATCH,
            ApkInstallMetadataPolicy.verify(pkg, 2L, pkg, 3L, 4L),
        )
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.VERSION_MISMATCH,
            ApkInstallMetadataPolicy.verify(pkg, 2L, pkg, 3L, null),
        )
        assertEquals(
            ApkInstallMetadataPolicy.Verdict.VERSION_MISMATCH,
            ApkInstallMetadataPolicy.verify(pkg, 2L, pkg, 3L, 0L),
        )
    }

    @Test
    fun `manifest target version is parsed only from coordinator update apk names`() {
        assertEquals(42L, ApkInstallMetadataPolicy.manifestVersionFromApkName("update-42.apk"))
        assertNull(ApkInstallMetadataPolicy.manifestVersionFromApkName("update-0.apk"))
        assertNull(ApkInstallMetadataPolicy.manifestVersionFromApkName("update-x.apk"))
        assertNull(ApkInstallMetadataPolicy.manifestVersionFromApkName("update-42.apk.tmp"))
        assertNull(ApkInstallMetadataPolicy.manifestVersionFromApkName("random.apk"))
    }
}
