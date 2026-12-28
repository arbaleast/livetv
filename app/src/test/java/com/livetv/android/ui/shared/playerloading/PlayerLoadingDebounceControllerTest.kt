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
    fun animatedFactoryDecodesBothCharacterRigsOnBackgroundThread() {
        val factory = File("src/main/java/com/livetv/android/ui/shared/playerloading/AnimatedLoadingDrawableFactory.kt")
            .readText(Charsets.UTF_8)
        assertTrue(factory.contains("HOODIE_RIG_DRAWABLE_RES_IDS: IntArray = intArrayOf("))
        assertTrue(factory.contains("MAID_RIG_DRAWABLE_RES_IDS: IntArray = intArrayOf("))
        assertTrue(factory.contains("fun rigResIdsFor(characterStyle: LoadingCharacterStyle): IntArray"))
        assertTrue(factory.contains("LoadingCharacterStyle.MAID -> MAID_RIG_DRAWABLE_RES_IDS"))
        assertTrue(factory.contains("LoadingCharacterStyle.HOODIE -> HOODIE_RIG_DRAWABLE_RES_IDS"))
        assertFalse(factory.contains("AnimationDrawable"))
        assertFalse(factory.contains("ContextCompat"))
        assertFalse(factory.contains("fun decodeAsync("))
        assertFalse(factory.contains("loading_hoodie"))
        assertFalse(factory.contains("loading_whale_frames"))
        assertTrue(factory.contains("R.drawable.whale_rig_base"))
        assertTrue(factory.contains("R.drawable.whale_rig_expr_happy"))
        assertTrue(factory.contains("R.drawable.whale_rig_expr_eat"))
        assertTrue(factory.contains("R.drawable.whale_rig_expr_chew"))
        assertTrue(factory.contains("R.drawable.whale_rig_expr_blink"))
        assertTrue(factory.contains("WhaleRigSpec.armSpec(ArmSlot.REST).resId"))
        assertTrue(factory.contains("WhaleRigSpec.armSpec(ArmSlot.DIP).resId"))
        assertTrue(factory.contains("WhaleRigSpec.armSpec(ArmSlot.EAT).resId"))
        assertFalse(factory.contains("WhaleRigSpec.ARM_SPEC"))
        assertTrue(factory.contains("R.drawable.whale_rig_rice"))
        assertTrue(factory.contains("R.drawable.whale_rig_tail"))
        assertTrue(factory.contains("R.drawable.whale_rig_ahoge"))
        assertTrue(factory.contains("R.drawable.whale_maid_base"))
        assertTrue(factory.contains("R.drawable.whale_maid_expr_happy"))
        assertTrue(factory.contains("R.drawable.whale_maid_expr_eat"))
        assertTrue(factory.contains("R.drawable.whale_maid_expr_chew"))
        assertTrue(factory.contains("R.drawable.whale_maid_expr_blink"))
        assertTrue(factory.contains("WhaleMaidRigSpec.armSpec(ArmSlot.REST).resId"))
        assertTrue(factory.contains("WhaleMaidRigSpec.armSpec(ArmSlot.DIP).resId"))
        assertTrue(factory.contains("WhaleMaidRigSpec.armSpec(ArmSlot.EAT).resId"))
        assertFalse(factory.contains("R.drawable.whale_maid_arm"))
        assertTrue(factory.contains("R.drawable.whale_maid_rice"))
        assertTrue(factory.contains("R.drawable.whale_maid_tail"))
        assertTrue(factory.contains("R.drawable.whale_maid_ahoge"))
        assertTrue(factory.contains("R.drawable.whale_maid_ear_left"))
        assertTrue(factory.contains("R.drawable.whale_maid_ear_right"))
        assertTrue(factory.contains("armRest = decoded[5]"))
        assertTrue(factory.contains("armDip = if (isMaid) decoded[11] else decoded[9]"))
        assertTrue(factory.contains("armEat = if (isMaid) decoded[12] else decoded[10]"))
        assertTrue(factory.contains("BitmapFactory.decodeResource(context.resources, resId, options)"))
        assertTrue(factory.contains("inScaled = false"))
        assertTrue(factory.contains("fun decodeRigAsync(\n        context: Context,\n        characterStyle: LoadingCharacterStyle,"))
        assertTrue(factory.contains("mainHandler.post { onDecoded(bitmaps) }"))
        assertTrue(factory.contains("HandlerThread(\"whale-loading-decode\""))
        assertFalse("透明 WebP 分层不走 GIF 调色板", factory.contains("ImageDecoder"))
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
    fun captionOnlySubmitNeverResetsRunningRigAndCallbackIsMainThread() {
        val view = File("src/main/java/com/livetv/android/ui/shared/playerloading/WhaleLoadingView.kt")
            .readText(Charsets.UTF_8)
        val fastPath = view
            .substringAfter("if (activeKey == key) {")
            .substringBefore("        stopAnimation()")
        assertFalse("高频 submit 不得重新解码或重置骨架", fastPath.contains("decodeRigAsync"))
        assertFalse("高频 submit 不得重启动画器", fastPath.contains("ValueAnimator"))
        assertFalse("高频 submit 不得截断解码序号", fastPath.contains("decodeGeneration"))
        assertTrue("高频 submit 复用已解码骨架素材", fastPath.contains("rigView.hasAssets()"))
        assertTrue("高频 submit 校验角色风格一致", fastPath.contains("rigView.characterStyle() == characterStyle"))
        assertTrue("高频 submit 只恢复骨架播放", fastPath.contains("rigView.play()"))
        assertFalse("不得为加载骨架附加额外位移动画", view.contains("translationY"))
        assertFalse("不得为加载骨架附加 ObjectAnimator", view.contains("ObjectAnimator"))
        assertFalse("旧女仆逐帧 ImageView 已移除", view.contains("whaleView"))
        assertFalse("旧 AnimationDrawable 路径已移除", view.contains("Animatable"))

        val decodeFailure = view.substringAfter("if (bitmaps == null) {").substringBefore("return@decodeRigAsync")
        assertTrue("解码失败清空 activeKey，允许后续 submit 重新解码", decodeFailure.contains("activeKey = null"))
        assertTrue("解码失败释放旧骨架素材", decodeFailure.contains("releaseRigAssets()"))
        assertTrue("解码回调切回主线程绑定位图", view.contains("private fun bindAndPlayRig("))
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
