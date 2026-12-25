package com.livetv.android.ui.shared.playerloading

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeScheduler : PlayerLoadingScheduler {
    var nowMs: Long = 0L
    private var nextId = 1L
    private val pending = mutableMapOf<Long, Pair<Long, () -> Unit>>()

    override fun nowMs(): Long = nowMs

    override fun postDelayed(delayMs: Long, action: () -> Unit): PlayerLoadingCancelToken {
        val id = nextId++
        pending[id] = nowMs + delayMs to action
        return PlayerLoadingCancelToken { pending.remove(id) }
    }

    fun advanceBy(deltaMs: Long) {
        val target = nowMs + deltaMs
        while (true) {
            val due = pending.entries
                .filter { it.value.first <= target }
                .minByOrNull { it.value.first } ?: break
            pending.remove(due.key)
            nowMs = due.value.first
            due.value.second()
        }
        nowMs = target
    }

    fun pendingCount(): Int = pending.size
}

class PlayerLoadingDebounceControllerTest {

    private fun create(): Pair<FakeScheduler, MutableList<PlayerLoadingRequest?>> {
        val scheduler = FakeScheduler()
        val renders = mutableListOf<PlayerLoadingRequest?>()
        return scheduler to renders
    }

    @Test
    fun initialLoadRendersImmediately() {
        val (scheduler, renders) = create()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val request = PlayerLoadingRequest(
            scene = PlayerLoadingState.INITIAL_LOAD,
            primaryText = "正在加载...",
        )

        controller.request(request)

        assertTrue(controller.isVisible)
        assertEquals(request, controller.currentRequest)
        assertEquals(listOf(request), renders)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun bufferingWaitsForConfirmationDelay() {
        val scheduler = FakeScheduler()
        val renders = mutableListOf<PlayerLoadingRequest?>()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val request = PlayerLoadingRequest(scene = PlayerLoadingState.BUFFERING)

        controller.request(request)
        assertTrue(renders.isEmpty())
        assertFalse(controller.isVisible)

        scheduler.advanceBy(PlayerLoadingDebounceController.DEFAULT_BUFFERING_DELAY_MS - 1L)
        assertTrue(renders.isEmpty())

        scheduler.advanceBy(1L)
        assertEquals(listOf(request), renders)
        assertTrue(controller.isVisible)
    }

    @Test
    fun clearBeforeBufferingDelayNeverShows() {
        val (scheduler, renders) = create()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )

        controller.request(PlayerLoadingRequest(scene = PlayerLoadingState.BUFFERING))
        scheduler.advanceBy(100L)
        controller.clear()
        scheduler.advanceBy(1000L)

        assertTrue(renders.isEmpty())
        assertFalse(controller.isVisible)
    }

    @Test
    fun backgroundLitWaitsForConfirmationDelay() {
        val scheduler = FakeScheduler()
        val renders = mutableListOf<PlayerLoadingRequest?>()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val request = PlayerLoadingRequest(
            scene = PlayerLoadingState.INITIAL_LOAD,
            backgroundLit = true,
        )

        controller.request(request)
        assertTrue(renders.isEmpty())
        scheduler.advanceBy(PlayerLoadingDebounceController.DEFAULT_BUFFERING_DELAY_MS - 1L)
        assertTrue(renders.isEmpty())
        scheduler.advanceBy(1L)
        assertEquals(listOf(request), renders)
    }

    @Test
    fun immediateOverridesConfirmationDelay() {
        val scheduler = FakeScheduler()
        val renders = mutableListOf<PlayerLoadingRequest?>()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val request = PlayerLoadingRequest(
            scene = PlayerLoadingState.BUFFERING,
            backgroundLit = true,
            immediate = true,
        )

        controller.request(request)
        assertEquals(listOf(request), renders)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun hideRespectsMinimumVisibleWindow() {
        val (scheduler, renders) = create()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val request = PlayerLoadingRequest(scene = PlayerLoadingState.INITIAL_LOAD)

        controller.request(request)
        scheduler.advanceBy(120L)
        controller.clear()

        assertTrue(controller.isVisible)
        assertEquals(listOf(request), renders)

        scheduler.advanceBy(PlayerLoadingDebounceController.DEFAULT_MIN_VISIBLE_MS - 120L - 1L)
        assertTrue(controller.isVisible)

        scheduler.advanceBy(1L)
        assertFalse(controller.isVisible)
        assertEquals(listOf<PlayerLoadingRequest?>(request, null), renders)
    }

    @Test
    fun newRequestDuringMinimumWindowCancelsPendingHide() {
        val (scheduler, renders) = create()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )
        val first = PlayerLoadingRequest(scene = PlayerLoadingState.INITIAL_LOAD, primaryText = "起播")
        val second = PlayerLoadingRequest(scene = PlayerLoadingState.RECONNECTING, primaryText = "重试")

        controller.request(first)
        scheduler.advanceBy(120L)
        controller.clear()
        scheduler.advanceBy(50L)
        controller.request(second)
        scheduler.advanceBy(1000L)

        assertTrue(controller.isVisible)
        assertEquals(second, controller.currentRequest)
        assertEquals(listOf(first, second), renders)
    }

