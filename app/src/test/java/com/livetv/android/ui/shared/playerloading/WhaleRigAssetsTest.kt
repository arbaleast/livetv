package com.livetv.android.ui.shared.playerloading

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhaleRigAssetsTest {

    private val hoodieLayers = linkedMapOf(
        "whale_rig_base" to (512 to 512),
        "whale_rig_expr_happy" to (168 to 127),
        "whale_rig_expr_eat" to (168 to 127),
        "whale_rig_expr_chew" to (168 to 127),
        "whale_rig_expr_blink" to (168 to 127),
        "whale_rig_arm" to (126 to 83),
        "whale_rig_rice" to (42 to 20),
        "whale_rig_tail" to (152 to 103),
        "whale_rig_ahoge" to (52 to 58),
    )

    private val maidLayers = linkedMapOf(
        "whale_maid_base" to (512 to 512),
        "whale_maid_expr_happy" to (168 to 123),
        "whale_maid_expr_eat" to (168 to 123),
        "whale_maid_expr_chew" to (168 to 123),
        "whale_maid_expr_blink" to (168 to 123),
        "whale_maid_arm" to (102 to 121),
        "whale_maid_rice" to (40 to 19),
        "whale_maid_tail" to (155 to 141),
        "whale_maid_ahoge" to (82 to 59),
        "whale_maid_ear_left" to (78 to 76),
        "whale_maid_ear_right" to (80 to 80),
    )

    @Test
    fun allRigLayersAreAlphaWebpWithExpectedLogicalDimensions() {
        val resDir = File("src/main/res/drawable-nodpi")
        var totalBytes = 0
        for ((name, size) in hoodieLayers + maidLayers) {
            val file = File(resDir, "$name.webp")
            assertTrue("缺少骨架素材 $name", file.isFile)
            val bytes = file.readBytes()
            totalBytes += bytes.size
            assertEquals("RIFF", bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII))
            assertEquals("WEBP", bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII))
            assertEquals("扩展 WebP 头部", "VP8X", bytes.copyOfRange(12, 16).toString(Charsets.US_ASCII))
            assertTrue("$name 必须带透明通道标志", bytes[20].toInt() and 0x10 != 0)
            assertEquals(name, size.first, readLittleEndian24(bytes, 24) + 1)
            assertEquals(name, size.second, readLittleEndian24(bytes, 27) + 1)
        }
        assertTrue("二十张 WebP 总包体应保持轻量，实际 ${totalBytes / 1024} KB", totalBytes <= 240 * 1024)
    }

    @Test
    fun oldAnimationFrameResourcesAreRemoved() {
        for (prefix in listOf("loading_hoodie", "loading_whale")) {
            assertFalse(File("src/main/res/drawable/${prefix}_frames.xml").exists())
            val legacyFrames = File("src/main/res/drawable-nodpi")
                .listFiles()
                ?.filter { it.name.startsWith("${prefix}_frame_") }
                .orEmpty()
            assertTrue("旧逐帧资源应全部移除，实际残留 ${legacyFrames.map { it.name }}", legacyFrames.isEmpty())
        }
    }

    @Test
    fun rigViewUsesSingleAnimatorReusablePoseAndStrictLayerOrder() {
        val source = File("src/main/java/com/livetv/android/ui/shared/playerloading/WhaleRigView.kt")
            .readText(Charsets.UTF_8)
        assertTrue(source.contains("Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG"))
        assertTrue(source.contains("private val pose = WhaleRigPose()"))
        assertTrue(source.contains("WhaleRigPoseEvaluator.evaluateInto(progress, pose)"))
        assertTrue(source.contains("WhaleMaidRigPoseEvaluator.evaluateInto(progress, pose)"))
        assertTrue(source.contains("ValueAnimator.ofFloat(0f, 1f)"))
        assertTrue(source.contains("duration = WhaleRigPoseEvaluator.CYCLE_DURATION_MS"))
        assertTrue(source.contains("interpolator = LinearInterpolator()"))
        assertTrue(source.contains("repeatCount = ValueAnimator.INFINITE"))
        assertTrue(source.contains("ValueAnimator.areAnimatorsEnabled()"))
        assertTrue(source.contains("override fun onDetachedFromWindow()"))
        assertTrue(source.contains("override fun onVisibilityChanged(changedView: View, visibility: Int)"))
        assertTrue(source.contains("override fun onWindowVisibilityChanged(visibility: Int)"))
        assertTrue(source.contains("fun pause()"))
        assertFalse(source.contains("Bitmap.createBitmap"))

        val draw = source.substringAfter("override fun onDraw(canvas: Canvas) {")
            .substringBefore("private fun drawPart(")
        val order = listOf(
            "drawPart(",
            "canvas.drawBitmap(current.base",
            "current.ahoge",
            "expressionBitmap(current, pose.expression)",
            "current.rice",
            "drawPart(",
        )
        var cursor = -1
        for (token in order) {
            val next = draw.indexOf(token, cursor + 1)
            assertTrue("onDraw 缺少绘制步骤 $token", next > cursor)
            cursor = next
        }
        val tail = draw.indexOf("current.tail")
        val leftEar = draw.indexOf("current.earLeft")
        val rightEar = draw.indexOf("current.earRight")
        val base = draw.indexOf("current.base")
        assertTrue(tail in 0 until leftEar && leftEar < rightEar && rightEar < base)
        assertTrue(draw.indexOf("current.arm") > draw.indexOf("current.rice"))
    }

    @Test
    fun loadingViewDelegatesBothStylesToRigAndReleasesBitmaps() {
        val source = File("src/main/java/com/livetv/android/ui/shared/playerloading/WhaleLoadingView.kt")
            .readText(Charsets.UTF_8)
        assertTrue(source.contains("private val rigView: WhaleRigView"))
        assertTrue(source.contains("AnimatedLoadingDrawableFactory.decodeRigAsync(context, characterStyle)"))
        assertTrue(source.contains("rigView.characterStyle() == characterStyle"))
        assertTrue(source.contains("rigView.setAssets(bitmaps)"))
        assertTrue(source.contains("rigView.play()"))
        assertTrue(source.contains("rigView.setAssets(null)"))
        assertTrue(source.contains("private fun releaseRigAssets()"))
        assertTrue(source.contains("rigView.pause()"))
        assertTrue(source.contains("pauseActiveVisual()"))
        assertFalse(source.contains("whaleView"))
        assertFalse(source.contains("loading_whale_frame"))
        assertFalse(source.contains("WHALE_DRAWABLE_RES_ID"))
        assertFalse(source.contains("loading_hoodie"))
        assertFalse(source.contains("Animatable"))
    }

    private fun readLittleEndian24(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)
}
