package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonMath
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.Vector3
import com.monkfitness.app.poses.AirSquatPose
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.sqrt

/**
 * The air squat's counterbalance, as drawn: a relaxed bodyweight squat hangs the arms at the sides
 * at the top and raises them, straight, to horizontal at the bottom — and keeps the girdle low while
 * it does it. The rig's own A-pose bind is a shrug's worth of abduction, so the trajectory is
 * measured on the published frame rather than trusted to the authored angles.
 */
class AirSquatCounterbalanceTest {

    private val definition = SkeletonDefinition.MONK
    private val unitsPerMetre = X1Bind.unitsPerMetre(definition)

    /** Every sample reads its own primitives: `produceFrame` hands back one reused buffer. */
    private data class Phase(
        val progress: Float,
        val shoulderFlexionDegrees: Float,
        val elbowInteriorDegrees: Float,
        val handMinusShoulderY: Float,
        val handMinusShoulderX: Float,
        val handMinusShoulderZ: Float,
        val handBelowHip: Float,
        val shoulderY: Float,
        val clavicleElevationDegrees: Float,
        val neckLinkDegreesFromVertical: Float,
        val trunkLeanDegrees: Float,
        val cervicalExtensionDegrees: Float
    )

    private fun at(progress: Float): Phase {
        val builder = AirSquatPose()
        val pipeline = SkeletonPipeline(definition)
        val environment = builder.metadata.environment
        val supported = builder.metadata.support.supportPoints
        fun frame(p: Float): SkeletonPose = pipeline.produceFrame(
            builder.build(PoseContext(p, Side.RIGHT, definition, 0.0166f, 2500f)), environment, supported
        ).pose
        // The engine's cold-start fixed point: only warmed frames carry the settled gaze and girdle.
        repeat(11) { frame(0.3f) }

        val pose = frame(progress)
        val shoulder = pose.getJoint(Joint.SHOULDER_A)
        val elbow = pose.getJoint(Joint.ELBOW_A)
        val hand = pose.getJoint(Joint.HAND_A)
        val hip = pose.getJoint(Joint.HIP_F)
        val chest = pose.getJoint(Joint.CHEST)
        val neck = pose.getJoint(Joint.NECK_END)
        val head = pose.getJoint(Joint.HEAD_POS)

        val dx = hand.x - shoulder.x
        val dy = hand.y - shoulder.y
        val dz = hand.z - shoulder.z

        val clavicleLength = sqrt(
            (shoulder.x - chest.x) * (shoulder.x - chest.x) +
                (shoulder.y - chest.y) * (shoulder.y - chest.y) +
                (shoulder.z - chest.z) * (shoulder.z - chest.z)
        )
        val neckLength = sqrt(
            (head.x - neck.x) * (head.x - neck.x) +
                (head.y - neck.y) * (head.y - neck.y) +
                (head.z - neck.z) * (head.z - neck.z)
        )
        // Trunk lean is the chest->hip link's tilt from vertical; a neutral cervical spine keeps the
        // neck->head link at the same tilt, so cervical extension is the difference of the two.
        val trunkDx = chest.x - hip.x
        val trunkDy = chest.y - hip.y
        val trunkDz = chest.z - hip.z
        val trunkLength = sqrt(trunkDx * trunkDx + trunkDy * trunkDy + trunkDz * trunkDz)
        val trunkLean = degrees(acos((trunkDy / trunkLength).coerceIn(-1f, 1f)))
        val neckFromVertical = degrees(acos(((head.y - neck.y) / neckLength).coerceIn(-1f, 1f)))

        return Phase(
            progress = progress,
            // Anterior flexion: 0 is the arm hanging straight down, 90 is horizontal forward.
            // Measured in the sagittal plane only, so the idle arm's lateral abduction does not read
            // as forward flexion.
            shoulderFlexionDegrees = degrees(kotlin.math.atan2(dx, -dy)),
            elbowInteriorDegrees = interiorDegrees(shoulder, elbow, hand),
            handMinusShoulderY = dy,
            handMinusShoulderX = dx,
            handMinusShoulderZ = dz,
            handBelowHip = hip.y - hand.y,
            shoulderY = shoulder.y,
            clavicleElevationDegrees = degrees(asin(((shoulder.y - chest.y) / clavicleLength).coerceIn(-1f, 1f))),
            neckLinkDegreesFromVertical = neckFromVertical,
            trunkLeanDegrees = trunkLean,
            cervicalExtensionDegrees = kotlin.math.abs(neckFromVertical - trunkLean)
        )
    }

    @Test
    fun theHandsHangAtTheSidesAtTheTop() {
        val top = at(0f)
        assertTrue(
            "at the top the arm must hang (0 degrees of flexion), measured ${top.shoulderFlexionDegrees}",
            top.shoulderFlexionDegrees <= 3f
        )
        assertTrue(
            "at the top the hand must hang beside the hips, measured %.1f mm above/below the hip".format(
                -top.handBelowHip / unitsPerMetre * 1000f
            ),
            top.handBelowHip > 0f
        )
        assertTrue(
            "the hanging hand must sit just outboard of the tunic's hip flare, not on the shoulder's " +
                "lateral line (a vertical arm buries the hand in the skirt): %.1f mm out".format(
                    -top.handMinusShoulderZ / unitsPerMetre * 1000f
                ),
            -top.handMinusShoulderZ >= 0.030f * unitsPerMetre &&
                -top.handMinusShoulderZ <= 0.160f * unitsPerMetre
        )
        // The chain's 0.98 extension cap, not a locked-out 1.0, is its straightest: 156.9 degrees.
        assertTrue(
            "a hanging arm is straight, measured an elbow interior of ${top.elbowInteriorDegrees}",
            top.elbowInteriorDegrees >= 150f
        )
    }