    @Test
    fun cancelClearsPendingTasksAndUnmounts() {
        val (scheduler, renders) = create()
        val controller = PlayerLoadingDebounceController(
            scheduler = scheduler,
            onRender = { renders.add(it) },
        )

        controller.request(PlayerLoadingRequest(scene = PlayerLoadingState.BUFFERING))
        controller.cancel()
        scheduler.advanceBy(1000L)

        assertFalse(controller.isVisible)
        assertEquals(0, scheduler.pendingCount())
        assertEquals(listOf<PlayerLoadingRequest?>(null), renders)
        assertNull(controller.currentRequest)
    }

    @Test
    fun resolveTierByContainerSize() {
        assertEquals(LoadingVisualTier.PIP, resolveLoadingVisualTier(120f, 200f))
        assertEquals(LoadingVisualTier.COMPACT, resolveLoadingVisualTier(240f, 360f))
        assertEquals(LoadingVisualTier.FULL, resolveLoadingVisualTier(360f, 800f))
        assertEquals(LoadingVisualTier.PIP, resolveLoadingVisualTier(120f, 200f, LoadingVisualVariant.TV))
        assertEquals(LoadingVisualTier.FULL, resolveLoadingVisualTier(380f, 800f))
        assertEquals(LoadingVisualTier.TV, resolveLoadingVisualTier(420f, 1000f, LoadingVisualVariant.TV))
        assertEquals(LoadingVisualTier.TV, resolveLoadingVisualTier(380f, 600f, LoadingVisualVariant.TV))
    }

    @Test
    fun captionIsCenteredBelowMedallionInVerticalColumn() {
        val source = File("src/main/java/com/livetv/android/ui/shared/playerloading/WhaleLoadingView.kt")
            .readText(Charsets.UTF_8)
        val init = source.substringAfter("    init {").substringBefore("    /** 提交加载请求")
        assertTrue(init.contains("orientation = LinearLayout.VERTICAL"))
        assertTrue(init.contains("gravity = Gravity.CENTER_HORIZONTAL"))
        assertTrue(init.contains("addView(\n                medallion,"))
        assertTrue(init.contains("addView(\n                captionView,"))
        assertTrue(init.contains("LayoutParams(\n                ViewGroup.LayoutParams.WRAP_CONTENT,\n                ViewGroup.LayoutParams.WRAP_CONTENT,\n                Gravity.CENTER,\n            ),"))
        assertFalse(init.contains("Gravity.CENTER_HORIZONTAL,\n            ),"))
    }

    @Test
    fun animatedFactoryDecodesAlphaSequenceOnBackgroundThread() {
        val factory = File("src/main/java/com/livetv/android/ui/shared/playerloading/AnimatedLoadingDrawableFactory.kt")
            .readText(Charsets.UTF_8)
        assertTrue(factory.contains("WHALE_DRAWABLE_RES_ID = R.drawable.loading_whale_frames"))
        assertTrue(factory.contains("HOODIE_DRAWABLE_RES_ID = R.drawable.loading_hoodie_frames"))
        assertTrue(factory.contains("fun resIdFor(characterStyle: LoadingCharacterStyle): Int"))
        assertTrue(factory.contains("ContextCompat.getDrawable(appContext, resId) as? AnimationDrawable"))
        assertTrue(factory.contains("it.numberOfFrames > 0"))
        assertTrue(factory.contains("HandlerThread(\"whale-loading-decode\""))
        assertFalse("透明 PNG 序列帧不再走 GIF 调色板", factory.contains("ImageDecoder"))
        assertTrue(factory.contains("mainHandler.post { onDecoded(drawable) }"))
        assertFalse(factory.contains("translationY"))
    }

    @Test
    fun medallionHasTransparentRoundedClipWithoutShadowOrOutline() {
        val drawable = File("src/main/res/drawable/bg_player_loading_medallion.xml")
            .readText(Charsets.UTF_8)
        assertTrue(drawable.contains("@android:color/transparent"))
        assertTrue(drawable.contains("<corners android:radius=\"20dp\" />"))
        assertFalse("描边会在亮画面上形成轮廓", drawable.contains("<stroke"))
        val source = File("src/main/java/com/livetv/android/ui/shared/playerloading/WhaleLoadingView.kt")
            .readText(Charsets.UTF_8)
        assertFalse("elevation 阴影会透过透明动图形成黑影", source.contains("MEDALLION_ELEVATION_DP"))
        assertTrue(source.contains("medallion.elevation = 0f"))
        assertTrue(source.contains("clipToOutline = true"))
    }

