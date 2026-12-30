package com.livetv.android.util

import com.livetv.android.util.TvUpdateButton.IGNORE
import com.livetv.android.util.TvUpdateButton.LATER
import com.livetv.android.util.TvUpdateButton.PRIMARY
import com.livetv.android.util.TvUpdateFocusPolicy.Neighbors
import com.livetv.android.util.TvUpdateFocusPolicy.VerticalNeighbors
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

    @Test
    fun `vertical chain walks ignore later primary and locks both boundaries`() {
        val order = TvUpdateFocusPolicy.focusOrder(ignoreFocusable = true, primaryFocusable = true)
        val links = TvUpdateFocusPolicy.verticalNeighbors(order)
        assertEquals(VerticalNeighbors(IGNORE, LATER), links[IGNORE])
        assertEquals(VerticalNeighbors(IGNORE, PRIMARY), links[LATER])
        assertEquals(VerticalNeighbors(LATER, PRIMARY), links[PRIMARY])
        assertEquals(PRIMARY, TvUpdateFocusPolicy.preferredEntry(order))
    }

    @Test
    fun `force update keeps later and primary reachable and hides ignore`() {
        val order = TvUpdateFocusPolicy.focusOrder(ignoreFocusable = false, primaryFocusable = true)
        val links = TvUpdateFocusPolicy.verticalNeighbors(order)
        assertEquals(VerticalNeighbors(LATER, PRIMARY), links[LATER])
        assertEquals(VerticalNeighbors(LATER, PRIMARY), links[PRIMARY])
        assertEquals(PRIMARY, TvUpdateFocusPolicy.preferredEntry(order))
    }

    @Test
    fun `downloading and signature states fall back to the only visible later action`() {
        val order = TvUpdateFocusPolicy.focusOrder(
            ignoreFocusable = false,
            primaryFocusable = false,
            laterFocusable = true,
        )
        assertEquals(listOf(LATER), order)
        val links = TvUpdateFocusPolicy.verticalNeighbors(order)
        assertEquals(VerticalNeighbors(LATER, LATER), links[LATER])
        assertEquals(LATER, TvUpdateFocusPolicy.preferredEntry(order))
    }

    @Test
    fun `cached ready failure and signature states always leave a preferred left entry`() {
        val cachedReady = TvUpdateFocusPolicy.focusOrder(
            ignoreFocusable = true,
            primaryFocusable = true,
            laterFocusable = true,
        )
        val failure = TvUpdateFocusPolicy.focusOrder(
            ignoreFocusable = false,
            primaryFocusable = true,
            laterFocusable = true,
        )
        val signature = TvUpdateFocusPolicy.focusOrder(
            ignoreFocusable = false,
            primaryFocusable = false,
            laterFocusable = true,
        )
        assertEquals(PRIMARY, TvUpdateFocusPolicy.preferredEntry(cachedReady))
        assertEquals(PRIMARY, TvUpdateFocusPolicy.preferredEntry(failure))
        assertEquals(LATER, TvUpdateFocusPolicy.preferredEntry(signature))
    }

    @Test
    fun `right column return target is absent only when no left action is focusable`() {
        assertTrue(TvUpdateFocusPolicy.preferredEntry(emptyList()) == null)
        assertEquals(LATER, TvUpdateFocusPolicy.preferredEntry(listOf(LATER)))
    }
}
