package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.poses.PoseRegistry
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The environments against the corpus: every registered exercise, at 32 phases of its cycle and both
 * sides where it alternates, has to stay inside every room — and the camera has to stay inside too, or
 * a wall would stand between the viewer and the figure.
 *
 * The sweep is the production pipeline's own published frames, converted to the asset metres the
 * geometry is generated in, so the numbers are the ones drawn. Joint centres are grown by the framer's
 * own `0.12 m` body envelope before they are compared with a wall.
 *
 * Floor contact is the corpus' own: feet settle up to a centimetre into the plane and the one exercise
 * that plants a hand drives its fingers below it. That is measured here rather than assumed — a hand
 * may only go below the floor while its wrist is on the floor, and never farther than the corpus
 * already does.
 */
class EnvironmentClearanceTest {

    private val definition = SkeletonDefinition.DEFAULT_ADULT
    private val unitsPerMetre = X1Bind.unitsPerMetre(definition)
    private val framer = ExerciseCameraFramer3D()

    @Test
    fun everyJointOfEveryExerciseStaysInsideEveryLocation() {
        val envelope = EnvironmentGeometry.BODY_ENVELOPE_METRES
        for (sample in samples()) {
            for (environment in CharacterEnvironment.entries) {
                val interior = EnvironmentGeometry.interior(environment)
                for (joint in Joint.entries) {
                    val x = sample.x(joint)
                    val y = sample.y(joint)
                    val z = sample.z(joint)
                    val wall = interior.wallDistance(x, z)
                    assertTrue(
                        "${environment.id} walls: ${sample.exercise} $joint at " +
                            "(${"%.3f".format(x)}, ${"%.3f".format(y)}, ${"%.3f".format(z)}) is only " +
                            "${"%.3f".format(wall)} m from the wall, under the ${envelope} m envelope",
                        wall >= envelope
                    )
                    assertTrue(
                        "${environment.id} ceiling: ${sample.exercise} $joint reaches y=${"%.3f".format(y)}",
                        y + envelope <= interior.ceilingY
                    )
                }
            }
        }
    }

    /**
     * Contact with the floor is allowed only where the corpus already makes it: a foot within a
     * centimetre of the plane, or a hand whose wrist is on the plane — and even that hand no deeper
     * than the corpus's own worst plant. Anything else is a joint under the floor and a clip.
     */
    @Test
    fun onlyAPlantedHandReachesBelowTheFloor() {
        val floor = EnvironmentGeometry.interior(CharacterEnvironment.STUDIO).floorY
        var worstJoint = ""
        var worstDepth = 0f
        var planted = 0
        for (sample in samples()) {
            for (joint in Joint.entries) {
                val depth = sample.y(joint) - floor
                if (depth < worstDepth) {
                    worstDepth = depth
                    worstJoint = "${sample.exercise} ${sample.side} $joint at p=${"%.2f".format(sample.progress)}"
                }
                if (depth >= -FOOT_CONTACT_METRES) continue
                planted++
                val wrist = wristFor(joint)
                assertTrue(
                    "${sample.exercise} ${sample.side} $joint is ${"%.3f".format(-depth)} m below the floor " +
                        "and is not part of a hand",
                    wrist != null
                )
                val wristY = sample.y(wrist!!) - floor
                assertTrue(
                    "${sample.exercise} ${sample.side} $joint is ${"%.3f".format(-depth)} m below the floor " +
                        "but its wrist is ${"%.3f".format(wristY)} m above it",
                    wristY <= HAND_PLANT_WRIST_METRES
                )
                assertTrue(
                    "${sample.exercise} ${sample.side} $joint reaches ${"%.3f".format(-depth)} m below the " +
                        "floor, past the corpus's own hand plant",
                    depth >= -HAND_PLANT_DEPTH_METRES
                )
            }
        }
        assertTrue(
            "no joint of the corpus ever reaches below the floor — the hand-plant allowance is stale " +
                "(worst was $worstJoint at ${"%.3f".format(worstDepth)} m)",
            worstDepth < -FOOT_CONTACT_METRES
        )
        assertTrue("the allowance admitted more than a planted hand per exercise phase", planted < 400)
    }