    @Test
    fun captionOnlySubmitNeverResetsRunningDrawableAndStartIsMainThread() {
        val view = File("src/main/java/com/livetv/android/ui/shared/playerloading/WhaleLoadingView.kt")
            .readText(Charsets.UTF_8)
        val fastPath = view
            .substringAfter("if (activeKey == key &&")
            .substringBefore("        stopAnimation()")
        assertFalse("高频 submit 不得重新绑定或重置动图", fastPath.contains("setImageDrawable"))
        assertFalse("高频 submit 不得截断解码序号", fastPath.contains("decodeGeneration"))
        assertFalse("不得为动图附加额外位移动画", view.contains("translationY"))
        assertFalse("不得为动图附加 ValueAnimator / ObjectAnimator", view.contains("ObjectAnimator"))

        val decodeFailure = view.substringAfter("if (drawable == null) {").substringBefore("return@decodeAsync")
        assertTrue("解码失败清空 activeKey，允许后续 submit 重新解码", decodeFailure.contains("activeKey = null"))

        val bind = view.substringAfter("private fun bindAndStartDrawable(").substringBefore("    /** 停止帧播放")
        val setDrawable = bind.indexOf("whaleView.setImageDrawable(drawable)")
        val visible = bind.indexOf("whaleView.visibility = View.VISIBLE")
        val start = bind.indexOf("(drawable as? Animatable)?.start()")
        assertTrue("先 setImageDrawable 绑定 Callback，再VISIBLE，最后 start", setDrawable in 0 until visible && visible in (setDrawable + 1) until start)
        assertFalse("序列帧由 animation-list 驱动无限循环", bind.contains("AnimatedImageDrawable"))
        assertTrue(view.contains("Looper.myLooper() == Looper.getMainLooper()"))
    }

    @Test
    fun logsAreBottomLeftAndWhaleColumnIsCenteredAboveProgressBar() {
        val overlay = File("src/main/java/com/livetv/android/ui/shared/playerloading/UniversalPlayerLoadingOverlay.kt")
            .readText(Charsets.UTF_8)
        val whale = File("src/main/java/com/livetv/android/ui/shared/playerloading/WhaleLoadingView.kt")
            .readText(Charsets.UTF_8)
        val debugInit = overlay.substringAfter("debugLogsView = TextView(context).apply {")
            .substringBefore("addView(\n            whaleLoadingView")
        assertFalse("日志出口不得停留在左上角", debugInit.contains("Gravity.TOP"))
        val debugLp = overlay.substringAfter("addView(\n            debugLogsView,")
            .substringBefore("    /** 渲染一次加载请求")
        assertTrue("日志出口贴左下角", debugLp.contains("Gravity.BOTTOM or Gravity.START"))
        assertTrue("日志出口为进度条预留底部间距", debugLp.contains("bottomMargin = dp(92)"))
        assertTrue("动图列固定在进度条上方，与日志高度解耦",
            overlay.contains("bottomMarginPx = dp(92) + safeBottomPx,"))
        assertFalse("动图列不得读取日志高度", overlay.contains("debugLogsView.measuredHeight"))
        assertTrue("日志宽度避开居中动图列", overlay.contains("private fun syncLogMaxWidth()"))
        assertTrue("日志最多 6 行且省略超长文本", overlay.contains("maxLines = MAX_DEBUG_LOG_LINES") &&
            overlay.contains("ellipsize = TextUtils.TruncateAt.END"))
        assertTrue("动图列水平居中", overlay.contains("whaleLoadingView.setContentAnchor(\n            bottomMarginPx"))
        assertTrue(overlay.contains("fun setSafeAreaInsets(leftPx: Int, bottomPx: Int)"))
        assertTrue(whale.contains("fun setContentAnchor(bottomMarginPx: Int?)"))
        assertTrue("居中且贴底锚定", whale.contains("Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL"))
        assertFalse("动图列不得左对齐", whale.contains("Gravity.BOTTOM or Gravity.START"))
    }

    @Test
    fun bothLoadingPngSequencesHaveTrueAlphaAndNoBakedInBlackHalo() {
        listOf("loading_whale" to 324, "loading_hoodie" to 332).forEach { (prefix, expectedSize) ->
            verifyAlphaSequence(prefix, expectedSize)
        }
    }

