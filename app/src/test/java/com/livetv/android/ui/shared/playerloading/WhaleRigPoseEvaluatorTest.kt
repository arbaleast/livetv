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
        assertEquals(ArmSlot.REST, start.armSlot)
        assertEquals(start.armSlot, end.armSlot)
        assertEquals(ArmSlot.REST, wrapped.armSlot)
        assertFalse(start.showRice)
        assertFalse(end.showRice)
        assertClose(start.tailDeg, end.tailDeg, 0.05f)
        assertClose(start.ahogeDeg, end.ahogeDeg, 0.05f)
        assertClose(start.bodyScaleY, end.bodyScaleY, 0.001f)
        assertClose(start.armDeg, end.armDeg, 0.001f)
        assertClose(start.armOffsetX, end.armOffsetX, 0.001f)
        assertClose(start.armOffsetY, end.armOffsetY, 0.001f)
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
            assertEquals(0f, pose.armDeg, 0f)
            assertEquals(0f, pose.armOffsetX, 0f)
            assertEquals(0f, pose.armOffsetY, 0f)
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
        assertFalse(poseAt(0.339f).showRice)
        assertTrue(poseAt(0.34f).showRice)
        assertTrue(poseAt(0.38f).showRice)
        assertTrue(poseAt(0.399f).showRice)
        assertFalse(poseAt(0.40f).showRice)
        assertFalse(poseAt(0.52f).showRice)
    }

    @Test
    fun armSlotsHardCutAndArePreAligned() {
        assertEquals(ArmSlot.REST, poseAt(0f).armSlot)
        assertEquals(ArmSlot.REST, poseAt(0.1399f).armSlot)
        assertEquals(ArmSlot.DIP, poseAt(0.14f).armSlot)
        assertEquals(ArmSlot.DIP, poseAt(0.3399f).armSlot)
        assertEquals(ArmSlot.EAT, poseAt(0.34f).armSlot)
        assertEquals(ArmSlot.EAT, poseAt(0.5199f).armSlot)
        assertEquals(ArmSlot.REST, poseAt(0.52f).armSlot)
        assertEquals(ArmSlot.REST, poseAt(0.9999f).armSlot)

        val dip = poseAt(0.20f)
        assertEquals(0f, dip.armDeg, 0f)
        assertEquals(0f, dip.armOffsetX, 0f)
        assertEquals(0f, dip.armOffsetY, 0f)

        val restTip = armTip(ArmSlot.REST, poseAt(0f))
        val dipTip = armTip(ArmSlot.DIP, dip)
        assertTrue("restTipX=${restTip.first}", restTip.first in 178f..192f)
        assertTrue("restTipY=${restTip.second}", restTip.second in 320f..338f)
        assertTrue("dipTipX=${dipTip.first}", dipTip.first in 176f..190f)
        assertTrue("dipTipY=${dipTip.second}", dipTip.second in 320f..338f)
    }

    @Test
    fun eatPoseBringsRiceAndChopsticksToMouth() {
        val eat = poseAt(0.38f)
        assertEquals(ArmSlot.EAT, eat.armSlot)
        assertTrue(eat.showRice)

        val tip = armTip(ArmSlot.EAT, eat)
        assertTrue("chopstickX=${tip.first}", tip.first in 202f..240f)
        assertTrue("chopstickY=${tip.second}", tip.second in 244f..272f)

        val riceX = tip.first + WhaleRigSpec.RICE_TIP_OFFSET_X
        val riceY = tip.second + WhaleRigSpec.RICE_TIP_OFFSET_Y
        assertTrue("riceX=$riceX", riceX in 200f..240f)
        assertTrue("riceY=$riceY", riceY in 242f..275f)
        assertTrue(abs(tip.first - riceX) <= 10f)
        assertTrue(abs(tip.second - riceY) <= 8f)
    }

    @Test
    fun riceIsHiddenWheneverTheEatArmIsNotShowingRice() {
        val samples = 2400
        for (i in 0 until samples) {
            val t = i / samples.toFloat()
            val pose = poseAt(t)
            if (pose.showRice) {
                assertEquals("t=$t", ArmSlot.EAT, pose.armSlot)
            }
        }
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
        assertEquals(ArmSlot.REST, pose.armSlot)
        assertFalse(pose.showRice)
        assertEquals(0f, pose.armDeg, 0f)
        assertEquals(0f, pose.armOffsetX, 0f)
        assertEquals(0f, pose.armOffsetY, 0f)
        assertClose(1f, pose.bodyScaleY, 0.001f)
    }

    private fun armTip(slot: ArmSlot, pose: WhaleRigPose): Pair<Float, Float> {
        val spec = WhaleRigSpec.armSpec(slot)
        val radians = Math.toRadians(pose.armDeg.toDouble())
        val cosA = cos(radians).toFloat()
        val sinA = sin(radians).toFloat()
        val anchorX = WhaleRigSpec.ARM_ANCHOR_X + pose.armOffsetX
        val anchorY = WhaleRigSpec.ARM_ANCHOR_Y + pose.armOffsetY
        val tipX = spec.tipX - spec.pivotX
        val tipY = spec.tipY - spec.pivotY
        return Pair(
            anchorX + tipX * cosA - tipY * sinA,
            anchorY + tipX * sinA + tipY * cosA,
        )
    }

    private fun poseAt(progress: Float): WhaleRigPose = WhaleRigPoseEvaluator.evaluate(progress)

    private fun assertClose(expected: Float, actual: Float, tolerance: Float) {
        assertTrue("expected=$expected actual=$actual", abs(expected - actual) <= tolerance)
    }
}
