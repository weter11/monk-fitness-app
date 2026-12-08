package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.poses.StandingPreviewPose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * The paused customizer renders [com.monkfitness.app.poses.StandingPreviewPose] through the same
 * pipeline [com.monkfitness.app.character.CharacterFrameProducer.standingFrame] uses. This pins that
 * exact frame: the previous test covered the squat family's standing phase, which is *not* what the
 * paused viewport draws (its ankle sits on the 0.98 IK cap, ~23 degrees of knee bend). Ankle
 * mobility and the calf stretch keep their own isolated tests and are untouched by this stand.
 */
class PausedPreviewPostureTest {

    private val definition = RetargetFixtures.definition
    private val up = RetargetFixtures.unitsPerMetre / 1000f

    private fun pausedFrame(): SkeletonPose {
        val pipeline = SkeletonPipeline(definition)
        val builder = StandingPreviewPose()
        val context = PoseContext(
            progress = 0f, side = Side.RIGHT, definition = definition,
            deltaTime = 0.0166f, cycleDuration = 2500f
        )
        repeat(2) { pipeline.produceFrame(builder, context) }
        return pipeline.produceFrame(builder, context).pose
    }

    private fun kneeBend(pose: SkeletonPose, hip: Joint, knee: Joint, ankle: Joint): Float {
        val h = pose.getJoint(hip)
        val k = pose.getJoint(knee)
        val a = pose.getJoint(ankle)
        val ax = h.x - k.x
        val ay = h.y - k.y
        val bx = a.x - k.x
        val by = a.y - k.y
        val cos = (ax * bx + ay * by) / (sqrt(ax * ax + ay * ay) * sqrt(bx * bx + by * by))
        return Math.toDegrees(acos(cos.coerceIn(-1f, 1f).toDouble())).toFloat()
    }

    @Test
    fun thePausedPreviewIsAPlumbStand() {
        val pose = pausedFrame()
        val pelvis = pose.getJoint(Joint.PELVIS)
        val chest = pose.getJoint(Joint.CHEST)
        val neck = pose.getJoint(Joint.NECK_END)
        val head = pose.getJoint(Joint.HEAD_POS)

        // Every axial joint on one vertical line: no pelvis thrust, no thoracic lean, no neck pitch.
        val line = 1f / up // 1 mm in pose units
        assertTrue("pelvis forward of the midline", kotlin.math.abs(pelvis.x) < line)
        assertTrue("chest off the pelvis line", kotlin.math.abs(chest.x - pelvis.x) < line)
        assertTrue("neck off the chest line", kotlin.math.abs(neck.x - chest.x) < line)
        assertTrue("head off the neck line", kotlin.math.abs(head.x - neck.x) < line)
        assertTrue("head below the neck", head.y > neck.y)

        // Straight legs, feet under the hips: a locked knee is 180 degrees.
        for (leg in listOf(
            Triple(Joint.HIP_F, Joint.KNEE_F, Joint.ANKLE_F),
            Triple(Joint.HIP_B, Joint.KNEE_B, Joint.ANKLE_B)
        )) {
            val bend = kneeBend(pose, leg.first, leg.second, leg.third)
            assertEquals("${leg.first} knee is bent", 180f, bend, 1.0f)
            val hip = pose.getJoint(leg.first)
            val ankle = pose.getJoint(leg.third)
            assertTrue("${leg.third} not under the hip",
                kotlin.math.abs(ankle.z - hip.z) < line)
            assertTrue("${leg.third} forward of the hip",
                kotlin.math.abs(ankle.x - hip.x) < line)
        }

        // Level gaze: the head's own rotation must not pitch up.
        val headRotation = pose.rotations[Joint.HEAD_POS.ordinal]
        assertEquals("head pitch", 0f, Math.toDegrees(headRotation.angle.toDouble()).toFloat(), 1.0f)
    }
}