    private fun verifyAlphaSequence(prefix: String, expectedSize: Int) {
        val anim = File("src/main/res/drawable/$prefix" + "_frames.xml").readText(Charsets.UTF_8)
        assertEquals(8, anim.split("<item ").size - 1)
        assertTrue(anim.contains("android:oneshot=\"false\""))
        assertTrue(anim.contains("android:duration=\"300\""))
        assertTrue(anim.contains("@drawable/${prefix}_frame_00"))
        assertTrue(anim.contains("@drawable/${prefix}_frame_07"))
        assertFalse("已移除遗留黑底 GIF", File("src/main/res/drawable-nodpi/loading_whale.gif").exists())
        assertFalse("真 Alpha 序列帧无需亮画面衬底", File("src/main/res/drawable/bg_player_loading_medallion_fallback.xml").exists())

        var maxOpaqueNearBlack = 0
        var minTransparent = Int.MAX_VALUE
        var featherPixels = 0
        for (i in 0 until 8) {
            val name = "${prefix}_frame_${i.toString().padStart(2, '0')}.png"
            val png = File("src/main/res/drawable-nodpi/$name").readBytes()
            assertEquals("PNG 签名", "89504E470D0A1A0A", png.copyOfRange(0, 8).joinToString("") { "%02X".format(it) })
            assertEquals("真 Alpha RGBA 色型", 6, png[25].toInt())
            val w = ((png[16].toInt() and 0xFF) shl 24) or ((png[17].toInt() and 0xFF) shl 16) or
                ((png[18].toInt() and 0xFF) shl 8) or (png[19].toInt() and 0xFF)
            val h = ((png[20].toInt() and 0xFF) shl 24) or ((png[21].toInt() and 0xFF) shl 16) or
                ((png[22].toInt() and 0xFF) shl 8) or (png[23].toInt() and 0xFF)
            assertEquals("方形画布避免 centerCrop 裁掉呆毛或脚部", expectedSize, w)
            assertEquals(expectedSize, h)
            var p = 8
            val idat = mutableListOf<ByteArray>()
            while (p < png.size) {
                val len = ((png[p].toInt() and 0xFF) shl 24) or ((png[p + 1].toInt() and 0xFF) shl 16) or
                    ((png[p + 2].toInt() and 0xFF) shl 8) or (png[p + 3].toInt() and 0xFF)
                if (png.copyOfRange(p + 4, p + 8).toString(Charsets.US_ASCII) == "IDAT") {
                    idat += png.copyOfRange(p + 8, p + 8 + len)
                }
                p += 12 + len
            }
            val raw = java.util.zip.InflaterInputStream(idat.fold(ByteArray(0)) { acc, part -> acc + part }.inputStream()).readBytes()
            var dark = 0
            var transparent = 0
            var feather = 0
            for (y in 0 until h) {
                val rowStart = y * (1 + w * 4) + 1
                assertEquals("PNG 行过滤类型 0", 0, raw[rowStart - 1].toInt())
                for (x in 0 until w) {
                    val o = rowStart + x * 4
                    val a = raw[o + 3].toInt() and 0xFF
                    if (a == 0) transparent++
                    else if (a < 255) feather++
                    if (a == 255 && maxOf(raw[o].toInt() and 0xFF, raw[o + 1].toInt() and 0xFF, raw[o + 2].toInt() and 0xFF) <= 20) dark++
                }
            }
            maxOpaqueNearBlack = maxOf(maxOpaqueNearBlack, dark)
            minTransparent = minOf(minTransparent, transparent)
            featherPixels += feather
        }
        assertTrue("角色内部深色描边保留，但不应残留成片黑底", maxOpaqueNearBlack <= 200)
        assertTrue("每帧大面积背景真正透明", minTransparent > 20000)
        assertTrue("边缘自带平滑 Alpha 羽化而非二值黑阈值", featherPixels > 10000)
    }

    @Test
    fun loadingCharacterStyleHasTwoPersistentOptionsWithMaidDefault() {
        val state = File("src/main/java/com/livetv/android/ui/shared/playerloading/PlayerLoadingState.kt")
            .readText(Charsets.UTF_8)
        assertTrue(state.contains("MAID(\"maid\")"))
        assertTrue(state.contains("HOODIE(\"hoodie\")"))
        assertTrue(state.contains("entries.firstOrNull { it.storageValue == value } ?: MAID"))
        val prefs = File("src/main/java/com/livetv/android/ui/shared/PlayerUiPreferences.kt")
            .readText(Charsets.UTF_8)
        assertTrue(prefs.contains("KEY_LOADING_CHARACTER_STYLE = \"loading_character_style\""))
        assertTrue(prefs.contains("backend.getString(KEY_LOADING_CHARACTER_STYLE, \"maid\") ?: \"maid\""))
        val dialog = File("src/main/java/com/livetv/android/ui/vod/VodMetadataSettingsDialog.kt")
            .readText(Charsets.UTF_8)
        assertTrue(dialog.contains("PlayerUiPreferences.setLoadingCharacterStyle(context, style)"))
        assertTrue(dialog.contains("R.string.loading_style_maid"))
        assertTrue(dialog.contains("R.string.loading_style_hoodie"))
    }
}
