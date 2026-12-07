package com.livetv.android.ui.mobile

import com.livetv.android.domain.model.Channel
import com.livetv.android.domain.model.ChannelCategory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class LoadingCopyJsonParserAndRendererTest {

    private val fallbackSwitch = listOf("默认切台1", "默认切台2", "默认切台3")
    private val fallbackCold = listOf("默认冷启1", "默认冷启2")

    @Test
    fun `parse valid complete json and clean invalid tip entries`() {
        val raw = """
            {
              "schemaVersion": 1,
              "minAppVersionCode": 1,
              "ttlSeconds": 3600,
              "tips": {
                "switch": [
                  "  正常文案 {channel}  ",
                  "",
                  "   ",
                  "包含换行\n的非法文案",
                  "包含回车\r的非法文案",
                  "这是一条超过三十二个字符限制的超长测试文案用来验证清洗拦截逻辑是否生效",
                  "恰好三十二个字符的合法测试文案12345678901234567"
                ],
                "cold": ["冷启欢迎"],
                "crossEngine": ["跨源切换 {channel}"],
                "rapidSwitch": ["快速切台 {channel}"],
                "reconnect": ["慢网重连中"],
                "byCategory": {
                  "cctv": ["央视专属"],
                  "satellite": ["卫视专属"]
                },
                "byTimeSlot": {
                  "morning": ["早安 {channel}"],
                  "lateNight": ["深夜护眼"]
                }
              },
              "seasonal": [
                {
                  "id": "ny",
                  "start": "2026-01-01",
                  "end": "2026-01-03",
                  "tips": ["新年快乐 {channel}"]
                }
              ]
            }
        """.trimIndent()

        val config = LoadingCopyJsonParser.parse(raw, currentAppVersionCode = 1)
        assertNotNull(config)
        config!!
        assertEquals(1, config.schemaVersion)
        assertEquals(3600L, config.ttlSeconds)
        assertEquals(
            listOf("正常文案 {channel}", "恰好三十二个字符的合法测试文案12345678901234567"),
            config.tips.switch,
        )
        assertEquals(listOf("冷启欢迎"), config.tips.cold)
        assertEquals(1, config.seasonal.size)
        assertEquals(LocalDate.of(2026, 1, 1), config.seasonal[0].startDate)
    }

    @Test
    fun `reject unsupported schemaVersion, higher minAppVersionCode, and malformed json`() {
        assertNull(LoadingCopyJsonParser.parse("{bad json", 1))
        assertNull(
            LoadingCopyJsonParser.parse(
                """{"schemaVersion":2,"tips":{"switch":["hi"]}}""",
                currentAppVersionCode = 10,
            ),
        )
        assertNull(
            LoadingCopyJsonParser.parse(
                """{"schemaVersion":1,"minAppVersionCode":99,"tips":{"switch":["hi"]}}""",
                currentAppVersionCode = 1,
            ),
        )
    }

    @Test
    fun `category resolver maps cctv, satellite, and other properly`() {
        val categories = listOf(
            ChannelCategory(
                id = "cctv:live",
                name = "央视",
                channels = listOf(Channel(id = "cctv:cctv1", name = "CCTV-1 综合", description = "")),
            ),
            ChannelCategory(
                id = "mgtv:live",
                name = "湖南频道",
                channels = listOf(Channel(id = "mgtv:101", name = "湖南卫视", description = "")),
            ),
            ChannelCategory(
                id = "custom:other",
                name = "本地测试",
                channels = listOf(Channel(id = "custom:99", name = "都市频道", description = "")),
            ),
        )

        assertEquals(
            LoadingCategoryKey.CCTV,
            LoadingCategoryResolver.resolve("cctv:cctv1", "CCTV-1 综合", categories),
        )
        assertEquals(
            LoadingCategoryKey.SATELLITE,
            LoadingCategoryResolver.resolve("mgtv:101", "湖南卫视", categories),
        )
        assertEquals(
            LoadingCategoryKey.OTHER,
            LoadingCategoryResolver.resolve("custom:99", "都市频道", categories),
        )
    }

    @Test
    fun `renderer applies placeholders safely and skips missing context fields`() {
        val raw = """
            {
              "schemaVersion": 1,
              "tips": {
                "switch": [
                  "正在接通 {channel}",
                  "{category}信号加速中",
                  "正在播出 {nowPlaying}",
                  "通用兜底"
                ]
              }
            }
        """.trimIndent()
        val config = LoadingCopyJsonParser.parse(raw, 1)!!

        val cctvCandidates = LoadingTipRenderer.buildCandidates(
            config = config,
            context = LoadingTipContext(
                scene = MobileLoadingScene.SCENE_B_CCTV_SWITCH,
                channelName = "CCTV-1",
                categoryKey = LoadingCategoryKey.CCTV,
                nowPlaying = null,
            ),
            fallbackSwitchTips = fallbackSwitch,
            fallbackColdTips = fallbackCold,
            now = LocalDateTime.of(2026, 5, 1, 14, 0),
        )
        assertTrue(cctvCandidates.contains("正在接通 CCTV-1"))
        assertTrue(cctvCandidates.contains("央视信号加速中"))
        assertFalse(cctvCandidates.any { it.contains("{nowPlaying}") })
        assertTrue(cctvCandidates.contains("通用兜底"))

        val otherCandidates = LoadingTipRenderer.buildCandidates(
            config = config,
            context = LoadingTipContext(
                scene = MobileLoadingScene.SCENE_A_MGTV_SWITCH,
                channelName = "都市台",
                categoryKey = LoadingCategoryKey.OTHER,
            ),
            fallbackSwitchTips = fallbackSwitch,
            fallbackColdTips = fallbackCold,
            now = LocalDateTime.of(2026, 5, 1, 14, 0),
        )
        assertFalse(otherCandidates.any { it.contains("{category}") || it.contains("央视") || it.contains("卫视") })
    }

    @Test
    fun `renderer respects seasonal, timeSlot, rapidSwitch, crossEngine, reconnect and fallback`() {
        val raw = """
            {
              "schemaVersion": 1,
              "tips": {
                "switch": ["常规切台"],
                "crossEngine": ["跨源切换"],
                "rapidSwitch": ["快速连切"],
                "reconnect": ["慢网重连"],
                "byTimeSlot": {
                  "morning": ["早间问候"],
                  "lateNight": ["深夜问候"]
                }
              },
              "seasonal": [
                {"id": "s1", "start": "2026-01-01", "end": "2026-01-03", "tips": ["节日限定"]},
                {"id": "s2", "start": "2025-01-01", "end": "2025-01-02", "tips": ["过期节日"]}
              ]
            }
        """.trimIndent()
        val config = LoadingCopyJsonParser.parse(raw, 1)!!

        val morningCtx = LoadingTipContext(
            scene = MobileLoadingScene.SCENE_C_CROSS_ENGINE_TO_CCTV,
            channelName = "CCTV-5",
            isCrossEngine = true,
            isRapidSwitch = true,
            isReconnecting = true,
        )
        val candidates = LoadingTipRenderer.buildCandidates(
            config = config,
            context = morningCtx,
            fallbackSwitchTips = fallbackSwitch,
            fallbackColdTips = fallbackCold,
            now = LocalDateTime.of(2026, 1, 2, 8, 30),
        )
        assertTrue(candidates.contains("节日限定"))
        assertFalse(candidates.contains("过期节日"))
        assertTrue(candidates.contains("早间问候"))
        assertFalse(candidates.contains("深夜问候"))
        assertTrue(candidates.contains("跨源切换"))
        assertTrue(candidates.contains("快速连切"))
        assertTrue(candidates.contains("慢网重连"))

        // 当远程所有模板都因占位符缺失被过滤时，无缝回退内置兜底池
        val onlyChannelRaw = """{"schemaVersion":1,"tips":{"switch":["仅 {channel}"]}}"""
        val onlyChannelCfg = LoadingCopyJsonParser.parse(onlyChannelRaw, 1)!!
        val emptyCtxCandidates = LoadingTipRenderer.buildCandidates(
            config = onlyChannelCfg,
            context = LoadingTipContext(scene = MobileLoadingScene.SCENE_A_MGTV_SWITCH, channelName = ""),
            fallbackSwitchTips = fallbackSwitch,
            fallbackColdTips = fallbackCold,
        )
        assertEquals(fallbackSwitch, emptyCtxCandidates)
    }

    @Test
    fun `pickNextTip avoids repeating last 5 shown tips`() {
        val candidates = listOf("A", "B", "C", "D", "E", "F")
        val recent = listOf("A", "B", "C", "D", "E")
        val picked = LoadingTipRenderer.pickNextTip(candidates, recent) { 0 }
        assertEquals("F", picked)
    }
}
