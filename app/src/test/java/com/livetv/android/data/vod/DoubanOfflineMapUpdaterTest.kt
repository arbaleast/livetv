package com.livetv.android.data.vod

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 离线映射手动更新器：HTTPS/重定向门禁、双 SHA-256、体积上限与失败保旧。 */
class DoubanOfflineMapUpdaterTest {

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    private fun movieKey(tmdbId: Int): Int = tmdbId and 0x3FFFFFFF

    private fun tvKey(tmdbId: Int): Int = (1 shl 30) or (tmdbId and 0x3FFFFFFF)

    private fun lvdm(
        records: List<Pair<Int, Long>>,
        builtAtSec: Long = 1_700_000_000L,
        magic: Int = DoubanOfflineIdMap.MAGIC,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { stream ->
            stream.writeInt(magic)
            stream.writeShort(DoubanOfflineIdMap.VERSION)
            stream.writeShort(0)
            stream.writeInt(records.size)
            stream.writeInt(builtAtSec.toInt())
            records.forEach { (key, value) ->
                stream.writeInt(key)
                stream.writeInt(value.toInt())
            }
        }
        return out.toByteArray()
    }

    private fun gzip(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifestJson(
        raw: ByteArray,
        gz: ByteArray,
        recordCount: Long,
        builtAtSec: Long,
        downloadUrl: String? = null,
        rawSha: String = sha256(raw),
        gzipSha: String = sha256(gz),
        rawSize: Long = raw.size.toLong(),
        gzipSize: Long = gz.size.toLong(),
        schemaVersion: Int = 1,
        format: String = "LVDM",
    ): ByteArray = JSONObject().apply {
        put("schema_version", schemaVersion)
        put("format", format)
        put("record_count", recordCount)
        put("built_at_sec", builtAtSec)
        put("raw_size_bytes", rawSize)
        put("gzip_size_bytes", gzipSize)
        put("raw_sha256", rawSha)
        put("gzip_sha256", gzipSha)
        if (downloadUrl != null) put("download_url", downloadUrl)
    }.toString().toByteArray(Charsets.UTF_8)

    private class FakeRequester : DoubanOfflineMapHttpRequester {
        val requested = ArrayList<String>()
        private val routes = HashMap<String, () -> DoubanOfflineMapHttpResult?>()

        override fun request(
            url: String,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
        ): DoubanOfflineMapHttpResult? {
            requested += url
            return routes[url]?.invoke()
        }

        fun route(
            url: String,
            status: Int,
            body: ByteArray? = null,
            headers: Map<String, String> = emptyMap(),
        ) {
            routes[url] = {
                DoubanOfflineMapHttpResult(
                    status = status,
                    headers = headers,
                    body = body?.let { ByteArrayInputStream(it) },
                )
            }
        }
    }

    private fun installValidOldMap(dir: File): DoubanOfflineIdMap {
        val map = DoubanOfflineIdMap(File(dir, DoubanOfflineIdMap.FILE_NAME))
        val oldTmp = File(dir, "old_${System.nanoTime()}.bin")
        oldTmp.writeBytes(
            lvdm(listOf(movieKey(1) to 5L), builtAtSec = 1_690_000_000L),
        )
        assertTrue(map.replaceAtomically(oldTmp))
        assertEquals("5", map.lookup(DoubanMediaType.MOVIE, 1))
        return map
    }

    private fun assertNoTmp(dir: File) {
        assertFalse(
            "失败后不得遗留临时文件",
            dir.listFiles().orEmpty().any { it.name.endsWith(".tmp") },
        )
    }

    private fun assertOldMapIntact(map: DoubanOfflineIdMap) {
        assertEquals("失败必须保留既有有效映射", "5", map.lookup(DoubanMediaType.MOVIE, 1))
        assertEquals(1_690_000_000L, map.metadata()!!.builtAtSec)
    }

    @Test
    fun `https manifest with sibling default url and https redirect updates map`() {
        val dir = tempDir("map-updater-ok")
        try {
            val map = installValidOldMap(dir)
            val raw = lvdm(
                listOf(movieKey(100) to 100_000L, tvKey(100) to 200_000L),
                builtAtSec = 1_700_000_000L,
            )
            val gz = gzip(raw)
            val manifestUrl = "https://example.test/releases/manifest.json"
            val siblingUrl = "https://example.test/releases/douban_tmdb_map.bin.gz"
            val cdnUrl = "https://cdn.example.test/releases/douban_tmdb_map.bin.gz"
            val requester = FakeRequester().apply {
                route(
                    manifestUrl,
                    200,
                    manifestJson(raw, gz, recordCount = 2L, builtAtSec = 1_700_000_000L),
                )
                route(
                    siblingUrl,
                    302,
                    headers = mapOf("Location" to cdnUrl),
                )
                route(cdnUrl, 200, gz)
            }
            val updater = DoubanOfflineMapUpdater(
                offlineIdMap = map,
                tempDir = dir,
                manifestUrl = manifestUrl,
                httpRequester = requester,
            )

            val result = updater.update()
            assertTrue("期望 Success 实际 $result", result is DoubanOfflineMapUpdateResult.Success)
            val metadata = (result as DoubanOfflineMapUpdateResult.Success).metadata
            assertEquals(2L, metadata.recordCount)
            assertEquals(1_700_000_000L, metadata.builtAtSec)
            assertEquals(listOf(manifestUrl, siblingUrl, cdnUrl), requester.requested)
            assertEquals("100000", map.lookup(DoubanMediaType.MOVIE, 100))
            assertEquals("200000", map.lookup(DoubanMediaType.TV, 100))
            assertNoTmp(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `already up to date short-circuits before downloading gzip`() {
        val dir = tempDir("map-updater-uptodate")
        try {
            val raw = lvdm(listOf(movieKey(1) to 5L), builtAtSec = 1_700_000_000L)
            val gz = gzip(raw)
            val map = DoubanOfflineIdMap(File(dir, DoubanOfflineIdMap.FILE_NAME))
            val tmp = File(dir, "seed.bin").apply { writeBytes(raw) }
            assertTrue(map.replaceAtomically(tmp))
            val manifestUrl = "https://example.test/manifest.json"
            val requester = FakeRequester().apply {
                route(
                    manifestUrl,
                    200,
                    manifestJson(raw, gz, recordCount = 1L, builtAtSec = 1_700_000_000L),
                )
            }
            val result = DoubanOfflineMapUpdater(
                offlineIdMap = map,
                tempDir = dir,
                manifestUrl = manifestUrl,
                httpRequester = requester,
            ).update()
            assertTrue(result is DoubanOfflineMapUpdateResult.AlreadyUpToDate)
            assertEquals(listOf(manifestUrl), requester.requested)
            assertEquals("5", map.lookup(DoubanMediaType.MOVIE, 1))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `http manifest http download and https to http redirect are rejected`() {
        val dir = tempDir("map-updater-urls")
        try {
            val map = installValidOldMap(dir)
            val manifestUrl = "https://example.test/manifest.json"

            val httpManifest = DoubanOfflineMapUpdater(
                offlineIdMap = map,
                tempDir = dir,
                manifestUrl = "http://example.test/manifest.json",
                httpRequester = FakeRequester(),
            ).update()
            assertTrue(httpManifest is DoubanOfflineMapUpdateResult.Failure)
            assertEquals(
                DoubanOfflineMapFailureReason.INVALID_URL,
                (httpManifest as DoubanOfflineMapUpdateResult.Failure).reason,
            )
            assertOldMapIntact(map)

            val userinfo = DoubanOfflineMapUpdater(
                offlineIdMap = map,
                tempDir = dir,
                manifestUrl = "https://user:pass@example.test/manifest.json",
                httpRequester = FakeRequester(),
            ).update()
            assertEquals(
                DoubanOfflineMapFailureReason.INVALID_URL,
                (userinfo as DoubanOfflineMapUpdateResult.Failure).reason,
            )
            assertOldMapIntact(map)

            val redirectRequester = FakeRequester().apply {
                route(manifestUrl, 302, headers = mapOf("Location" to "http://cdn.example.test/m"))
            }
            val redirect = DoubanOfflineMapUpdater(
                offlineIdMap = map,
                tempDir = dir,
                manifestUrl = manifestUrl,
                httpRequester = redirectRequester,
            ).update()
            assertEquals(
                DoubanOfflineMapFailureReason.INVALID_URL,
                (redirect as DoubanOfflineMapUpdateResult.Failure).reason,
            )
            assertEquals(listOf(manifestUrl), redirectRequester.requested)
            assertOldMapIntact(map)

            val raw = lvdm(listOf(movieKey(1) to 9L), builtAtSec = 1_700_000_000L)
            val gz = gzip(raw)
            val httpDownload = FakeRequester().apply {
                route(
                    manifestUrl,
                    200,
                    manifestJson(
                        raw,
                        gz,
                        recordCount = 1L,
                        builtAtSec = 1_700_000_000L,
                        downloadUrl = "http://cdn.example.test/map.bin.gz",
                    ),
                )
            }
            val downloadResult = DoubanOfflineMapUpdater(
                offlineIdMap = map,
                tempDir = dir,
                manifestUrl = manifestUrl,
                httpRequester = httpDownload,
            ).update()
            assertEquals(
                DoubanOfflineMapFailureReason.INVALID_URL,
                (downloadResult as DoubanOfflineMapUpdateResult.Failure).reason,
            )
            assertEquals(listOf(manifestUrl), httpDownload.requested)
            assertOldMapIntact(map)
            assertNoTmp(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `checksum mismatch and bad lvdm header fail and keep old map`() {
        val dir = tempDir("map-updater-checksum")
        try {
            val map = installValidOldMap(dir)
            val raw = lvdm(listOf(movieKey(2) to 22L), builtAtSec = 1_700_000_000L)
            val gz = gzip(raw)
            val manifestUrl = "https://example.test/manifest.json"

            fun runWithManifest(
                manifest: ByteArray,
                downloadBody: ByteArray = gz,
            ): DoubanOfflineMapUpdateResult {
                val requester = FakeRequester().apply {
                    route(manifestUrl, 200, manifest)
                    route("https://example.test/douban_tmdb_map.bin.gz", 200, downloadBody)
                }
                return DoubanOfflineMapUpdater(
                    offlineIdMap = map,
                    tempDir = dir,
                    manifestUrl = manifestUrl,
                    httpRequester = requester,
                ).update()
            }

            val badGzipSha = runWithManifest(
                manifestJson(
                    raw,
                    gz,
                    recordCount = 1L,
                    builtAtSec = 1_700_000_000L,
                    gzipSha = "0".repeat(64),
                ),
            )
            assertEquals(
                DoubanOfflineMapFailureReason.CHECKSUM_MISMATCH,
                (badGzipSha as DoubanOfflineMapUpdateResult.Failure).reason,
            )
            assertOldMapIntact(map)
            assertNoTmp(dir)

            val badRawSha = runWithManifest(
                manifestJson(
                    raw,
                    gz,
                    recordCount = 1L,
                    builtAtSec = 1_700_000_000L,
                    rawSha = "f".repeat(64),
                ),
            )
            assertEquals(
                DoubanOfflineMapFailureReason.CHECKSUM_MISMATCH,
                (badRawSha as DoubanOfflineMapUpdateResult.Failure).reason,
            )
            assertOldMapIntact(map)
            assertNoTmp(dir)

            val badRaw = lvdm(
                listOf(movieKey(3) to 33L),
                builtAtSec = 1_700_000_000L,
                magic = 0x42414421,
            )
            val badGz = gzip(badRaw)
            val badHeader = runWithManifest(
                manifestJson(badRaw, badGz, recordCount = 1L, builtAtSec = 1_700_000_000L),
                downloadBody = badGz,
            )
            assertEquals(
                DoubanOfflineMapFailureReason.INVALID_MAP,
                (badHeader as DoubanOfflineMapUpdateResult.Failure).reason,
            )
            assertOldMapIntact(map)
            assertNoTmp(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `oversized gzip and decompression bomb are rejected without touching old map`() {
        val dir = tempDir("map-updater-bomb")
        try {
            val map = installValidOldMap(dir)
            val manifestUrl = "https://example.test/manifest.json"
            val downloadUrl = "https://example.test/douban_tmdb_map.bin.gz"
            val raw = lvdm(listOf(movieKey(4) to 44L), builtAtSec = 1_700_000_000L)
            val gz = gzip(raw)

            val hugeGz = ByteArray((DoubanOfflineMapUpdater.MAX_GZIP_BYTES + 1L).toInt())
            val hugeRequester = FakeRequester().apply {
                route(
                    manifestUrl,
                    200,
                    manifestJson(raw, gz, recordCount = 1L, builtAtSec = 1_700_000_000L),
                )
                route(downloadUrl, 200, hugeGz)
            }
            val oversized = DoubanOfflineMapUpdater(
                offlineIdMap = map,
                tempDir = dir,
                manifestUrl = manifestUrl,
                httpRequester = hugeRequester,
            ).update()
            assertEquals(
                DoubanOfflineMapFailureReason.TOO_LARGE,
                (oversized as DoubanOfflineMapUpdateResult.Failure).reason,
            )
            assertOldMapIntact(map)
            assertNoTmp(dir)

            val bombRaw = ByteArray((DoubanOfflineMapUpdater.MAX_RAW_BYTES + 1L).toInt())
            val bombGz = gzip(bombRaw)
            val bombRequester = FakeRequester().apply {
                route(
                    manifestUrl,
                    200,
                    manifestJson(
                        raw,
                        bombGz,
                        recordCount = 1L,
                        builtAtSec = 1_700_000_000L,
                        rawSha = "0".repeat(64),
                    ),
                )
                route(downloadUrl, 200, bombGz)
            }
            val bomb = DoubanOfflineMapUpdater(
                offlineIdMap = map,
                tempDir = dir,
                manifestUrl = manifestUrl,
                httpRequester = bombRequester,
            ).update()
            assertEquals(
                DoubanOfflineMapFailureReason.TOO_LARGE,
                (bomb as DoubanOfflineMapUpdateResult.Failure).reason,
            )
            assertOldMapIntact(map)
            assertNoTmp(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `invalid manifest fields are rejected`() {
        val dir = tempDir("map-updater-manifest")
        try {
            val map = installValidOldMap(dir)
            val raw = lvdm(listOf(movieKey(1) to 9L), builtAtSec = 1_700_000_000L)
            val gz = gzip(raw)
            val manifestUrl = "https://example.test/manifest.json"
            val variants = listOf(
                manifestJson(raw, gz, 1L, 1_700_000_000L, schemaVersion = 2),
                manifestJson(raw, gz, 1L, 1_700_000_000L, format = "BAD"),
                manifestJson(raw, gz, 0L, 1_700_000_000L),
                manifestJson(raw, gz, 1L, 1_700_000_000L, rawSha = "not-hex"),
                manifestJson(raw, gz, 1L, 1_700_000_000L, gzipSha = "a".repeat(63)),
                manifestJson(
                    raw,
                    gz,
                    1L,
                    1_700_000_000L,
                    rawSize = DoubanOfflineMapUpdater.MAX_RAW_BYTES + 1L,
                ),
                manifestJson(
                    raw,
                    gz,
                    1L,
                    1_700_000_000L,
                    gzipSize = DoubanOfflineMapUpdater.MAX_GZIP_BYTES + 1L,
                ),
            )
            variants.forEach { manifest ->
                val requester = FakeRequester().apply { route(manifestUrl, 200, manifest) }
                val result = DoubanOfflineMapUpdater(
                    offlineIdMap = map,
                    tempDir = dir,
                    manifestUrl = manifestUrl,
                    httpRequester = requester,
                ).update()
                assertTrue("非法 manifest 必须失败：$result", result is DoubanOfflineMapUpdateResult.Failure)
            }
            assertOldMapIntact(map)
            assertNoTmp(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
