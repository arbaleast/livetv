package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 已有渲染列表在首屏加载态下的保留边界（纯 JVM）。
 */
class VodCatalogRenderPolicyTest {

    @Test
    fun `first loading keeps already rendered works`() {
        assertTrue(
            VodCatalogRenderPolicy.shouldPreserveRenderedWorks(
                targetView = VodCatalogViewState.FIRST_LOADING,
                renderedWorkCount = 1,
            ),
        )
    }

    @Test
    fun `first loading without rendered works still shows loading`() {
        assertFalse(
            VodCatalogRenderPolicy.shouldPreserveRenderedWorks(
                targetView = VodCatalogViewState.FIRST_LOADING,
                renderedWorkCount = 0,
            ),
        )
    }

    @Test
    fun `non loading views never trigger preserve short circuit`() {
        val views = listOf(
            VodCatalogViewState.LIST,
            VodCatalogViewState.EMPTY,
            VodCatalogViewState.FIRST_PAGE_ERROR,
            VodCatalogViewState.PARTIAL_RETRY,
        )
        views.forEach { view ->
            assertFalse(
                "view=$view",
                VodCatalogRenderPolicy.shouldPreserveRenderedWorks(
                    targetView = view,
                    renderedWorkCount = 20,
                ),
            )
        }
    }
}