    /**
     * The camera stands inside every room at every aspect the app draws, so no wall can come between
     * it and the figure. This is the reason the loft's walls are 7.5 m out and the terrace deck 14 m
     * across: a side view is 5.97 m from the subject on this corpus.
     */
    @Test
    fun theCameraStandsInsideEveryLocation() {
        val aspects = floatArrayOf(0.45f, 0.5625f, 1f, 1.333f)
        for (id in PoseRegistry.animationIds.sorted()) {
            val config = PoseRegistry.getPoseConfig(id) ?: error("no pose registered for $id")
            for (aspect in aspects) {
                val width = (aspect * 1000).toInt()
                val view = framer.frame(config.builder, config.alternating, width, 1000)
                for (environment in CharacterEnvironment.entries) {
                    val interior = EnvironmentGeometry.interior(environment)
                    assertTrue(
                        "${environment.id}: $id at aspect $aspect puts the eye " +
                            "(${"%.2f".format(view.eyeX)}, ${"%.2f".format(view.eyeY)}, " +
                            "${"%.2f".format(view.eyeZ)}) outside the room",
                        interior.wallDistance(view.eyeX, view.eyeZ) > 0.05f
                    )
                    assertTrue(
                        "${environment.id}: $id at aspect $aspect puts the eye at y=${"%.3f".format(view.eyeY)}",
                        view.eyeY > interior.floorY + 0.2f && view.eyeY < interior.ceilingY - 0.2f
                    )
                }
            }
        }
    }

    /** One published frame, in asset metres, copied out of the pipeline's reused buffer. */
    private class Sample(
        val exercise: String,
        val side: Side,
        val progress: Float,
        private val points: FloatArray
    ) {
        fun x(joint: Joint): Float = points[joint.index * 3]
        fun y(joint: Joint): Float = points[joint.index * 3 + 1]
        fun z(joint: Joint): Float = points[joint.index * 3 + 2]
    }

    private fun samples(): List<Sample> {
        val out = ArrayList<Sample>(PoseRegistry.animationIds.size * 2 * (PHASES + 1))
        val point = FloatArray(3)
        for (id in PoseRegistry.animationIds.sorted()) {
            val config = PoseRegistry.getPoseConfig(id) ?: continue
            val pipeline = SkeletonPipeline(definition)
            // The engine's cold start publishes frames centimetres away from every later one; only
            // warmed frames are the frames the app draws.
            repeat(11) {
                pipeline.produceFrame(
                    config.builder,
                    PoseContext(progress = 0.3f, side = Side.RIGHT, definition = definition, deltaTime = 0.0166f, cycleDuration = 2500f)
                )
            }
            val sides = if (config.alternating) listOf(Side.RIGHT, Side.LEFT) else listOf(Side.RIGHT)
            for (side in sides) {
                for (phase in 0..PHASES) {
                    val progress = phase.toFloat() / PHASES
                    val pose = pipeline.produceFrame(
                        config.builder,
                        PoseContext(progress = progress, side = side, definition = definition)
                    ).pose
                    val points = FloatArray(Joint.entries.size * 3)
                    for (joint in Joint.entries) {
                        X1Bind.toAssetInto(pose.joints[joint.index], unitsPerMetre, point)
                        points[joint.index * 3] = point[0]
                        points[joint.index * 3 + 1] = point[1]
                        points[joint.index * 3 + 2] = point[2]
                    }
                    out += Sample(id, side, progress, points)
                }
            }
        }
        return out
    }

    /** The wrist of the hand [joint] belongs to, or null when the joint is not part of a hand. */
    private fun wristFor(joint: Joint): Joint? = when (joint) {
        Joint.HAND_A, Joint.WRIST_A, Joint.PALM_A, Joint.KNUCKLES_A, Joint.FINGERTIPS_A -> Joint.WRIST_A
        Joint.HAND_P, Joint.WRIST_P, Joint.PALM_P, Joint.KNUCKLES_P, Joint.FINGERTIPS_P -> Joint.WRIST_P
        else -> null
    }

    private companion object {
        const val PHASES = 32

        /** The corpus' own foot contact tolerance; deeper than this is a clip, not a contact. */
        const val FOOT_CONTACT_METRES = 0.012f

        /** The worst hand plant the corpus already makes, measured across all 66 exercises. */
        const val HAND_PLANT_DEPTH_METRES = 0.09f

        /**
         * How close a wrist has to be to the floor for its fingers to count as planted. A hand angled
         * down has its fingertips below the plane while the wrist is still a few centimetres up.
         */
        const val HAND_PLANT_WRIST_METRES = 0.10f
    }
}
