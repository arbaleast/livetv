package com.livetv.android.ui.shared.playerloading

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WhaleMaidRigPoseEvaluatorTest {

    @Test
    fun cycleClosesSmoothlyAroundLoopBoundary() {
        val start = WhaleMaidRigPoseEvaluator.evaluate(0f)
        val end = WhaleMaidRigPoseEvaluator.evaluate(0.9999f)
        val wrapped = WhaleMaidRigPoseEvaluator.evaluate(1f)

        assertEquals(WhaleRigExpression.HAPPY, start.expression)
        assertEquals(start.expression, end.expression)
        assertFalse(start.showRice)
        assertFalse(end.showRice)
        assertClose(start.tailDeg, end.tailDeg, 0.05f)
        assertClose(start.earLeftDeg, end.earLeftDeg, 0.05f)
        assertClose(start.earRightDeg, end.earRightDeg, 0.05f)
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
    fun tailEarsAndAhogeStayInsideGentleRanges() {
        for (i in 0..2000) {
            val pose = WhaleMaidRigPoseEvaluator.evaluate(i / 2000f)
            assertTrue("tail=${pose.tailDeg}", pose.tailDeg in -WhaleMaidRigSpec.TAIL_WAG_DEG..WhaleMaidRigSpec.TAIL_WAG_DEG)
            assertTrue("earLeft=${pose.earLeftDeg}", pose.earLeftDeg in -WhaleMaidRigSpec.EAR_TWITCH_DEG..WhaleMaidRigSpec.EAR_TWITCH_DEG)
            assertTrue("earRight=${pose.earRightDeg}", pose.earRightDeg in -WhaleMaidRigSpec.EAR_TWITCH_DEG..WhaleMaidRigSpec.EAR_TWITCH_DEG)
            assertEquals("ahoge=${pose.ahogeDeg}", 0f, pose.ahogeDeg, 0f)
        }
    }

    @Test
    fun expressionsAndRiceFollowPhaseTimeline() {
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0f).expression)
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0.139f).expression)
        assertEquals(WhaleRigExpression.EAT, poseAt(0.14f).expression)
        assertEquals(WhaleRigExpression.EAT, poseAt(0.429f).expression)
        assertEquals(WhaleRigExpression.CHEW, poseAt(0.43f).expression)
        assertEquals(WhaleRigExpression.CHEW, poseAt(0.779f).expression)
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0.78f).expression)
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0.879f).expression)
        assertEquals(WhaleRigExpression.BLINK, poseAt(0.88f).expression)
        assertEquals(WhaleRigExpression.BLINK, poseAt(0.939f).expression)
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0.94f).expression)
        assertEquals(WhaleRigExpression.HAPPY, poseAt(0.9999f).expression)

        assertFalse(poseAt(0.159f).showRice)
        assertTrue(poseAt(0.16f).showRice)
        assertTrue(poseAt(0.38f).showRice)
        assertTrue(poseAt(0.429f).showRice)
        assertFalse(poseAt(0.43f).showRice)
        assertFalse(poseAt(0.6f).showRice)
    }

    @Test
    fun armLiftsRiceToMouthThenReturnsToBowl() {
        assertClose(WhaleMaidRigSpec.ARM_REST_DEG, poseAt(0f).armDeg, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_DIP_DEG, poseAt(0.14f).armDeg, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_EAT_DEG, poseAt(0.34f).armDeg, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_EAT_OFFSET_X, poseAt(0.38f).armOffsetX, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_EAT_OFFSET_Y, poseAt(0.38f).armOffsetY, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_EAT_DEG, poseAt(0.42f).armDeg, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_REST_DEG, poseAt(0.52f).armDeg, 0.001f)
        assertClose(0f, poseAt(0.52f).armOffsetX, 0.001f)
        assertClose(0f, poseAt(0.52f).armOffsetY, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_REST_DEG, poseAt(0.8f).armDeg, 0.001f)

        val rising = poseAt(0.24f)
        assertTrue(rising.armDeg < WhaleMaidRigSpec.ARM_DIP_DEG)
        assertTrue(rising.armDeg > WhaleMaidRigSpec.ARM_EAT_DEG)
        assertTrue(rising.armOffsetY < 0f)

        val lowering = poseAt(0.47f)
        assertTrue(lowering.armDeg > WhaleMaidRigSpec.ARM_EAT_DEG)
        assertTrue(lowering.armDeg < WhaleMaidRigSpec.ARM_REST_DEG)
        assertTrue(lowering.armOffsetX > 0f)
        assertTrue(lowering.armOffsetY < 0f)
    }

    @Test
    fun eatPoseLandsChopstickAndRiceAtOpenMouth() {
        val eat = poseAt(0.38f)
        val radians = Math.toRadians(eat.armDeg.toDouble())
        val cosA = cos(radians).toFloat()
        val sinA = sin(radians).toFloat()
        val anchorX = WhaleMaidRigSpec.ARM_ANCHOR_X + eat.armOffsetX
        val anchorY = WhaleMaidRigSpec.ARM_ANCHOR_Y + eat.armOffsetY
        val tipX = WhaleMaidRigSpec.ARM_CHOPSTICK_TIP_X - WhaleMaidRigSpec.ARM_PIVOT_X
        val tipY = WhaleMaidRigSpec.ARM_CHOPSTICK_TIP_Y - WhaleMaidRigSpec.ARM_PIVOT_Y
        val chopstickX = anchorX + tipX * cosA - tipY * sinA
        val chopstickY = anchorY + tipX * sinA + tipY * cosA
        val riceOffsetX = tipX + WhaleMaidRigSpec.RICE_TIP_OFFSET_X
        val riceOffsetY = tipY + WhaleMaidRigSpec.RICE_TIP_OFFSET_Y
        val riceX = anchorX + riceOffsetX * cosA - riceOffsetY * sinA
        val riceY = anchorY + riceOffsetX * sinA + riceOffsetY * cosA

        // expr_eat 张口中心位于贴片局部 (83.5, 104)，舞台左上角 (140, 148)，即 (223.5, 252)。
        val mouthX = WhaleMaidRigSpec.EXPR_LEFT + 83.5f
        val mouthY = WhaleMaidRigSpec.EXPR_TOP + 104f
        assertTrue("chopstickX=$chopstickX", chopstickX in 224f..233f)
        assertTrue("chopstickY=$chopstickY", chopstickY in 248f..257f)
        assertTrue("riceX=$riceX", abs(riceX - mouthX) <= 2f)
        assertTrue("riceY=$riceY", abs(riceY - mouthY) <= 2f)
    }

    @Test
    fun everyPhaseProducesFinitePoseValues() {
        val pose = WhaleRigPose()
        for (i in 0..1000) {
            WhaleMaidRigPoseEvaluator.evaluateInto(i / 1000f, pose)
            assertTrue(pose.bodyScaleY.isFinite())
            assertTrue(pose.tailDeg.isFinite())
            assertTrue(pose.earLeftDeg.isFinite())
            assertTrue(pose.earRightDeg.isFinite())
            assertTrue(pose.ahogeDeg.isFinite())
            assertTrue(pose.armDeg.isFinite())
            assertTrue(pose.armOffsetX.isFinite())
            assertTrue(pose.armOffsetY.isFinite())
            assertTrue(pose.bodyScaleY in 0.97f..1.03f)
        }
    }

    @Test
    fun evaluateIntoReusesPoseAndInvalidProgressFallsBackToHappy() {
        val pose = WhaleRigPose().apply {
            tailDeg = 99f
            earLeftDeg = 99f
            earRightDeg = 99f
        }
        val returned = WhaleMaidRigPoseEvaluator.evaluateInto(Float.NaN, pose)
        assertSame(pose, returned)
        assertEquals(WhaleRigExpression.HAPPY, pose.expression)
        assertClose(WhaleMaidRigSpec.ARM_REST_DEG, pose.armDeg, 0.001f)
        assertClose(1f, pose.bodyScaleY, 0.001f)
        val rest = poseAt(0f)
        assertClose(rest.earLeftDeg, pose.earLeftDeg, 0.001f)
        assertClose(rest.earRightDeg, pose.earRightDeg, 0.001f)
    }

    private fun poseAt(progress: Float): WhaleRigPose = WhaleMaidRigPoseEvaluator.evaluate(progress)

    private fun assertClose(expected: Float, actual: Float, tolerance: Float) {
        assertTrue("expected=$expected actual=$actual", abs(expected - actual) <= tolerance)
    }
}
