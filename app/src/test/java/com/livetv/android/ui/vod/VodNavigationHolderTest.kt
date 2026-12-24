package com.livetv.android.ui.vod

import com.livetv.android.domain.vod.VodWorkSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class VodNavigationHolderTest {

    private fun sampleWork(id: String) = VodWorkSummary(
        siteKey = "tmdb",
        workId = id,
        categoryId = "tv",
        title = "测试剧集-$id",
        posterUrl = "",
        detailPageUrl = "",
        year = 2021,
    )

    @Test
    fun `peekPlayer survives configuration change recreation until releasePlayer is called`() {
        val token = VodNavigationHolder.storePlayer(
            work = sampleWork("s33"),
            ordered = emptyList(),
            selectedRef = null,
            seasonNumber = 33,
            seasonAirYear = 2021,
        )

        val firstRead = VodNavigationHolder.peekPlayer(token)
        val recreatedRead = VodNavigationHolder.peekPlayer(token)

        assertNotNull(firstRead)
        assertNotNull(recreatedRead)
        assertEquals(33, recreatedRead?.seasonNumber)
        assertEquals(2021, recreatedRead?.seasonAirYear)

        VodNavigationHolder.releasePlayer(token)
        assertNull(VodNavigationHolder.peekPlayer(token))
    }

    @Test
    fun `storePlayer evicts oldest tokens when exceeding capacity limit`() {
        val tokens = (1..20).map { idx ->
            VodNavigationHolder.storePlayer(
                work = sampleWork("cap-$idx"),
                ordered = emptyList(),
                selectedRef = null,
            )
        }

        assertNull(VodNavigationHolder.peekPlayer(tokens.first()))
        assertNotNull(VodNavigationHolder.peekPlayer(tokens.last()))
        tokens.forEach { VodNavigationHolder.releasePlayer(it) }
    }
}
