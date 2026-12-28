package com.livetv.android.ui.shared.playerloading

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhaleRigPoseEvaluatorTest {

    @Test
    fun cycleClosesSmoothlyAroundLoopBoundary() {
        val start = WhaleRigPoseEvaluator.evaluate(0f)
        val end = WhaleRigPoseEvaluator.evaluate(0.9999f)
        val wrapped = WhaleRigPoseEvaluator.evaluate(1f)

        assertEquals(start.expression, end.expression)
        assertEquals(WhaleRigExpression.HAPPY, end.expression)
        assertFalse(start.showRice)
        assertFalse(end.showRice)
        assertClose(start.tailDeg, end.tailDeg, 0.05f)
        assertClose(start.ahogeDeg, end.ahogeDeg, 0.05f)
        assertClose(start.bodyScaleY, end.bodyScaleY, 0.001f)
        assertClose(start.armDeg, end.armDeg, 0.01f)
        assertClose(start.armOffsetX, end.armOffsetX, 0.01f)
        assertClose(start.armOffsetY, end.armOffsetY, 0.01f)
        assertEquals(start.expression, wrapped.expression)
        assertClose(start.tailDeg, wrapped.tailDeg, 0.0001f)
        assertClose(start.ahogeDeg, wrapped.ahogeDeg, 0.0001f)
        assertClose(start.bodyScaleY, wrapped.bodyScaleY, 0.0001f)
        assertClose(start.armDeg, wrapped.armDeg, 0.0001f)
    }

    @Test
    fun tailAndAhogeStayInsideDeclaredRanges() {
        for (i in 0..2000) {
            val pose = WhaleRigPoseEvaluator.evaluate(i / 2000f)
            assertTrue("tailDeg=${pose.tailDeg}", pose.tailDeg in -12f..12f)
            assertEquals("ahogeDeg=${pose.ahogeDeg}", 0f, pose.ahogeDeg, 0f)
        }
    }

    @Test
    fun ahogeStaysStillThroughoutCycle() {
        val samples = 2400
        for (i in 0 until samples) {
            val pose = WhaleRigPoseEvaluator.evaluate(i / samples.toFloat())
            assertEquals("t=${i / samples.toFloat()}", 0f, pose.ahogeDeg, 0f)
        }
    }

    @Test
    fun expressionsAndRiceFollowPhaseTimeline() {
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0f).expression)
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0.13f).expression)
        assertEquals(WhaleRigExpression.EAT, poseAt(0.14f).expression)
        assertEquals(WhaleRigExpression.EAT, poseAt(0.41f).expression)
        assertEquals(WhaleRigExpression.CHEW, poseAt(0.42f).expression)
        assertEquals(WhaleRigExpression.CHEW, poseAt(0.77f).expression)
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0.78f).expression)
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0.87f).expression)
        assertEquals(WhaleRigExpression.BLINK, poseAt(0.88f).expression)
        assertEquals(WhaleRigExpression.BLINK, poseAt(0.93f).expression)
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0.94f).expression)
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0.9999f).expression)

        assertFalse(poseAt(0f).showRice)
        assertFalse(poseAt(0.139f).showRice)
        assertTrue(poseAt(0.14f).showRice)
        assertTrue(poseAt(0.39f).showRice)
        assertTrue(poseAt(0.34f).showRice)
        assertFalse(poseAt(0.40f).showRice)
        assertFalse(poseAt(0.52f).showRice)
    }

    @Test
    fun armMovesFromBowlToMouthAndBack() {
        assertClose(WhaleRigSpec.ARM_REST_DEG, poseAt(0f).armDeg, 0.001f)
        assertClose(WhaleRigSpec.ARM_DIP_DEG, poseAt(0.14f).armDeg, 0.001f)
        assertClose(WhaleRigSpec.ARM_EAT_DEG, poseAt(0.34f).armDeg, 0.001f)
        assertClose(WhaleRigSpec.ARM_EAT_DEG, poseAt(0.42f).armDeg, 0.001f)
        assertClose(WhaleRigSpec.ARM_EAT_OFFSET_X, poseAt(0.38f).armOffsetX, 0.001f)
        assertClose(WhaleRigSpec.ARM_EAT_OFFSET_Y, poseAt(0.38f).armOffsetY, 0.001f)
        assertClose(WhaleRigSpec.ARM_REST_DEG, poseAt(0.52f).armDeg, 0.001f)
        assertClose(0f, poseAt(0.52f).armOffsetX, 0.001f)
        assertClose(0f, poseAt(0.52f).armOffsetY, 0.001f)
        assertClose(WhaleRigSpec.ARM_REST_DEG, poseAt(0.8f).armDeg, 0.001f)

        val rising = poseAt(0.24f)
        assertTrue(rising.armDeg < WhaleRigSpec.ARM_DIP_DEG)
        assertTrue(rising.armDeg > WhaleRigSpec.ARM_EAT_DEG)
        assertTrue(rising.armOffsetY < 0f)

        val lowering = poseAt(0.47f)
        assertTrue(lowering.armDeg > WhaleRigSpec.ARM_EAT_DEG)
        assertTrue(lowering.armDeg < WhaleRigSpec.ARM_REST_DEG)
        assertTrue(lowering.armOffsetX < 0f)
        assertTrue(lowering.armOffsetY < 0f)
    }

    @Test
    fun eatPoseBringsRiceAndChopsticksToMouth() {
        val eat = poseAt(0.38f)
        val radians = Math.toRadians(eat.armDeg.toDouble())
        val cosA = cos(radians).toFloat()
        val sinA = sin(radians).toFloat()
        val anchorX = WhaleRigSpec.ARM_ANCHOR_X + eat.armOffsetX
        val anchorY = WhaleRigSpec.ARM_ANCHOR_Y + eat.armOffsetY
        val tipX = WhaleRigSpec.ARM_CHOPSTICK_TIP_X - WhaleRigSpec.ARM_PIVOT_X
        val tipY = WhaleRigSpec.ARM_CHOPSTICK_TIP_Y - WhaleRigSpec.ARM_PIVOT_Y
        val chopstickX = anchorX + tipX * cosA - tipY * sinA
        val chopstickY = anchorY + tipX * sinA + tipY * cosA
        val riceOffsetX = tipX + WhaleRigSpec.RICE_TIP_OFFSET_X
        val riceOffsetY = tipY + WhaleRigSpec.RICE_TIP_OFFSET_Y
        val riceX = anchorX + riceOffsetX * cosA - riceOffsetY * sinA
        val riceY = anchorY + riceOffsetX * sinA + riceOffsetY * cosA

        assertTrue("chopstickX=$chopstickX", chopstickX in 218f..234f)
        assertTrue("chopstickY=$chopstickY", chopstickY in 246f..262f)
        assertTrue("riceX=$riceX", riceX in 216f..232f)
        assertTrue("riceY=$riceY", riceY in 250f..266f)
        assertTrue(abs(chopstickX - riceX) <= 12f)
        assertTrue(abs(chopstickY - riceY) <= 8f)
    }

    @Test
    fun everyPhaseProducesFinitePoseValues() {
        val pose = WhaleRigPose()
        for (i in 0..1000) {
            WhaleRigPoseEvaluator.evaluateInto(i / 1000f, pose)
            assertTrue(pose.bodyScaleY.isFinite())
            assertTrue(pose.tailDeg.isFinite())
            assertTrue(pose.ahogeDeg.isFinite())
            assertTrue(pose.armDeg.isFinite())
            assertTrue(pose.armOffsetX.isFinite())
            assertTrue(pose.armOffsetY.isFinite())
            assertTrue(pose.bodyScaleY in 0.97f..1.03f)
        }
    }

    @Test
    fun invalidProgressFallsBackToDefaultHappyPose() {
        val pose = WhaleRigPoseEvaluator.evaluate(Float.NaN)
        assertEquals(WhaleRigExpression.HAPPY, pose.expression)
        assertClose(WhaleRigSpec.ARM_REST_DEG, pose.armDeg, 0.001f)
        assertClose(1f, pose.bodyScaleY, 0.001f)
    }

    private fun poseAt(progress: Float): WhaleRigPose = WhaleRigPoseEvaluator.evaluate(progress)

    private fun assertClose(expected: Float, actual: Float, tolerance: Float) {
        assertTrue("expected=$expected actual=$actual", abs(expected - actual) <= tolerance)
    }
}
