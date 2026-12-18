package com.livetv.android.util

import com.livetv.android.util.TvUpdateButton.IGNORE
import com.livetv.android.util.TvUpdateButton.LATER
import com.livetv.android.util.TvUpdateButton.PRIMARY
import com.livetv.android.util.TvUpdateFocusPolicy.Neighbors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TvUpdateFocusPolicy] 的纯 JVM 测试：可见/可聚焦按钮改变后焦点链路保持显式、封闭且不残留。
 */
class TvUpdateFocusPolicyTest {

    @Test
    fun `all buttons visible forms closed chain across ignore later primary`() {
        val order = TvUpdateFocusPolicy.focusOrder(ignoreFocusable = true, primaryFocusable = true)
        assertEquals(listOf(IGNORE, LATER, PRIMARY), order)
        val links = TvUpdateFocusPolicy.horizontalNeighbors(order)
        assertEquals(Neighbors(IGNORE, LATER), links[IGNORE])
        assertEquals(Neighbors(IGNORE, PRIMARY), links[LATER])
        assertEquals(Neighbors(LATER, PRIMARY), links[PRIMARY])
    }

    @Test
    fun `force update locks left boundary on later and reaches primary from later`() {
        val order = TvUpdateFocusPolicy.focusOrder(ignoreFocusable = false, primaryFocusable = true)
        assertEquals(listOf(LATER, PRIMARY), order)
        val links = TvUpdateFocusPolicy.horizontalNeighbors(order)
        assertEquals(Neighbors(LATER, PRIMARY), links[LATER])
        assertEquals(Neighbors(LATER, PRIMARY), links[PRIMARY])
    }

    @Test
    fun `downloading non force leaves only cancel button self locked`() {
        val order = TvUpdateFocusPolicy.focusOrder(ignoreFocusable = false, primaryFocusable = false)
        assertEquals(listOf(LATER), order)
        val links = TvUpdateFocusPolicy.horizontalNeighbors(order)
        assertEquals(Neighbors(LATER, LATER), links[LATER])
    }

    @Test
    fun `failed non force restores right link from cancel to retry`() {
        val order = TvUpdateFocusPolicy.focusOrder(ignoreFocusable = false, primaryFocusable = true)
        val links = TvUpdateFocusPolicy.horizontalNeighbors(order)
        assertEquals(PRIMARY, links[LATER]?.right)
        assertEquals(LATER, links[PRIMARY]?.left)
    }

    @Test
    fun `empty order has no neighbors`() {
        assertTrue(TvUpdateFocusPolicy.horizontalNeighbors(emptyList()).isEmpty())
    }
}