    @Test
    fun theStraightArmsReachForwardToShoulderHeightAtTheBottom() {
        val bottom = at(1f)
        assertTrue(
            "at the bottom the arms must reach forward to horizontal, measured ${bottom.shoulderFlexionDegrees}",
            bottom.shoulderFlexionDegrees in 85f..95f
        )
        assertTrue(
            "the counterbalance must be extended, measured an elbow interior of ${bottom.elbowInteriorDegrees}",
            bottom.elbowInteriorDegrees >= 155f
        )
        assertTrue(
            "the hands must reach forward of the shoulder, measured %.1f mm".format(
                bottom.handMinusShoulderX / unitsPerMetre * 1000f
            ),
            bottom.handMinusShoulderX > 0.9f * SkeletonMath.maxReach(
                definition.upperArmLength, definition.forearmLength, definition.armIKConstraint
            )
        )
        assertTrue(
            "the arms must be horizontal, not lifted or dropped with the trunk (hand %.1f mm off the shoulder)"
                .format(kotlin.math.abs(bottom.handMinusShoulderY) / unitsPerMetre * 1000f),
            kotlin.math.abs(bottom.handMinusShoulderY) <= 3f
        )
        assertTrue(
            "the hands stay shoulder-width apart, measured %.1f mm of lateral drift".format(
                kotlin.math.abs(bottom.handMinusShoulderZ) / unitsPerMetre * 1000f
            ),
            kotlin.math.abs(bottom.handMinusShoulderZ) <= 2f
        )
    }

    @Test
    fun theSwingIsContinuousAndNeverLeavesTheArmsBent() {
        var previous: Phase? = null
        for (step in 0..10) {
            val phase = at(step / 10f)
            val last = previous
            if (last != null) {
                assertTrue(
                    "the arm must keep rising forward: ${last.progress} -> ${phase.progress} fell back " +
                        "from ${last.shoulderFlexionDegrees} to ${phase.shoulderFlexionDegrees}",
                    phase.shoulderFlexionDegrees >= last.shoulderFlexionDegrees - 1e-3f
                )
                assertTrue(
                    "the swing must be smooth: ${last.shoulderFlexionDegrees} -> ${phase.shoulderFlexionDegrees} " +
                        "jumps past the rep's 18 degree step",
                    phase.shoulderFlexionDegrees - last.shoulderFlexionDegrees <= 18f
                )
            }
            assertTrue(
                "the elbow folded to ${phase.elbowInteriorDegrees} at ${phase.progress}: a counterbalance " +
                    "arm stays extended through the whole rep",
                phase.elbowInteriorDegrees >= 150f
            )
            previous = phase
        }
    }

    @Test
    fun theGirdleStaysDepressedAndTheCervicalSpineStaysNeutral() {
        var top: Phase? = null
        for (step in 0..10) {
            val phase = at(step / 10f)
            val start = top
            if (start != null) {
                assertTrue(
                    "the shoulder hiked up ${phase.shoulderY - start.shoulderY} units at ${phase.progress}: " +
                        "the girdle stays depressed and the trunk carries it down",
                    phase.shoulderY <= start.shoulderY + 1e-3f
                )
            } else {
                top = phase
                assertTrue(
                    "the clavicles must sit at or below their bind line, measured ${phase.clavicleElevationDegrees} " +
                        "degrees of elevation at the top",
                    phase.clavicleElevationDegrees <= 0f && phase.clavicleElevationDegrees >= -8f
                )
                // p = 0 is the bit-identical standing pose: an upright trunk and a vertical neck.
                assertTrue(
                    "at the top the neck must still be vertical, measured ${phase.neckLinkDegreesFromVertical}",
                    phase.neckLinkDegreesFromVertical <= 5f
                )
            }
            // The old level-gaze held the neck world-vertical at EVERY phase, which against a
            // forward-leaning thorax craned the chin upward. The fix lets the neck follow the trunk:
            // it is now tilted off vertical at the bottom, and the residual cervical extension is a
            // fraction of the old full counter-rotation (measured below, bounded by 22 degrees).
            assertTrue(
                "the neck craned ${phase.cervicalExtensionDegrees} degrees off the thoracic spine at " +
                    "${phase.progress} (neck ${phase.neckLinkDegreesFromVertical}, trunk ${phase.trunkLeanDegrees}): " +
                    "the cervical spine must stay aligned, not hyperextended",
                phase.cervicalExtensionDegrees <= 22f
            )
            if (phase.progress >= 1f - 1e-3f) {
                assertTrue(
                    "at the bottom the neck is still world-vertical (${phase.neckLinkDegreesFromVertical} deg): " +
                        "the level-gaze hyperextension was not removed",
                    phase.neckLinkDegreesFromVertical >= 5f
                )
            }
        }
    }

    private fun degrees(radians: Float): Float = Math.toDegrees(radians.toDouble()).toFloat()

    private fun interiorDegrees(a: Vector3, b: Vector3, c: Vector3): Float {
        val ux = a.x - b.x; val uy = a.y - b.y; val uz = a.z - b.z
        val vx = c.x - b.x; val vy = c.y - b.y; val vz = c.z - b.z
        val um = sqrt(ux * ux + uy * uy + uz * uz)
        val vm = sqrt(vx * vx + vy * vy + vz * vz)
        return degrees(acos(((ux * vx + uy * vy + uz * vz) / (um * vm)).coerceIn(-1f, 1f)))
    }
}
