package com.livetv.android.data.vod

import com.livetv.android.domain.vod.VodWorkSummary
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** L1 兜底快照存储：命中、过期、损坏自清、站点分类隔离与内容边界。纯 JVM，合成数据。 */
class VodCatalogSnapshotStoreTest {

    private lateinit var dir: File
    private var now = 5_000_000L

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("vod-snap-test").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun store(ttl: Long = 1_800_000) = VodCatalogSnapshotStore(File(dir, "s"), ttl) { now }

    private fun work(id: String, title: String = "T$id") = VodWorkSummary(
        siteKey = "site", workId = id, categoryId = "tv", title = title,
        posterUrl = "https://img.example.test/$id.jpg",
        detailPageUrl = "https://www.example.test/detail/$id.html",
        badgeText = "全24集", subtitle = "大陆 · 2026", year = 2026,
    )

    @Test
    fun `round trip keeps lightweight fields including tabs and newlines`() {
        val s = store()
        val works = listOf(work("1", "a\tb\nc\\d"), work("2"))
        assertTrue(s.save("site", "tv", 1, works, hasMore = true))
        val loaded = s.load("site", "tv")
        assertNotNull(loaded)
        assertEquals(works, loaded!!.works)
        assertEquals(1, loaded.page)
        assertTrue(loaded.hasMore)
        assertEquals(now, loaded.savedAtMs)
    }

    @Test
    fun `expired snapshot is deleted and returns null`() {
        val s = store(ttl = 1_000)
        s.save("site", "tv", 1, listOf(work("1")), true)
        now += 1_001
        assertNull(s.load("site", "tv"))
        assertTrue(File(dir, "s").listFiles()!!.isEmpty())
    }

    @Test
    fun `corrupt or truncated file self cleans and degrades to null`() {
        val s = store()
        s.save("site", "tv", 1, listOf(work("1")), true)
        val file = File(dir, "s").listFiles()!!.single()
        file.writeText("VODSNAP1\nbroken line without enough fields\n")
        assertNull(s.load("site", "tv"))
        assertFalse(file.exists())
        File(dir, "s").mkdirs()
        s.save("site", "tv", 1, listOf(work("1")), true)
        val f2 = File(dir, "s").listFiles()!!.single()
        f2.writeText("OTHERVERSION\nx\ny\n")
        assertNull(s.load("site", "tv"))
    }

    @Test
    fun `categories and sites do not overwrite each other`() {
        val s = store()
        s.save("site", "tv", 1, listOf(work("1")), true)
        s.save("site", "movie", 1, listOf(work("9")), false)
        s.save("other", "tv", 1, listOf(work("7")), true)
        assertEquals("1", s.load("site", "tv")!!.works.single().workId)
        assertEquals("9", s.load("site", "movie")!!.works.single().workId)
        assertEquals("7", s.load("other", "tv")!!.works.single().workId)
    }

    @Test
    fun `only first page with works is stored`() {
        val s = store()
        assertFalse(s.save("site", "tv", 2, listOf(work("1")), true))
        assertFalse(s.save("site", "tv", 1, emptyList(), true))
        assertNull(s.load("site", "tv"))
    }

    @Test
    fun `snapshot file holds only summary fields and no stream or html`() {
        val s = store()
        s.save("site", "tv", 1, listOf(work("1")), true)
        val text = File(dir, "s").listFiles()!!.single().readText()
        assertFalse(text.contains("m3u8"))
        assertFalse(text.contains("<html", ignoreCase = true))
        assertTrue(text.lines().first() == "VODSNAP2")
    }

    @Test
    fun `old schema header is rejected and file deleted without migration`() {
        val s = store()
        assertTrue(s.save("site", "tv", 1, listOf(work("1")), true))
        val file = File(dir, "s").listFiles()!!.single()
        file.writeText(file.readText().replace("VODSNAP2", "VODSNAP1"))
        assertNull(s.load("site", "tv"))
        assertFalse(file.exists())
    }

    @Test
    fun `opaque page cursor round trips and non first cursor is refused`() {
        val s = store()
        assertTrue(s.save("site", "tv", null, listOf(work("1")), true))
        val first = s.load("site", "tv")!!
        assertNull(first.pageCursor)
        assertEquals(1, first.page) // 页码视图由首页游标折算

        s.remove("site", "tv")
        assertTrue(s.save("site", "tv", "1", listOf(work("2")), false))
        assertEquals("1", s.load("site", "tv")!!.pageCursor)
        assertFalse(s.load("site", "tv")!!.hasMore)

        assertFalse(s.save("site", "tv", "2", listOf(work("3")), true))
        assertEquals("1", s.load("site", "tv")!!.pageCursor)
    }
}
