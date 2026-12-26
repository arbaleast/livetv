package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * resume / 面板切回可见时的恢复决策与不可见短路（纯 JVM）。
 */
class VodCatalogResumePolicyTest {

    @Test
    fun `expired memory on visible resume returns load`() {
        assertEquals(
            VodCatalogActivationPolicy.Action.LOAD,
            VodCatalogActivationPolicy.decideResume(
                panelActive = true,
                inFlight = false,
                memoryFresh = false,
            ),
        )
    }

    @Test
    fun `inactive panel never loads even when memory expired`() {
        assertEquals(
            VodCatalogActivationPolicy.Action.NO_OP_INACTIVE,
            VodCatalogActivationPolicy.decideResume(
                panelActive = false,
                inFlight = false,
                memoryFresh = false,
            ),
        )
    }

    @Test
    fun `inactive panel short circuits before in-flight and fresh checks`() {
        assertEquals(
            VodCatalogActivationPolicy.Action.NO_OP_INACTIVE,
            VodCatalogActivationPolicy.decideResume(
                panelActive = false,
                inFlight = true,
                memoryFresh = true,
            ),
        )
    }

    @Test
    fun `fresh memory on visible resume reuses memory without reload`() {
        assertEquals(
            VodCatalogActivationPolicy.Action.USE_MEMORY,
            VodCatalogActivationPolicy.decideResume(
                panelActive = true,
                inFlight = false,
                memoryFresh = true,
            ),
        )
    }

    @Test
    fun `in-flight request on visible resume is no-op`() {
        assertEquals(
            VodCatalogActivationPolicy.Action.NO_OP_IN_FLIGHT,
            VodCatalogActivationPolicy.decideResume(
                panelActive = true,
                inFlight = true,
                memoryFresh = false,
            ),
        )
    }
}
