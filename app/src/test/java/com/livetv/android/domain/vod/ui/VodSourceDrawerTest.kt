package com.livetv.android.domain.vod.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VodSourceDrawerTest {

    private fun sampleItems(): List<VodSourceDrawerItem> = listOf(
        VodSourceDrawerItem("k1", "优选", "高清", isCurrent = false, isFailed = false),
        VodSourceDrawerItem("k2", "稀饭", "优质", isCurrent = true, isFailed = false),
        VodSourceDrawerItem("k3", "稀饭", "极速", isCurrent = false, isFailed = true),
    )

    @Test
    fun `filterSegmentLabels omits All and shows distinct source groups even for single source`() {
        val labels = VodSourceDrawerPolicy.filterSegmentLabels(sampleItems())
        assertEquals(listOf("优选", "稀饭"), labels)
        assertFalse(labels.contains("全部"))

        val singleSource = listOf(
            VodSourceDrawerItem("k1", "稀饭", "优质", isCurrent = true, isFailed = false),
            VodSourceDrawerItem("k2", "稀饭", "极速", isCurrent = false, isFailed = false),
        )
        assertEquals(listOf("稀饭"), VodSourceDrawerPolicy.filterSegmentLabels(singleSource))
    }

    @Test
    fun `defaultSelectedGroupIndex selects active playing source group and preserves selection when new source arrives`() {
        val items = sampleItems()
        assertEquals(1, VodSourceDrawerPolicy.defaultSelectedGroupIndex(items))

        val noCurrent = items.map { it.copy(isCurrent = false) }
        assertEquals(0, VodSourceDrawerPolicy.defaultSelectedGroupIndex(noCurrent))

        // 模拟渐进检索追加新片源，按选中标签名查找仍停留在原片源
        val userSelectedLabel = "优选"
        val expanded = items + VodSourceDrawerItem("k4", "星帆", "云播", isCurrent = false, isFailed = false)
        val expandedLabels = VodSourceDrawerPolicy.filterSegmentLabels(expanded)
        assertEquals(listOf("优选", "稀饭", "星帆"), expandedLabels)
        assertEquals(0, expandedLabels.indexOf(userSelectedLabel))
    }

    @Test
    fun `filterItems filters strictly by selected source group index`() {
        val items = sampleItems()
        assertEquals(listOf("k1"), VodSourceDrawerPolicy.filterItems(items, 0).map { it.candidateKey })
        assertEquals(listOf("k2", "k3"), VodSourceDrawerPolicy.filterItems(items, 1).map { it.candidateKey })
    }

    @Test
    fun `formatRowTitle displays clean line name without repeating source group prefix`() {
        val item = VodSourceDrawerItem("k1", "稀饭", "优质", isCurrent = false, isFailed = false)
        assertEquals("优质", VodSourceDrawerPolicy.formatRowTitle(item))
        assertEquals("优质", VodSourceDrawerPolicy.formatRowTitle(item, showingAllGroups = false))
    }

    @Test
    fun `normalizeSourceGroupLabel strips redundant 线路 suffix`() {
        assertEquals("星帆", VodSourceDrawerPolicy.normalizeSourceGroupLabel("星帆线路"))
        assertEquals("稀饭", VodSourceDrawerPolicy.normalizeSourceGroupLabel("稀饭线路"))
        assertEquals("优选", VodSourceDrawerPolicy.normalizeSourceGroupLabel("优选线路"))
        assertEquals("高速", VodSourceDrawerPolicy.normalizeSourceGroupLabel("高速线路"))
        assertEquals("线路", VodSourceDrawerPolicy.normalizeSourceGroupLabel("线路"))
        assertEquals("播放源", VodSourceDrawerPolicy.normalizeSourceGroupLabel("   "))
    }

    @Test
    fun `sanitizeLineDisplayName maps xlm3u8 dyttm3u8 and ascii codes to neutral Chinese labels`() {
        assertEquals(
            "线路 1",
            VodSourceDrawerPolicy.sanitizeLineDisplayName("星帆线路 · xlm3u8", "星帆", fallbackIndex = 1),
        )
        assertEquals(
            "线路 2",
            VodSourceDrawerPolicy.sanitizeLineDisplayName("dyttm3u8", "优选", fallbackIndex = 2),
        )
        assertEquals(
            "线路 1",
            VodSourceDrawerPolicy.sanitizeLineDisplayName("bfzy_hd-01", "高速", fallbackIndex = 1),
        )
        assertEquals(
            "优质",
            VodSourceDrawerPolicy.sanitizeLineDisplayName("稀饭线路 · 优质", "稀饭", fallbackIndex = 1),
        )
        assertEquals(
            "云播",
            VodSourceDrawerPolicy.sanitizeLineDisplayName("星帆 · 云播", "星帆", fallbackIndex = 1),
        )
    }

    @Test
    fun `USER_SWITCH failover formats gentle switching text without error phrasing`() {
        val text = VodStartupDiagnosticFormatter.formatUserStatus(
            VodStartupEvent.FailoverTriggered(
                generation = 1L,
                reasonCode = "USER_SWITCH",
                nextSourceLabel = "稀饭线路",
                attemptId = 2,
            ),
        )!!
        assertEquals("正在切换至 稀饭线路…", text)
        assertFalse(text.contains("波动"))
        assertFalse(text.contains("失败"))
    }
}
