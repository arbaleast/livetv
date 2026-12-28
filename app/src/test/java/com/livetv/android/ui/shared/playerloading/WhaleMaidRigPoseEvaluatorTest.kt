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
        assertEquals(ArmSlot.REST, start.armSlot)
        assertEquals(start.armSlot, end.armSlot)
        assertFalse(start.showRice)
        assertFalse(end.showRice)
        assertClose(start.tailDeg, end.tailDeg, 0.05f)
        assertClose(start.earLeftDeg, end.earLeftDeg, 0.05f)
        assertClose(start.earRightDeg, end.earRightDeg, 0.05f)
        assertClose(start.ahogeDeg, end.ahogeDeg, 0.05f)
        assertClose(start.bodyScaleY, end.bodyScaleY, 0.001f)
        assertClose(start.armDeg, end.armDeg, 0.01f)
        assertClose(0f, end.armOffsetX, 0.001f)
        assertClose(0f, end.armOffsetY, 0.001f)
        assertEquals(start.expression, wrapped.expression)
        assertClose(start.tailDeg, wrapped.tailDeg, 0.0001f)
        assertClose(start.ahogeDeg, wrapped.ahogeDeg, 0.0001f)
        assertClose(start.bodyScaleY, wrapped.bodyScaleY, 0.0001f)
        assertClose(start.armDeg, wrapped.armDeg, 0.0001f)
        assertClose(0f, wrapped.armDeg, 0.0001f)
        assertEquals(ArmSlot.REST, wrapped.armSlot)
    }

    @Test
    fun tailEarsAndAhogeStayInsideGentleRanges() {
        for (i in 0..2000) {
            val pose = WhaleMaidRigPoseEvaluator.evaluate(i / 2000f)
            assertTrue("tail=${pose.tailDeg}", pose.tailDeg in -WhaleMaidRigSpec.TAIL_WAG_DEG..WhaleMaidRigSpec.TAIL_WAG_DEG)
            assertTrue("earLeft=${pose.earLeftDeg}", pose.earLeftDeg in -WhaleMaidRigSpec.EAR_TWITCH_DEG..WhaleMaidRigSpec.EAR_TWITCH_DEG)
            assertTrue("earRight=${pose.earRightDeg}", pose.earRightDeg in -WhaleMaidRigSpec.EAR_TWITCH_DEG..WhaleMaidRigSpec.EAR_TWITCH_DEG)
            assertEquals("ahoge=${pose.ahogeDeg}", 0f, pose.ahogeDeg, 0f)
            assertTrue("armDeg=${pose.armDeg}", pose.armDeg in -6.01f..8.01f)
            assertClose(0f, pose.armOffsetX, 0f)
            assertClose(0f, pose.armOffsetY, 0f)
        }
    }

    @Test
    fun expressionsAndRiceFollowPhaseTimeline() {
        assertExpression(0f, WhaleRigExpression.HAPPY)
        assertExpression(0.2799f, WhaleRigExpression.HAPPY)
        assertExpression(0.28f, WhaleRigExpression.EAT)
        assertExpression(0.4199f, WhaleRigExpression.EAT)
        assertExpression(0.42f, WhaleRigExpression.CHEW)
        assertExpression(0.7799f, WhaleRigExpression.CHEW)
        assertExpression(0.78f, WhaleRigExpression.HAPPY)
        assertExpression(0.8799f, WhaleRigExpression.HAPPY)
        assertExpression(0.88f, WhaleRigExpression.BLINK)
        assertExpression(0.9399f, WhaleRigExpression.BLINK)
        assertExpression(0.94f, WhaleRigExpression.HAPPY)
        assertExpression(0.9999f, WhaleRigExpression.HAPPY)

        assertFalse(poseAt(0.1399f).showRice)
        assertTrue(poseAt(0.14f).showRice)
        assertTrue(poseAt(0.3799f).showRice)
        assertFalse(poseAt(0.38f).showRice)
        assertFalse(poseAt(0.6f).showRice)
        assertEquals(WhaleRigExpression.EAT, poseAt(0.38f).expression)
    }

    @Test
    fun armSlotsHardCutAndBendInsidePhases() {
        assertEquals(ArmSlot.REST, poseAt(0f).armSlot)
        assertEquals(ArmSlot.REST, poseAt(0.0799f).armSlot)
        assertEquals(ArmSlot.DIP, poseAt(0.08f).armSlot)
        assertEquals(ArmSlot.DIP, poseAt(0.2199f).armSlot)
        assertEquals(ArmSlot.EAT, poseAt(0.22f).armSlot)
        assertEquals(ArmSlot.EAT, poseAt(0.4999f).armSlot)
        assertEquals(ArmSlot.REST, poseAt(0.50f).armSlot)
        assertEquals(ArmSlot.REST, poseAt(0.9999f).armSlot)

        assertClose(WhaleMaidRigSpec.ARM_REST_DEG, poseAt(0f).armDeg, 0.001f)
        assertTrue(poseAt(0.0799f).armDeg > 3.9f)
        assertTrue(poseAt(0.0799f).armDeg <= WhaleMaidRigSpec.ARM_REST_WINDUP_DEG)
        assertClose(WhaleMaidRigSpec.ARM_DIP_LOW_DEG, poseAt(0.08f).armDeg, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_DIP_HIGH_DEG, poseAt(0.14f).armDeg, 0.001f)
        assertTrue(poseAt(0.2199f).armDeg in -5.99f..-5.9f)
        assertClose(WhaleMaidRigSpec.ARM_EAT_HIGH_DEG, poseAt(0.22f).armDeg, 0.001f)
        assertClose(0f, poseAt(0.34f).armDeg, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_EAT_HOLD_PEAK_DEG, poseAt(0.38f).armDeg, 0.001f)
        assertClose(0f, poseAt(0.42f).armDeg, 0.001f)
        assertTrue(poseAt(0.4999f).armDeg > 6.9f)
        assertClose(WhaleMaidRigSpec.ARM_REST_RECOVER_DEG, poseAt(0.50f).armDeg, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_REST_DEG, poseAt(0.62f).armDeg, 0.001f)
        assertClose(WhaleMaidRigSpec.ARM_REST_WAVE_DEG, poseAt(0.715f).armDeg, 0.001f)
        assertClose(-WhaleMaidRigSpec.ARM_REST_WAVE_DEG, poseAt(0.905f).armDeg, 0.001f)

        assertTrue(abs(poseAt(0.0799f).armDeg - poseAt(0.08f).armDeg) > 9f)
        assertTrue(abs(poseAt(0.2199f).armDeg - poseAt(0.22f).armDeg) > 13f)
        assertTrue(abs(poseAt(0.4999f).armDeg - poseAt(0.50f).armDeg) > 10f)
    }

    @Test
    fun eatAndDipSlotTipsLandAtMouthAndBowl() {
        val eat = poseAt(0.3799f)
        assertEquals(ArmSlot.EAT, eat.armSlot)
        assertTrue(eat.showRice)
        val eatTip = tipOnStage(eat)
        val mouthX = 223.1f
        val mouthY = 251.2f
        assertTrue("eatTip=$eatTip mouth=($mouthX,$mouthY)", abs(eatTip.first - mouthX) <= 2.5f)
        assertTrue("eatTip=$eatTip mouth=($mouthX,$mouthY)", abs(eatTip.second - mouthY) <= 2.5f)

        val dip = poseAt(0.14f)
        assertEquals(ArmSlot.DIP, dip.armSlot)
        assertTrue(dip.showRice)
        val dipTip = tipOnStage(dip)
        val bowlX = 208.9f
        val bowlY = 334.5f
        val bowlDistance = kotlin.math.hypot(
            (dipTip.first - bowlX).toDouble(),
            (dipTip.second - bowlY).toDouble(),
        ).toFloat()
        assertTrue("dipTip=$dipTip bowlDistance=$bowlDistance", bowlDistance <= 6.5f)
        assertTrue("dipTip=$dipTip", dipTip.first in 169f..246f)
        assertTrue("dipTip=$dipTip", dipTip.second in 304f..349f)
    }

    @Test
    fun everyPhaseProducesFinitePoseValues() {
        val pose = WhaleRigPose()
        for (i in 0..2000) {
            WhaleMaidRigPoseEvaluator.evaluateInto(i / 2000f, pose)
            assertTrue(pose.bodyScaleY.isFinite())
            assertTrue(pose.tailDeg.isFinite())
            assertTrue(pose.earLeftDeg.isFinite())
            assertTrue(pose.earRightDeg.isFinite())
            assertTrue(pose.ahogeDeg.isFinite())
            assertTrue(pose.armDeg.isFinite())
            assertTrue(pose.armOffsetX.isFinite())
            assertTrue(pose.armOffsetY.isFinite())
            assertTrue(pose.bodyScaleY in 0.97f..1.03f)
            assertTrue(pose.armDeg in -6.01f..8.01f)
        }
    }

    @Test
    fun evaluateIntoReusesPoseAndInvalidProgressFallsBackToHappy() {
        val pose = WhaleRigPose().apply {
            bodyScaleY = 2f
            tailDeg = 99f
            ahogeDeg = 99f
            earLeftDeg = 99f
            earRightDeg = 99f
            armSlot = ArmSlot.EAT
            armDeg = 99f
            armOffsetX = 5f
            armOffsetY = -5f
            showRice = true
            expression = WhaleRigExpression.EAT
        }
        val returned = WhaleMaidRigPoseEvaluator.evaluateInto(Float.NaN, pose)
        assertSame(pose, returned)
        assertEquals(WhaleRigExpression.HAPPY, pose.expression)
        assertEquals(ArmSlot.REST, pose.armSlot)
        assertFalse(pose.showRice)
        assertClose(WhaleMaidRigSpec.ARM_REST_DEG, pose.armDeg, 0.001f)
        assertClose(1f, pose.bodyScaleY, 0.001f)
        assertClose(0f, pose.armOffsetX, 0.001f)
        assertClose(0f, pose.armOffsetY, 0.001f)
        val rest = poseAt(0f)
        assertClose(rest.tailDeg, pose.tailDeg, 0.001f)
        assertClose(rest.earLeftDeg, pose.earLeftDeg, 0.001f)
        assertClose(rest.earRightDeg, pose.earRightDeg, 0.001f)
        assertClose(rest.ahogeDeg, pose.ahogeDeg, 0.001f)
    }

    private fun assertExpression(progress: Float, expected: WhaleRigExpression) {
        assertEquals("t=$progress", expected, poseAt(progress).expression)
    }

    private fun tipOnStage(pose: WhaleRigPose): Pair<Float, Float> {
        val spec = WhaleMaidRigSpec.armSpec(pose.armSlot)
        val radians = Math.toRadians(pose.armDeg.toDouble())
        val cosA = cos(radians).toFloat()
        val sinA = sin(radians).toFloat()
        val deltaX = spec.tipX - spec.pivotX
        val deltaY = spec.tipY - spec.pivotY
        val anchorX = WhaleMaidRigSpec.ARM_ANCHOR_X + pose.armOffsetX
        val anchorY = WhaleMaidRigSpec.ARM_ANCHOR_Y + pose.armOffsetY
        return (anchorX + deltaX * cosA - deltaY * sinA) to
            (anchorY + deltaX * sinA + deltaY * cosA)
    }

    private fun poseAt(progress: Float): WhaleRigPose = WhaleMaidRigPoseEvaluator.evaluate(progress)

    private fun assertClose(expected: Float, actual: Float, tolerance: Float) {
        assertTrue("expected=$expected actual=$actual", abs(expected - actual) <= tolerance)
    }
}
